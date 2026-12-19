package dev.toolkit.client.item;

import dev.toolkit.client.Persistence;
import dev.toolkit.client.SavedForm;
import dev.toolkit.core.item.TradeEdit;
import net.minecraft.client.Minecraft;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentExactPredicate;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.trading.ItemCost;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.item.trading.MerchantOffers;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The villager-trades adapter: finds the nearest trader on the integrated
 * server, reads its offers into the offline-tested {@link TradeEdit}, and
 * replaces one offer through the same persistence path as every other write.
 *
 * <p>Why a replacement instead of a field write: 26.2's {@code MerchantOffer}
 * is immutable for the costs, result and maximum uses. The panel therefore
 * builds a new offer, validates it first, and writes it only when every id
 * resolves. The offer list is live state that {@code AbstractVillager}'s own
 * save method serialises, so the existing {@code Persistence.afterWrite} route
 * applies and its saved-form label is the one shown.
 *
 * <p>Boundaries stated in the UI: the client copy of a villager's offers is
 * empty by construction ({@code AbstractVillager#getOffers} throws on the
 * client), so this only works through the integrated server; a remote server is
 * refused. An already-open trade menu keeps the offers it received; reopen it to
 * see the new list.
 */
public final class VillagerTrades {

    public record Found(AbstractVillager villager, ServerLevel level, String name) {}

    public record Outcome(List<TradeEdit.Problem> problems, String persistenceLine,
            boolean persisted) {
        public boolean ok() {
            return this.problems.isEmpty();
        }
    }

    private VillagerTrades() {}

    public static Found find(Minecraft mc) {
        if (mc.player == null) {
            return null;
        }
        MinecraftServer server = mc.getSingleplayerServer();
        if (server == null) {
            return null;
        }
        ServerPlayer player = server.getPlayerList().getPlayer(mc.player.getUUID());
        if (player == null || !(player.level() instanceof ServerLevel level)) {
            return null;
        }
        AABB box = player.getBoundingBox().inflate(16.0);
        List<Entity> nearby = level.getEntities((Entity) null, box,
                entity -> entity instanceof AbstractVillager);
        AbstractVillager best = null;
        double bestDistance = Double.MAX_VALUE;
        for (Entity entity : nearby) {
            if (!(entity instanceof AbstractVillager villager)) {
                continue;
            }
            double distance = player.distanceToSqr(entity);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = villager;
            }
        }
        if (best == null) {
            return null;
        }
        return new Found(best, level, best.getName().getString());
    }

    public static TradeEdit read(MerchantOffer offer, int index) {
        TradeEdit edit = new TradeEdit().setOfferIndex(index);
        ItemCost costA = offer.getItemCostA();
        edit.setCostAItem(idOf(costA.item().value())).setCostACount(costA.count());
        Optional<ItemCost> costB = offer.getItemCostB();
        if (costB.isPresent()) {
            edit.setCostBItem(idOf(costB.get().item().value()))
                    .setCostBCount(costB.get().count());
        } else {
            edit.setCostBItem("").setCostBCount(1);
        }
        ItemStack result = offer.getResult();
        edit.setResultItem(idOf(result.getItem())).setResultCount(result.getCount());
        edit.setUses(offer.getUses());
        edit.setMaxUses(offer.getMaxUses());
        edit.setXp(offer.getXp());
        edit.setPriceMultiplier(Float.toString(offer.getPriceMultiplier()));
        edit.setSpecialPriceDiff(offer.getSpecialPriceDiff());
        edit.setRewardExp(offer.shouldRewardExp());
        return edit;
    }

    private static String idOf(Item item) {
        Identifier id = BuiltInRegistries.ITEM.getKey(item);
        return id == null ? "" : id.toString();
    }

    public static Outcome apply(Minecraft mc, Found found, TradeEdit edit) {
        List<TradeEdit.Problem> problems = new ArrayList<>(edit.validate());
        if (!problems.isEmpty()) {
            return new Outcome(problems, "", false);
        }
        if (found == null) {
            return new Outcome(List.of(new TradeEdit.Problem("no.villager", "")), "", false);
        }
        MerchantOffers offers = found.villager().getOffers();
        if (edit.offerIndex() < 0 || edit.offerIndex() >= offers.size()) {
            return new Outcome(List.of(new TradeEdit.Problem("index.range",
                    edit.offerIndex() + " of " + offers.size())), "", false);
        }
        MerchantOffer old = offers.get(edit.offerIndex());
        Optional<ItemCost> costA = cost(edit.costAItem(), edit.costACount(), problems);
        Optional<ItemCost> costB = edit.costBItem().isBlank() ? Optional.empty()
                : cost(edit.costBItem(), edit.costBCount(), problems);
        Optional<Holder.Reference<Item>> resultHolder = item(edit.resultItem(), problems);
        if (!problems.isEmpty() || costA.isEmpty() || resultHolder.isEmpty()) {
            if (problems.isEmpty()) {
                problems.add(new TradeEdit.Problem("item.unknown", ""));
            }
            return new Outcome(problems, "", false);
        }
        if (edit.resultCount() > new ItemStack(resultHolder.get()).getMaxStackSize()) {
            return new Outcome(List.of(new TradeEdit.Problem("result.count.max",
                    edit.resultCount() + " > "
                            + new ItemStack(resultHolder.get()).getMaxStackSize())), "", false);
        }
        float priceMultiplier;
        try {
            priceMultiplier = Float.parseFloat(edit.priceMultiplier());
        } catch (NumberFormatException bad) {
            priceMultiplier = old.getPriceMultiplier();
        }
        MerchantOffer replacement = new MerchantOffer(costA.get(), costB,
                new ItemStack(resultHolder.get(), edit.resultCount()), edit.uses(),
                edit.maxUses(), edit.xp(), priceMultiplier, old.getDemand());
        replacement.setSpecialPriceDiff(edit.specialPriceDiff());
        SavedForm.Snapshot before = SavedForm.capture(found.villager());
        offers.set(edit.offerIndex(), replacement);
        Persistence.WriteThrough through = Persistence.afterWrite(found.villager(), before, mc);
        return new Outcome(List.of(), through.line(), through.persisted());
    }

    /** Applies a stock action to every offer, then writes through once. */
    public static Outcome bulk(Minecraft mc, Found found, TradeEdit.Bulk action) {
        if (found == null) {
            return new Outcome(List.of(new TradeEdit.Problem("no.villager", "")), "", false);
        }
        MerchantOffers offers = found.villager().getOffers();
        if (offers.isEmpty()) {
            return new Outcome(List.of(new TradeEdit.Problem("no.offers", "")), "", false);
        }
        SavedForm.Snapshot before = SavedForm.capture(found.villager());
        int changed = 0;
        for (int i = 0; i < offers.size(); i++) {
            MerchantOffer offer = offers.get(i);
            TradeEdit edit = read(offer, i).withBulk(action);
            List<TradeEdit.Problem> problems = new ArrayList<>();
            Optional<ItemCost> costA = cost(edit.costAItem(), edit.costACount(), problems);
            Optional<ItemCost> costB = edit.costBItem().isBlank() ? Optional.empty()
                    : cost(edit.costBItem(), edit.costBCount(), problems);
            Optional<Holder.Reference<Item>> resultHolder = item(edit.resultItem(), problems);
            if (!problems.isEmpty() || costA.isEmpty() || resultHolder.isEmpty()) {
                continue;
            }
            if (edit.resultCount() > new ItemStack(resultHolder.get()).getMaxStackSize()) {
                continue;
            }
            MerchantOffer replacement = new MerchantOffer(costA.get(), costB,
                    new ItemStack(resultHolder.get(), edit.resultCount()), edit.uses(),
                    edit.maxUses(), edit.xp(), offer.getPriceMultiplier(), offer.getDemand());
            replacement.setSpecialPriceDiff(offer.getSpecialPriceDiff());
            offers.set(i, replacement);
            changed++;
        }
        if (changed == 0) {
            return new Outcome(List.of(new TradeEdit.Problem("bulk.unchanged", "")), "", false);
        }
        Persistence.WriteThrough through = Persistence.afterWrite(found.villager(), before, mc);
        return new Outcome(List.of(), through.line() + "  [" + changed + "/" + offers.size() + "]",
                through.persisted());
    }

    private static Optional<ItemCost> cost(String id, int count,
            List<TradeEdit.Problem> problems) {
        Optional<Holder.Reference<Item>> item = item(id, problems);
        if (item.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new ItemCost(item.get(), count, DataComponentExactPredicate.EMPTY));
    }

    private static Optional<Holder.Reference<Item>> item(String id,
            List<TradeEdit.Problem> problems) {
        Identifier identifier = Identifier.tryParse(id == null ? "" : id);
        if (identifier == null) {
            problems.add(new TradeEdit.Problem("item.invalid", id));
            return Optional.empty();
        }
        Optional<Holder.Reference<Item>> holder = BuiltInRegistries.ITEM.get(identifier);
        if (holder.isEmpty()) {
            problems.add(new TradeEdit.Problem("item.unknown", id));
        }
        return holder;
    }
}
