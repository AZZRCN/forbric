package dev.toolkit.core.item;

import java.util.ArrayList;
import java.util.List;

/**
 * The offline-testable form of one villager trade offer.
 *
 * <p>The game's {@code MerchantOffer} is immutable for its costs, result and
 * maximum uses, so editing a trade means building a replacement offer; this
 * model is the validated input to that replacement and never references a
 * Minecraft type. {@link #validate()} carries the bounds (positive counts, uses
 * within maxUses, finite price multiplier) so a malformed box cannot construct a
 * broken offer, and the client refuses the write instead.
 */
public final class TradeEdit {

    public static final int MAX_COUNT = 99;
    public static final int MAX_USES = 9999;
    public static final int MAX_XP = 1000;

    public record Problem(String code, String detail) {
        public String key() {
            return "toolkit.trade.problem." + this.code;
        }
    }

    /** One trade destination, applied atomically or refused. */
    public interface Target {
        List<Problem> apply(TradeEdit edit);
    }

    private int offerIndex = -1;
    private String costAItem = "";
    private int costACount = 1;
    private String costBItem = "";
    private int costBCount = 1;
    private String resultItem = "";
    private int resultCount = 1;
    private int uses;
    private int maxUses = 4;
    private int xp = 1;
    private String priceMultiplier = "0.0";
    private int specialPriceDiff;
    private boolean rewardExp = true;

    public int offerIndex() {
        return this.offerIndex;
    }

    public TradeEdit setOfferIndex(int value) {
        this.offerIndex = value;
        return this;
    }

    public String costAItem() {
        return this.costAItem;
    }

    public TradeEdit setCostAItem(String value) {
        this.costAItem = value == null ? "" : value.trim();
        return this;
    }

    public int costACount() {
        return this.costACount;
    }

    public TradeEdit setCostACount(int value) {
        this.costACount = value;
        return this;
    }

    public String costBItem() {
        return this.costBItem;
    }

    public TradeEdit setCostBItem(String value) {
        this.costBItem = value == null ? "" : value.trim();
        return this;
    }

    public int costBCount() {
        return this.costBCount;
    }

    public TradeEdit setCostBCount(int value) {
        this.costBCount = value;
        return this;
    }

    public String resultItem() {
        return this.resultItem;
    }

    public TradeEdit setResultItem(String value) {
        this.resultItem = value == null ? "" : value.trim();
        return this;
    }

    public int resultCount() {
        return this.resultCount;
    }

    public TradeEdit setResultCount(int value) {
        this.resultCount = value;
        return this;
    }

    public int uses() {
        return this.uses;
    }

    public TradeEdit setUses(int value) {
        this.uses = value;
        return this;
    }

    public int maxUses() {
        return this.maxUses;
    }

    public TradeEdit setMaxUses(int value) {
        this.maxUses = value;
        return this;
    }

    public int xp() {
        return this.xp;
    }

    public TradeEdit setXp(int value) {
        this.xp = value;
        return this;
    }

    public String priceMultiplier() {
        return this.priceMultiplier;
    }

    public TradeEdit setPriceMultiplier(String value) {
        this.priceMultiplier = value == null ? "0.0" : value.trim();
        return this;
    }

    public int specialPriceDiff() {
        return this.specialPriceDiff;
    }

    public TradeEdit setSpecialPriceDiff(int value) {
        this.specialPriceDiff = value;
        return this;
    }

    public boolean rewardExp() {
        return this.rewardExp;
    }

    public TradeEdit setRewardExp(boolean value) {
        this.rewardExp = value;
        return this;
    }

    public TradeEdit copy() {
        return new TradeEdit().setOfferIndex(this.offerIndex).setCostAItem(this.costAItem)
                .setCostACount(this.costACount).setCostBItem(this.costBItem)
                .setCostBCount(this.costBCount).setResultItem(this.resultItem)
                .setResultCount(this.resultCount).setUses(this.uses)
                .setMaxUses(this.maxUses).setXp(this.xp)
                .setPriceMultiplier(this.priceMultiplier)
                .setSpecialPriceDiff(this.specialPriceDiff).setRewardExp(this.rewardExp);
    }

    public List<Problem> validate() {
        List<Problem> problems = new ArrayList<>();
        if (this.offerIndex < 0) {
            problems.add(new Problem("index", Integer.toString(this.offerIndex)));
        }
        if (this.costAItem.isBlank()) {
            problems.add(new Problem("cost.a.item", ""));
        } else if (this.costAItem.chars().anyMatch(Character::isWhitespace)) {
            problems.add(new Problem("cost.a.item", this.costAItem));
        }
        if (this.costACount < 1 || this.costACount > MAX_COUNT) {
            problems.add(new Problem("cost.a.count", Integer.toString(this.costACount)));
        }
        boolean hasB = !this.costBItem.isBlank();
        if (hasB) {
            if (this.costBItem.chars().anyMatch(Character::isWhitespace)) {
                problems.add(new Problem("cost.b.item", this.costBItem));
            }
            if (this.costBCount < 1 || this.costBCount > MAX_COUNT) {
                problems.add(new Problem("cost.b.count", Integer.toString(this.costBCount)));
            }
        }
        if (this.resultItem.isBlank()) {
            problems.add(new Problem("result.item", ""));
        } else if (this.resultItem.chars().anyMatch(Character::isWhitespace)) {
            problems.add(new Problem("result.item", this.resultItem));
        }
        if (this.resultCount < 1 || this.resultCount > MAX_COUNT) {
            problems.add(new Problem("result.count", Integer.toString(this.resultCount)));
        }
        if (this.maxUses < 1 || this.maxUses > MAX_USES) {
            problems.add(new Problem("max.uses", Integer.toString(this.maxUses)));
        }
        if (this.uses < 0 || this.uses > this.maxUses) {
            problems.add(new Problem("uses", this.uses + " (0.." + this.maxUses + ")"));
        }
        if (this.xp < 0 || this.xp > MAX_XP) {
            problems.add(new Problem("xp", Integer.toString(this.xp)));
        }
        try {
            double value = Double.parseDouble(this.priceMultiplier);
            if (!Double.isFinite(value) || value < 0.0) {
                problems.add(new Problem("price.multiplier", this.priceMultiplier));
            }
        } catch (NumberFormatException bad) {
            problems.add(new Problem("price.multiplier", this.priceMultiplier));
        }
        if (this.specialPriceDiff < -MAX_COUNT || this.specialPriceDiff > MAX_COUNT) {
            problems.add(new Problem("special.price", Integer.toString(this.specialPriceDiff)));
        }
        return problems;
    }

    public List<Problem> applyTo(Target target) {
        List<Problem> problems = validate();
        if (!problems.isEmpty()) {
            return problems;
        }
        if (target == null) {
            return List.of(new Problem("target.missing", ""));
        }
        try {
            List<Problem> refused = target.apply(this.copy());
            return refused == null ? List.of() : refused;
        } catch (RuntimeException failure) {
            return List.of(new Problem("target.failed", String.valueOf(failure.getMessage())));
        }
    }

    /** A bulk stock action, applied to one offer at a time by the client. */
    public enum Bulk {
        RESET_USES, OUT_OF_STOCK
    }

    /** Applies a bulk stock action to this edit (pure; used to build each replacement). */
    public TradeEdit withBulk(Bulk bulk) {
        if (bulk == Bulk.RESET_USES) {
            this.uses = 0;
        } else if (bulk == Bulk.OUT_OF_STOCK) {
            this.uses = this.maxUses;
        }
        return this;
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof TradeEdit that)) {
            return false;
        }
        return this.offerIndex == that.offerIndex
                && java.util.Objects.equals(this.costAItem, that.costAItem)
                && this.costACount == that.costACount
                && java.util.Objects.equals(this.costBItem, that.costBItem)
                && this.costBCount == that.costBCount
                && java.util.Objects.equals(this.resultItem, that.resultItem)
                && this.resultCount == that.resultCount
                && this.uses == that.uses
                && this.maxUses == that.maxUses
                && this.xp == that.xp
                && java.util.Objects.equals(this.priceMultiplier, that.priceMultiplier)
                && this.specialPriceDiff == that.specialPriceDiff
                && this.rewardExp == that.rewardExp;
    }

    @Override
    public int hashCode() {
        return java.util.Objects.hash(this.offerIndex, this.costAItem, this.costACount,
                this.costBItem, this.costBCount, this.resultItem, this.resultCount, this.uses,
                this.maxUses, this.xp, this.priceMultiplier, this.specialPriceDiff,
                this.rewardExp);
    }
}
