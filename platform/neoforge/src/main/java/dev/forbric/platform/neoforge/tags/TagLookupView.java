package dev.forbric.platform.neoforge.tags;

import java.util.Collection;
import java.util.List;
import java.util.Map;

import net.minecraft.resources.Identifier;
import net.minecraft.tags.TagEntry;
import net.minecraft.tags.TagLoader;

/**
 * The element/tag view a tag build resolves against, for
 * {@code dev.forbric.platform.neoforge.mixin.PartialTagBuildMixin}.
 *
 * <p>This lives in its own package for two measured reasons:
 *
 * <ol>
 *   <li>An anonymous {@code TagEntry.Lookup} inside the mixin is renamed to
 *       {@code TagLoader$Anonymous$<hash>} when Mixin merges it, and FML's
 *       {@code TransformerClassWriter} then fails to resolve that name while computing stack-map
 *       frames: {@code RuntimeException: Cannot find class
 *       net/minecraft/tags/TagLoader$Anonymous$ef17a...} (measured 2026-12-06, world-open registry
 *       load failed before any tag was built).</li>
 *   <li>A <b>named</b> helper inside the mixin package is refused too: Mixin throws
 *       {@code IllegalClassLoadError: ... is in a defined mixin package dev.forbric.platform.neoforge.mixin.*
 *       owned by forbric-platform.mixins.json and cannot be referenced directly} (measured
 *       2026-12-06, the salvage hook caught it and left vanilla's verdict).</li>
 * </ol>
 *
 * <p>The view is exactly the one vanilla's own {@code TagLoader.build} creates: elements are looked up
 * in the loader's own {@code ElementLookup} (required entries through the registration lookup, optional
 * ones through the frozen registry), and a nested {@code #tag} reference reads the map being built.
 */
public final class TagLookupView implements TagEntry.Lookup<Object> {

    private final TagLoader.ElementLookup<Object> elements;
    private final Map<Identifier, List<Object>> built;

    public TagLookupView(TagLoader.ElementLookup<Object> elements, Map<Identifier, List<Object>> built) {
        this.elements = elements;
        this.built = built;
    }

    @Override
    public Object element(Identifier key, boolean required) {
        return this.elements.get(key, required).orElse(null);
    }

    @Override
    public Collection<Object> tag(Identifier key) {
        return this.built.get(key);
    }
}
