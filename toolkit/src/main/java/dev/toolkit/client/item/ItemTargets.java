package dev.toolkit.client.item;

import dev.toolkit.client.I18n;
import dev.toolkit.client.Persistence;
import dev.toolkit.client.SavedForm;
import dev.toolkit.core.item.ItemEdit;
import dev.toolkit.core.item.SlotRef;
import net.minecraft.client.Minecraft;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.util.ArrayList;
import java.util.List;

/**
 * Resolves a {@link SlotRef} to the live client and integrated-server slot, and
 * routes every workshop write through the same persistence path the rest of the
 * toolkit uses.
 *
 * <p>Authority and honesty rules, all visible in the panel:
 *
 * <ul>
 *   <li><b>singleplayer</b> - the server slot is the write target, the client
 *       slot is mirrored for immediate display, and the owning
 *       {@code ServerPlayer}/{@code BlockEntity} is handed to
 *       {@link Persistence#afterWrite}. The returned line is the existing
 *       {@code toolkit.persist.*} saved-form label, not a second vocabulary;</li>
 *   <li><b>remote server</b> - only the client mirror is writable and the
 *       outcome says <em>runtime-only; the server is authoritative</em>;</li>
 *   <li><b>noSave / read-only world</b> - the write is refused before it happens,
 *       with the reason, instead of pretending to persist;</li>
 *   <li><b>unknown container</b> - the slot is written but the save route is
 *       reported as unknown, never as persistent.</li>
 * </ul>
 */
public final class ItemTargets {

    /** A resolved target. {@code problems} is non-empty when nothing could be resolved. */
    public record Resolution(SlotRef ref, Slot clientSlot, Slot serverSlot, Object anchor,
            boolean serverSide, boolean noSave, ItemStack stack, String source,
            List<ItemEdit.Problem> problems) {}

    /** The result of one write, including the reused saved-form label. */
    public record Outcome(List<ItemEdit.Problem> problems, String persistenceLine,
            boolean persisted, String savedKind, int savedLeaves, List<String> savedPaths) {
        public boolean ok() {
            return this.problems.isEmpty();
        }
    }

    private ItemTargets() {}

    public static Resolution resolve(Minecraft mc, SlotRef ref) {
        List<ItemEdit.Problem> problems = new ArrayList<>(ref.validate());
        if (mc.player == null) {
            problems.add(new ItemEdit.Problem("no.player", ""));
            return new Resolution(ref, null, null, null, false, false, ItemStack.EMPTY,
                    "none", problems);
        }
        if (mc.level == null) {
            problems.add(new ItemEdit.Problem("no.level", ""));
            return new Resolution(ref, null, null, null, false, false, ItemStack.EMPTY,
                    "none", problems);
        }
        MinecraftServer server = mc.getSingleplayerServer();
        ServerPlayer serverPlayer = null;
        if (server != null) {
            serverPlayer = server.getPlayerList().getPlayer(mc.player.getUUID());
        }
        Slot clientSlot;
        Slot serverSlot = null;
        Object anchor = null;
        boolean noSave = false;
        String source;
        if (ref.kind() == SlotRef.Kind.HOTBAR) {
            clientSlot = new Slot(mc.player.getInventory(), ref.index(), 0, 0);
            if (serverPlayer != null) {
                serverSlot = new Slot(serverPlayer.getInventory(), ref.index(), 0, 0);
                anchor = serverPlayer;
                noSave = serverPlayer.level().noSave();
                source = "server";
            } else {
                source = "client";
            }
        } else {
            if (ref.index() >= mc.player.containerMenu.slots.size()) {
                problems.add(new ItemEdit.Problem("slot.menu.missing",
                        ref.index() + " >= " + mc.player.containerMenu.slots.size()));
                return new Resolution(ref, null, null, null, false, false, ItemStack.EMPTY,
                        "none", problems);
            }
            clientSlot = mc.player.containerMenu.getSlot(ref.index());
            if (serverPlayer != null) {
                if (ref.index() >= serverPlayer.containerMenu.slots.size()) {
                    problems.add(new ItemEdit.Problem("slot.menu.missing.server",
                            ref.index() + " >= " + serverPlayer.containerMenu.slots.size()));
                    return new Resolution(ref, null, null, null, false, false, ItemStack.EMPTY,
                            "none", problems);
                }
                serverSlot = serverPlayer.containerMenu.getSlot(ref.index());
                anchor = anchorFor(serverSlot, serverPlayer);
                if (serverPlayer.level() instanceof ServerLevel level) {
                    noSave = level.noSave();
                }
                source = "server";
            } else {
                source = "client";
            }
        }
        ItemStack stack = serverSlot != null ? serverSlot.getItem() : clientSlot.getItem();
        return new Resolution(ref, clientSlot, serverSlot, anchor, serverSlot != null, noSave,
                stack == null ? ItemStack.EMPTY : stack, source, problems);
    }

    private static Object anchorFor(Slot slot, ServerPlayer player) {
        Container container = slot.container;
        if (container == player.getInventory()) {
            return player;
        }
        if (container instanceof BlockEntity blockEntity) {
            return blockEntity;
        }
        return null;
    }

    /** Builds a replacement stack and writes it into both slots. */
    public static Outcome write(Minecraft mc, Resolution target, ItemEdit edit) {
        if (!target.problems().isEmpty()) {
            return new Outcome(target.problems(), "", false, "", 0, List.of());
        }
        if (target.noSave()) {
            return new Outcome(List.of(new ItemEdit.Problem("readonly", "")), "", false,
                    "", 0, List.of());
        }
        ItemStack base = target.serverSlot() != null ? target.serverSlot().getItem()
                : target.clientSlot().getItem();
        ItemStacks.Build built;
        try {
            built = ItemStacks.build(mc, base, edit);
        } catch (RuntimeException failure) {
            return new Outcome(List.of(new ItemEdit.Problem("target.failed",
                    String.valueOf(failure.getMessage()))), "", false, "", 0, List.of());
        }
        if (!built.ok()) {
            return new Outcome(built.problems(), "", false, "", 0, List.of());
        }
        return writeStack(mc, target, built.stack());
    }

    /** Replaces the target with {@code stack} (used by delete and by preset apply). */
    public static Outcome writeStack(Minecraft mc, Resolution target, ItemStack stack) {
        if (!target.problems().isEmpty()) {
            return new Outcome(target.problems(), "", false, "", 0, List.of());
        }
        if (target.noSave()) {
            return new Outcome(List.of(new ItemEdit.Problem("readonly", "")), "", false,
                    "", 0, List.of());
        }
        SavedForm.Snapshot before = target.anchor() == null ? null
                : SavedForm.capture(target.anchor());
        if (target.serverSide()) {
            target.serverSlot().set(stack.copy());
            target.clientSlot().set(stack.copy());
            ServerPlayer player = mc.getSingleplayerServer() == null ? null
                    : mc.getSingleplayerServer().getPlayerList().getPlayer(mc.player.getUUID());
            if (player != null) {
                player.containerMenu.broadcastChanges();
            }
            if (target.anchor() == null) {
                return new Outcome(List.of(), I18n.s("toolkit.item.persist.unknown.container"),
                        false, before == null ? "none" : before.kind(),
                        before == null ? 0 : before.size(), List.of());
            }
            Persistence.WriteThrough through = Persistence.afterWrite(target.anchor(), before, mc);
            return new Outcome(List.of(), through.line(), through.persisted(),
                    through.savedFormKind(), before == null ? 0 : before.size(),
                    through.savedFormPaths());
        }
        // Remote server: the client mirror is all this client owns.
        target.clientSlot().set(stack.copy());
        return new Outcome(List.of(), I18n.s("toolkit.item.persist.remote"), false, "client",
                before == null ? 0 : before.size(), List.of());
    }

    public static Outcome delete(Minecraft mc, Resolution target) {
        return writeStack(mc, target, ItemStack.EMPTY);
    }

    /** Gives the edited item to the player's inventory. */
    public static Outcome give(Minecraft mc, ItemEdit edit) {
        ItemStacks.Build built;
        try {
            built = ItemStacks.build(mc, ItemStack.EMPTY, edit);
        } catch (RuntimeException failure) {
            return new Outcome(List.of(new ItemEdit.Problem("target.failed",
                    String.valueOf(failure.getMessage()))), "", false, "", 0, List.of());
        }
        if (!built.ok()) {
            return new Outcome(built.problems(), "", false, "", 0, List.of());
        }
        return addToInventory(mc, built.stack());
    }

    /** Copies the target stack into the first free inventory slot. */
    public static Outcome duplicate(Minecraft mc, Resolution target) {
        if (!target.problems().isEmpty()) {
            return new Outcome(target.problems(), "", false, "", 0, List.of());
        }
        ItemStack stack = target.serverSlot() != null ? target.serverSlot().getItem()
                : target.clientSlot().getItem();
        if (stack.isEmpty()) {
            return new Outcome(List.of(new ItemEdit.Problem("duplicate.empty", "")), "", false,
                    "", 0, List.of());
        }
        return addToInventory(mc, stack.copy());
    }

    private static Outcome addToInventory(Minecraft mc, ItemStack stack) {
        MinecraftServer server = mc.getSingleplayerServer();
        if (server == null) {
            if (mc.player == null) {
                return new Outcome(List.of(new ItemEdit.Problem("no.player", "")), "", false,
                        "", 0, List.of());
            }
            boolean added = mc.player.getInventory().add(stack);
            return new Outcome(added ? List.of() : List.of(new ItemEdit.Problem("inventory.full", "")),
                    I18n.s("toolkit.item.persist.remote"), false, "client", 0, List.of());
        }
        ServerPlayer player = server.getPlayerList().getPlayer(mc.player.getUUID());
        if (player == null) {
            return new Outcome(List.of(new ItemEdit.Problem("no.server.player", "")), "", false,
                    "", 0, List.of());
        }
        if (player.level().noSave()) {
            return new Outcome(List.of(new ItemEdit.Problem("readonly", "")), "", false,
                    "", 0, List.of());
        }
        SavedForm.Snapshot before = SavedForm.capture(player);
        boolean added = player.getInventory().add(stack.copy());
        if (!added) {
            return new Outcome(List.of(new ItemEdit.Problem("inventory.full", "")), "", false,
                    "", 0, List.of());
        }
        if (mc.player != null) {
            mc.player.getInventory().add(stack.copy());
        }
        Persistence.WriteThrough through = Persistence.afterWrite(player, before, mc);
        return new Outcome(List.of(), through.line(), through.persisted(),
                through.savedFormKind(), before.size(), through.savedFormPaths());
    }

    /** Forces the game's own save now; returns false when there is no integrated server. */
    public static boolean saveNow(Minecraft mc) {
        return Persistence.forceSave(mc);
    }
}
