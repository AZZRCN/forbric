package dev.forbric.platform.neoforge.mixin;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.server.packs.metadata.MetadataSectionType;

/**
 * Reads a Fabric mod's {@code pack.mcmeta} with Fabric's section set, not NeoForge's.
 *
 * <h2>The defect this fixes</h2>
 * Measured 2026-12-06 on the {@code my-biome-is-so-beautiful} pack: opening a world failed with
 * {@code WorldOpenFlows: Failed to load level data or datapacks}. The underlying exception was
 * {@code JsonParseException: Unknown registry key in ResourceKey[minecraft:root /
 * neoforge:condition_codecs]: terralith:config} while reading the built-in datapacks of
 * {@code terralith}, {@code lithostitched} and {@code tectonic}; the failed metadata made
 * {@link net.minecraft.server.packs.repository.Pack#readMetaAndCreate} return {@code null}, and a
 * Fabric API call site (fabric-resource-loader-v1's {@code registerBuiltinResourcePacks}) then
 * handed that null on until the pack-management mod's wrapper dereferenced it.
 *
 * <p>The three jars are Fabric builds that ship ONE {@code pack.mcmeta} for both loaders. That
 * file contains both a {@code fabric:overlays} section and a {@code neoforge:overlays} section;
 * the conditions in the latter name codecs (for example {@code terralith:config}) that only the
 * mod's NeoForge side registers. On a real Fabric host the NeoForge section is never requested,
 * so it is invisible. On this host NeoForge's patched
 * {@code Pack.readPackMetadata} requests {@code neoforge:overlays} from every pack - including
 * packs served by Fabric API's {@code ModNioPackResources} - and the unknown condition codec
 * makes the whole metadata read fail. This is a host-boundary defect, not a mod defect: it is
 * exactly the class of "the NeoForge half of a Fabric jar leaked into the Fabric lane" that the
 * loader-annotation mask already prevents for classes.
 *
 * <h2>The rule</h2>
 * The target class is the ONLY pack-resources implementation that serves Fabric mod jars. When it
 * is asked for a {@code neoforge:} metadata section, this mixin answers "absent" - the same answer
 * a Fabric host gives, because the type is not part of Fabric's section set. It names no mod and
 * no pack: every Fabric-loaded mod is treated identically, including future ones. The base pack
 * (block/item models, worldgen data, etc.) is untouched; only the NeoForge-only overlay section
 * is not exposed. That is the correct trade: those overlays cannot be evaluated without the
 * NeoForge side of the mod, which this lane deliberately does not run.
 *
 * <p>Reached by target name rather than by a compile-time dependency on Fabric API, the same way
 * {@link PackRepositoryDiscoverMixin} reaches Fabric API's pack provider: the platform build has
 * no {@code net.fabricmc.fabric.impl.*} on its compile class path by design.
 */
@Mixin(targets = "net.fabricmc.fabric.impl.resource.pack.ModNioPackResources", remap = false)
public class FabricModPackMetadataMixin {

    private static final Set<String> REPORTED = new HashSet<>();

    @Inject(method = "getMetadataSection", at = @At("HEAD"), cancellable = true, remap = false)
    private <T> void forbric$hideNeoForgeOnlySections(MetadataSectionType<T> type,
                                                     CallbackInfoReturnable<T> cir) {
        if (type == null) {
            return;
        }
        String name = type.name();
        if (name == null || !name.toLowerCase(Locale.ROOT).startsWith("neoforge:")) {
            return;
        }
        if (REPORTED.add(name)) {
            System.out.println("[Forbric] FABRIC-PACK-METADATA section=" + name
                    + " -> absent for Fabric mod packs (the NeoForge side of a Fabric jar is not loaded here)");
        }
        cir.setReturnValue(null);
    }
}
