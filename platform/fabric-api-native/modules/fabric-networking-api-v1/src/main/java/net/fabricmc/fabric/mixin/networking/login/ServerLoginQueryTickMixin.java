package net.fabricmc.fabric.mixin.networking.login;

import com.mojang.authlib.GameProfile;

import net.minecraft.server.network.ServerLoginPacketListenerImpl;

import net.fabricmc.fabric.impl.networking.login.ServerLoginQueryAddon;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Holds the login open while a mod's login queries are outstanding.
 *
 * <h2>The anchor, and why it is this one</h2>
 * Upstream's {@code ServerLoginPacketListenerImplMixin} redirects exactly one call inside
 * {@code tick}: the {@code INVOKE} of {@code verifyLoginAndFinishConnectionSetup(GameProfile)},
 * which is the instruction that moves the login out of {@code VERIFYING} and towards a finished
 * handshake. Replacing it with {@code if (queryTick()) verifyLoginAndFinishConnectionSetup(...)}
 * is upstream's own shape, and it is the only place a query can be both <b>sent</b> (the first
 * query tick) and <b>waited for</b> without racing the state machine.
 *
 * <p>Measured 2026-10-26 with {@code javap -p -c} on {@code minecraft-patched-26.2.0.88.jar}:
 * {@code tick} calls that method at offset 21 under
 * {@code state == VERIFYING}, and the method is private but called with
 * {@code invokevirtual} (a nestmate call), so the {@code @Redirect} target below resolves. The
 * {@code @Shadow} upgrades the private method to {@code protected}, which Mixin permits and which
 * is what lets this handler make the original call.
 *
 * <h2>What happens when no mod sends a query</h2>
 * {@link ServerLoginQueryAddon#queryTick()} fires {@code QUERY_START} on its first call and
 * returns true immediately when neither a channel nor a future is outstanding, so a login with no
 * login-query listeners behaves exactly as it did before this mixin existed.
 *
 * <h2>What the synchroniser means here</h2>
 * {@code ServerLoginNetworking.LoginSynchronizer.waitFor(future)} adds to the addon's
 * {@code waits}; {@code queryTick()} removes completed futures and answers true only when the
 * channel map and the wait queue are both empty. That is upstream's semantics, not an
 * approximation: a receiver that wants the login to wait for a server-thread task passes
 * {@code server.submit(...)}'s future and the login does not proceed until it is done.
 */
@Mixin(ServerLoginPacketListenerImpl.class)
public abstract class ServerLoginQueryTickMixin {

	@Shadow
	protected abstract void verifyLoginAndFinishConnectionSetup(GameProfile gameProfile);

	@Redirect(method = "tick", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/server/network/ServerLoginPacketListenerImpl;verifyLoginAndFinishConnectionSetup(Lcom/mojang/authlib/GameProfile;)V"))
	private void forbric$holdLoginForQueries(ServerLoginPacketListenerImpl instance, GameProfile gameProfile) {
		ServerLoginQueryAddon addon = ServerLoginQueryAddon.get(instance);

		if (addon == null || addon.queryTick()) {
			this.verifyLoginAndFinishConnectionSetup(gameProfile);
		}
	}
}
