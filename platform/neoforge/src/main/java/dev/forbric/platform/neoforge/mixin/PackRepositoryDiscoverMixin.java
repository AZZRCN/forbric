package dev.forbric.platform.neoforge.mixin;

import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.server.packs.repository.Pack;
import net.minecraft.server.packs.repository.PackRepository;

/**
 * Puts the Fabric mod resource packs on the pack list the client actually builds.
 *
 * <h2>Why this is a platform mixin and not a Fabric API module mixin</h2>
 * Upstream Fabric registers its packs from {@code BuiltInPackSource.loadPacks}. Measured on 26.2 with
 * {@code -Dmixin.debug.export=true}: that injection IS applied, but the method is never called on the
 * client, so no mod pack is ever created and {@code Resource.sourcePackId()} reports NeoForge's
 * {@code mod/<id>} instead of the bare mod id. Mods that verify their own assets (Skyblocker calls
 * {@code Blaze3D.youJustLostTheGame()}) then abort the client.
 *
 * <p>The correction was first written as an extra mixin inside the
 * {@code fabric-resource-loader-v1} module. That module's mixin config is required to list exactly
 * upstream's classes by the contract check, so any extra entry is a contract violation by design.
 * The behaviour therefore lives here, where a Forbric-owned class is allowed to exist: the platform
 * build has no {@code net.fabricmc.fabric.impl.*} on its compile class path (measured: 107
 * {@code net.fabricmc.api}/{@code net.fabricmc.loader.api} imports, zero impl imports), so the one
 * class this needs is reached reflectively at the moment the client actually discovers packs.
 *
 * <p>The reflective call is made from the merged handler, i.e. the caller is
 * {@code PackRepository} in the {@code minecraft} module, whose read edges to the Fabric API modules
 * are added by {@link BootstrapModuleReadsMixin} before client startup. The class is located by
 * scanning the live module layer, not by naming a mod id.
 *
 * <p>Failure is never fatal: if the Fabric API class cannot be reached, the original map is left
 * untouched and one line is printed with the reason. The {@code PACK-BRIDGE} line also carries the
 * counts, so "the bridge did not run" and "the bridge ran and changed nothing" stay distinguishable.
 */
@Mixin(PackRepository.class)
public class PackRepositoryDiscoverMixin {

    /** Upstream's client provider; reached reflectively because it is not on the platform class path. */
    private static final String PROVIDER = "net.fabricmc.fabric.impl.resource.pack.ModResourcePackCreator";

    @Inject(method = "discoverAvailable", at = @At("RETURN"), cancellable = true)
    private void forbric$addFabricModPacks(CallbackInfoReturnable<Map<String, Pack>> cir) {
        Map<String, Pack> available = cir.getReturnValue();

        if (available == null || available.isEmpty()) {
            return;
        }

        try {
            Class<?> creator = null;
            java.lang.ModuleLayer layer = PackRepository.class.getModule().getLayer();

            if (layer != null) {
                for (java.lang.Module module : layer.modules()) {
                    ClassLoader loader = module.getClassLoader();

                    if (loader == null) {
                        continue;
                    }
                    try {
                        creator = Class.forName(PROVIDER, false, loader);
                        break;
                    } catch (Throwable ignored) {
                        // Not this module's loader: keep looking.
                    }
                }
            }

            if (creator == null) {
                System.out.println("[Forbric]   PACK-BRIDGE skipped: " + PROVIDER + " is not on any"
                        + " loader in the game layer");
                return;
            }

            Object provider = creator.getField("CLIENT_RESOURCE_PACK_PROVIDER").get(null);
            Method loadPacks = creator.getMethod("loadPacks", Consumer.class);
            Map<String, Pack> mutable = new LinkedHashMap<>(available);
            Set<String> fabricIds = new HashSet<>();

            loadPacks.invoke(provider, (Consumer<Pack>) pack -> {
                if (pack != null && pack.getId() != null) {
                    fabricIds.add(pack.getId());
                    mutable.putIfAbsent(pack.getId(), pack);
                }
            });

            if (!fabricIds.isEmpty()) {
                // A host pack spelled mod/<id> must not shadow the Fabric pack <id> for the same mod.
                mutable.keySet().removeIf(id -> id.startsWith("mod/") && fabricIds.contains(id.substring(4)));
            }

            cir.setReturnValue(mutable);
            System.out.println("[Forbric]   PACK-BRIDGE host=" + available.size() + " fabric="
                    + fabricIds.size() + " result=" + mutable.size());
        } catch (Throwable t) {
            System.out.println("[Forbric]   PACK-BRIDGE unavailable (" + t + ")");
        }
    }
}
