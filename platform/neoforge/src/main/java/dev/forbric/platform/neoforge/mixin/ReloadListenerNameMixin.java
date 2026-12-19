package dev.forbric.platform.neoforge.mixin;

import java.util.Locale;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import net.minecraft.resources.Identifier;
import net.neoforged.neoforge.client.resources.VanillaClientListeners;

/**
 * Gives a compatibility-layer-created reload listener a name instead of aborting the client.
 *
 * <h2>Measured failure</h2>
 * <pre>
 *   java.lang.IllegalArgumentException: A key for the reload listener
 *     net.minecraft.client.Minecraft$$Lambda/0x... was not provided in VanillaClientListeners!
 *     at net.neoforged.neoforge.client.event.AddClientReloadListenersEvent.lookupName
 * </pre>
 *
 * <p>{@code lookupName} looks the listener's class up in {@code VanillaClientListeners} with an
 * exact {@code Class} match and throws when it is absent. A listener authored inside
 * {@code Minecraft} as a lambda (or injected by the Fabric compatibility layer before the event
 * fires) has no vanilla key, and the key is only used for dependency ordering — aborting the whole
 * client is not a proportional response for a compatibility layer.
 *
 * <p>The redirect returns a stable synthetic key derived from the class name when the vanilla
 * lookup returns {@code null}, and the vanilla key otherwise, so NeoForge's own ordering is
 * untouched.
 */
@Mixin(targets = "net.neoforged.neoforge.client.event.AddClientReloadListenersEvent")
public abstract class ReloadListenerNameMixin {

    @Redirect(method = "lookupName", at = @At(value = "INVOKE",
            target = "Lnet/neoforged/neoforge/client/resources/VanillaClientListeners;"
                    + "getNameForClass(Ljava/lang/Class;)Lnet/minecraft/resources/Identifier;"))
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Identifier forbric$nameForUnknownListener(Class<?> listenerClass) {
        Identifier key = VanillaClientListeners.getNameForClass((Class) listenerClass);
        if (key != null) {
            return key;
        }
        String path = "reload_listener/"
                + listenerClass.getName().toLowerCase(Locale.ROOT).replace('.', '/').replace('$', '_');
        Identifier synthetic = Identifier.fromNamespaceAndPath("forbric", path);
        System.out.println("[Forbric] RELOAD-LISTENER-NAME " + listenerClass.getName()
                + " has no vanilla key; using " + synthetic);
        return synthetic;
    }
}
