package dev.forbric.platform.neoforge.mixin;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.resources.Identifier;
import net.minecraft.tags.TagEntry;
import net.minecraft.tags.TagLoader;

import dev.forbric.platform.neoforge.fabric.FabricBridge;
import dev.forbric.platform.neoforge.tags.TagLookupView;

/**
 * Keeps a tag whose required entries cannot all be resolved, instead of dropping the whole tag.
 *
 * <p>This is the data half of the same decision {@code BuiltInRegistryWindow} makes on the registry
 * side. Forbric continues after a Fabric entrypoint throws; an entrypoint that threw after
 * <b>constructing</b> objects but before <b>registering</b> them leaves those objects out of every
 * registry. The mod's own data pack is still opened, and its tag files may <em>append</em> those
 * never-registered objects to a shared tag - including a vanilla one.
 *
 * <p>Vanilla's {@link TagLoader#tryBuildTag} is all-or-nothing: one unresolvable required entry makes
 * it return {@code Left}, and {@link TagLoader#build} then omits the tag entirely. A shared tag that
 * other packs reference therefore disappears from the registry for everyone. Measured 2026-12-06 on
 * {@code my-biome-is-so-beautiful}: {@code kaleidoscope_tavern}'s main entrypoint aborted at Forbric's
 * deliberately refused {@code FuelValueEvents.BUILD} before {@code ModFluids.registerFluids()}, the
 * registry sweep dropped the 12 constructed-but-unregistered {@code JuiceFluid} holders, and
 * {@code kaleidoscope_tavern}'s copy of {@code data/minecraft/tags/fluid/water.json} appended those 12
 * fluids to {@code minecraft:water}. The whole vanilla {@code minecraft:water} tag then failed to
 * build ("Couldn't load tag minecraft:water as it is missing following references"), which cascaded
 * into {@code minecraft:supports_sugar_cane_adjacently} (it lists {@code #minecraft:water}) and finally
 * into every worldgen element that names {@code #minecraft:water}:
 *
 * <pre>
 * java.lang.IllegalStateException: Missing tag: 'minecraft:water' in 'minecraft:fluid'
 *   at ...RegistryLoadTask$PendingRegistration.loadFromResource(RegistryLoadTask.java:121)
 * </pre>
 *
 * <p>A host where that entrypoint succeeded has all 12 fluids and builds the tag unchanged. This host
 * cannot: the objects are absent. The least-divergent recovery is to keep the tag with the entries
 * that do resolve, so every other pack's reference to it still resolves. The dropped entries are named
 * in one log line per tag, after vanilla's own "Couldn't load tag" line, so the loss is visible and
 * never silent.
 *
 * <p>Gated exactly like the registry sweep and the unregistered-renderer skip: it acts only when
 * {@link FabricBridge#failureCount()} is positive. A healthy process keeps vanilla's contract - a tag
 * with a missing required entry is still omitted and still logged - so a genuinely broken pack is not
 * silently accepted.
 *
 * <p>No tag name, namespace, mod id or pack id appears in the rule. The recovery applies to whatever
 * tag failed, and it is a no-op unless the tag map has an entry that did not build.
 */
@Mixin(TagLoader.class)
public abstract class PartialTagBuildMixin {

    @Shadow
    @Final
    private TagLoader.ElementLookup<Object> elementLookup;

    /**
     * Re-runs the tags that did not build, keeping their resolvable entries.
     *
     * <p>This runs at the RETURN of {@link TagLoader#build}, where the tag id (the builders map key)
     * and the built map are both in hand. It repeats until no tag is salvaged, because a tag that
     * failed only because a <em>nested</em> tag failed can build normally once that nested tag has been
     * salvaged - the dependency order between them is the input map's, not a dependency order.
     */
    @Inject(method = "build", at = @At("RETURN"), cancellable = true)
    private void forbric$keepResolvableEntries(Map<Identifier, List<TagLoader.EntryWithSource>> builders,
            CallbackInfoReturnable<Map<Identifier, List<Object>>> cir) {
        Map<Identifier, List<Object>> built = cir.getReturnValue();

        if (built == null || builders == null || built.size() == builders.size()) {
            // Every tag built: the common case, and no bridge lookup needed.
            return;
        }

        int failures;

        try {
            failures = FabricBridge.get().failureCount();
        } catch (Throwable bridgeNotReady) {
            // Tag loading before Forbric installs its runtime is a normal launch: no failed-entrypoint
            // decision exists yet, so leave vanilla's verdict alone.
            return;
        }

        if (failures <= 0) {
            return;
        }

        try {
            TagEntry.Lookup<Object> lookup = new TagLookupView(elementLookup, built);

            boolean progress = true;

            while (progress) {
                progress = false;

                for (Identifier id : new ArrayList<>(builders.keySet())) {
                    if (built.containsKey(id)) {
                        continue;
                    }

                    List<TagLoader.EntryWithSource> entries = builders.get(id);
                    Set<Object> kept = new LinkedHashSet<>();
                    List<TagLoader.EntryWithSource> dropped = new ArrayList<>();

                    for (TagLoader.EntryWithSource entry : entries) {
                        Consumer<Object> sink = entry.remove() ? kept::remove : kept::add;

                        if (!entry.entry().build(lookup, sink)) {
                            dropped.add(entry);
                        }
                    }

                    if (kept.isEmpty()) {
                        // Nothing resolves at all: keep vanilla's decision (the tag stays absent) and
                        // its own error line.
                        continue;
                    }

                    built.put(id, List.copyOf(kept));
                    progress = true;
                    forbric$logSalvage(id, kept.size(), dropped);
                }
            }
        } catch (Throwable salvageFailed) {
            // A failure here must not make tag loading worse than vanilla's own verdict.
            System.out.println("[Forbric] FORBRIC-TAG-SALVAGE-ERROR " + salvageFailed
                    + " -- tag build left as vanilla reported it");
        }
    }

    private static void forbric$logSalvage(Identifier id, int kept, List<TagLoader.EntryWithSource> dropped) {
        String detail;

        if (dropped.isEmpty()) {
            detail = "dropped=0 -- it failed only because a nested tag it lists had failed, and that tag is"
                    + " now present";
        } else {
            int shown = Math.min(dropped.size(), 12);
            String named = dropped.subList(0, shown).stream()
                    .map(TagLoader.EntryWithSource::toString)
                    .collect(Collectors.joining(", "));
            String tail = dropped.size() > shown ? ", ...(" + (dropped.size() - shown) + " more)" : "";
            detail = "dropped=" + dropped.size() + " droppedEntries=[" + named + tail + "]";
        }

        System.out.println("[Forbric] FORBRIC-TAG-SALVAGE tag=" + id + " kept=" + kept + " " + detail
                + " reason=a Fabric entrypoint failed after constructing these objects and before registering"
                + " them; the tag keeps the entries that do resolve so other packs that reference it still"
                + " resolve, instead of the whole tag disappearing");
    }
}
