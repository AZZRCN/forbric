package dev.toolkit.core.predict;

import dev.toolkit.core.rules.Badge;
import dev.toolkit.core.rules.Capability;
import dev.toolkit.core.rules.DataScope;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * A prediction: the result of replaying the game's own logic with a seed that
 * was read from a live object.
 *
 * <p>The model is deliberately small and game-free. It answers four questions a
 * reader must be able to check:
 * <ol>
 *   <li><b>exact or not</b> - only {@link PredictionStatus#EXACT} carries a
 *       value; there is no guessed state;</li>
 *   <li><b>which seed</b> - the {@link SeedSource} names the value and the
 *       object it came from;</li>
 *   <li><b>which method</b> - the game API that was replayed;</li>
 *   <li><b>what is missing</b> - when unavailable, the exact inputs, nothing
 *       else.</li>
 * </ol>
 *
 * <p>The badge is derived, never chosen: {@link Badge#derive(DataScope)} from
 * the scope of the data this replay needs.
 */
public final class Prediction {

    private final String subject;
    private final PredictionStatus status;
    private final SeedSource seed;
    private final DataScope scope;
    private final String method;
    private final List<String> missing;
    private final List<String> verification;
    private final List<LootItem> items;
    private final List<EnchantOffer> offers;
    private final String lootTableId;

    private Prediction(String subject, PredictionStatus status, SeedSource seed, DataScope scope,
            String method, List<String> missing, List<String> verification,
            List<LootItem> items, List<EnchantOffer> offers, String lootTableId) {
        this.subject = Objects.requireNonNull(subject, "subject");
        this.status = Objects.requireNonNull(status, "status");
        this.seed = seed;
        this.scope = Objects.requireNonNull(scope, "scope");
        this.method = method;
        this.missing = List.copyOf(missing);
        this.verification = List.copyOf(verification);
        this.items = List.copyOf(items);
        this.offers = List.copyOf(offers);
        this.lootTableId = lootTableId;
    }

    /**
     * The only constructor for an unavailable prediction. It carries no value:
     * {@link #items()} and {@link #offers()} are empty, so a caller cannot
     * accidentally render a guess.
     */
    public static Prediction unavailable(String subject, DataScope scope, List<String> missing) {
        return new Prediction(subject, PredictionStatus.UNAVAILABLE, null,
                Objects.requireNonNull(scope, "scope"), null, missing, List.of(),
                List.of(), List.of(), null);
    }

    /** An exact loot prediction from {@code LootTable.fill} with the container seed. */
    public static Prediction loot(String subject, String lootTableId, SeedSource seed,
            List<LootItem> items, List<String> verification) {
        return new Prediction(subject, PredictionStatus.EXACT,
                Objects.requireNonNull(seed, "seed"), seed.scope(),
                "LootTable.fill(container, CHEST params, seed)", List.of(), verification,
                items, List.of(), Objects.requireNonNull(lootTableId, "lootTableId"));
    }

    /** An exact enchanting offer prediction from the menu's own offer calculation. */
    public static Prediction enchants(String subject, SeedSource seed,
            List<EnchantOffer> offers, List<String> verification) {
        return new Prediction(subject, PredictionStatus.EXACT,
                Objects.requireNonNull(seed, "seed"), seed.scope(),
                "EnchantmentMenu.getEnchantmentList(registries, item, slot, cost)",
                List.of(), verification, List.of(), offers, null);
    }

    public String subject() {
        return this.subject;
    }

    public PredictionStatus status() {
        return this.status;
    }

    public boolean exact() {
        return this.status == PredictionStatus.EXACT;
    }

    /** The seed used, or {@code null} when unavailable. */
    public SeedSource seed() {
        return this.seed;
    }

    /** Where the required data lives; the badge axis. */
    public DataScope scope() {
        return this.scope;
    }

    public Capability capability() {
        return Capability.PREDICT;
    }

    /** Derived from the data scope; this is the only way a prediction gets a badge. */
    public Badge badge() {
        return Badge.derive(this.scope);
    }

    public String method() {
        return this.method;
    }

    public List<String> missing() {
        return this.missing;
    }

    public List<String> verification() {
        return this.verification;
    }

    public List<LootItem> items() {
        return this.items;
    }

    public List<EnchantOffer> offers() {
        return this.offers;
    }

    public String lootTableId() {
        return this.lootTableId;
    }

    /**
     * The confidence line the screen must show. For an exact prediction it names
     * the replayed method, the seed and the seed source; for an unavailable one
     * it names every missing input and no value.
     */
    public String confidenceLine() {
        if (this.status == PredictionStatus.UNAVAILABLE) {
            return "unavailable: " + (this.missing.isEmpty()
                    ? "a required input is missing"
                    : String.join("; ", this.missing));
        }
        return "exact: replayed the game's own " + this.method + " with "
                + this.seed.kind() + " " + this.seed.valueText()
                + " (data source: " + this.scope.label() + ")";
    }

    /** The disclosure the UI and the docs must both carry. */
    public static String disclosure() {
        return "Prediction is pure computation on data this client already holds: no packets, no world change, no anti-cheat interaction. "
                + "It can still reveal information a server intended to hide (for example what an unopened chest contains).";
    }

    /**
     * The prediction rows. Loot rows are per occupied slot; enchanting rows are
     * one per slot. Empty when unavailable.
     */
    public List<String> lines() {
        List<String> lines = new ArrayList<>();
        for (LootItem item : this.items) {
            lines.add("slot " + item.slot() + ": " + item.label());
        }
        for (EnchantOffer offer : this.offers) {
            lines.add(offer.label());
        }
        if (this.exact() && lines.isEmpty()) {
            lines.add("(the replay produced nothing: the container/offer would be empty)");
        }
        return lines;
    }

    @Override
    public String toString() {
        return "Prediction[" + this.subject + " " + this.status.label() + " badge="
                + badge().label() + "]";
    }
}
