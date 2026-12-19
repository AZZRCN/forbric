package net.fabricmc.fabric.impl.networking;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

import net.minecraft.network.Connection;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;
import net.minecraft.server.network.ServerHandshakePacketListenerImpl;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;

import net.fabricmc.fabric.api.networking.v1.FabricServerConfigurationPacketListenerImpl;
import net.fabricmc.fabric.api.networking.v1.context.PacketContextProvider;

/**
 * Asserts, at runtime, that this module's {@code fabric-networking-api-v1.classtweaker} directives
 * actually took effect on the classes the host loads.
 *
 * <h2>Why a guard and not a comment</h2>
 * A {@code transitive-inject-interface} that silently did not apply leaves every class file in this
 * jar intact and every CONTRACT-CHECK assertion green: the interface is <em>published</em> either
 * way. What it breaks is a runtime answer — {@code listener instanceof
 * FabricServerConfigurationPacketListenerImpl} would be {@code false} and
 * {@code data-attachment}'s {@code handler.addTask(...)} would throw {@code ClassCastException} in
 * the middle of a player login, far from the cause. The same is true of the widened
 * {@code configurationTasks} field: without it {@code addTask} throws
 * {@code IllegalAccessError} at the first call rather than at load.
 *
 * <p>So this runs from {@link NativeBootstrap#install()} on every launch and throws on the spot.
 * It reports its own denominator every time, including the classes it had to skip, because "no
 * failures" from a loop that never ran is not evidence.
 *
 * <p>It proves the <b>structural</b> precondition. It does not prove that a task appended to a live
 * connection is then started by the host — that needs a real handshake and is recorded separately in
 * {@code probe/evidence/}.
 */
public final class ConfigurationTaskInjectionGuard {

	private ConfigurationTaskInjectionGuard() {
	}

	public static void assertInjected() {
		List<String> failures = new ArrayList<>();
		List<String> skipped = new ArrayList<>();
		int checked = 0;

		checked += check(failures, ServerConfigurationPacketListenerImpl.class,
				FabricServerConfigurationPacketListenerImpl.class);
		checked += check(failures, ServerCommonPacketListenerImpl.class, PacketContextProvider.class);
		checked += check(failures, ServerLoginPacketListenerImpl.class, PacketContextProvider.class);
		checked += check(failures, ServerHandshakePacketListenerImpl.class, PacketContextProvider.class);
		checked += check(failures, ServerPlayer.class, PacketContextProvider.class);
		checked += check(failures, Connection.class, PacketContextProvider.class);

		// The client half of upstream's own directive set. Class.forName rather than class literals:
		// naming these by type would make THIS class fail to verify on a dedicated server, which is
		// the opposite of what a guard should do.
		if (isClientPresent()) {
			for (String name : new String[] {
					"net.minecraft.client.multiplayer.ClientHandshakePacketListenerImpl",
					"net.minecraft.client.multiplayer.ClientCommonPacketListenerImpl",
					"net.minecraft.client.player.LocalPlayer" }) {
				Class<?> target = loadOrNull(name);

				if (target == null) {
					skipped.add(name + " not loaded");
					continue;
				}

				checked += check(failures, target, PacketContextProvider.class);
			}
		} else {
			skipped.add("3 client connection class(es): net.minecraft.client.Minecraft is absent");
		}

		// The widened field, and its shape. Both halves matter: a public field of the wrong type
		// would let this module compile against a host that no longer keeps the queue where it was.
		Field queue = null;

		try {
			queue = ServerConfigurationPacketListenerImpl.class.getDeclaredField("configurationTasks");
			checked++;

			if (!Modifier.isPublic(queue.getModifiers())) {
				failures.add("field ServerConfigurationPacketListenerImpl.configurationTasks is not public"
						+ " (modifiers=" + Modifier.toString(queue.getModifiers()) + "); the class-tweaker"
						+ " directive accessible field did not take effect, and addTask will throw"
						+ " IllegalAccessError at its first call");
			}

			if (queue.getType() != java.util.Queue.class) {
				failures.add("field ServerConfigurationPacketListenerImpl.configurationTasks has type "
						+ queue.getType().getName() + ", not java.util.Queue; the host's field changed shape");
			}
		} catch (NoSuchFieldException e) {
			failures.add("ServerConfigurationPacketListenerImpl declares no field configurationTasks;"
					+ " the host moved the configuration-task queue and addTask can no longer reach it");
		}

		if (!failures.isEmpty()) {
			throw new IllegalStateException("[Forbric] fabric-networking-api-v1: the configuration-task"
					+ " interface injection did NOT take effect (" + checked + " target(s) checked, "
					+ skipped.size() + " skipped). This module's fabric.mod.json declares"
					+ " fabric-networking-api-v1.classtweaker and the bootstrap must apply it before any"
					+ " game class loads. Failures:\n  - " + String.join("\n  - ", failures));
		}

		System.out.println("[Forbric] fabric-networking-api-v1 native: config-task injection verified - "
				+ checked + " target(s) implement the injected interface(s) and the widened"
				+ " configurationTasks field is public java.util.Queue"
				+ (skipped.isEmpty() ? "" : "; skipped " + skipped.size() + ": " + String.join("; ", skipped)));
	}

	private static int check(List<String> failures, Class<?> target, Class<?> injected) {
		if (!injected.isAssignableFrom(target)) {
			failures.add(target.getName() + " does not implement " + injected.getName()
					+ "; its classtweaker inject-interface directive did not take effect");
		}

		return 1;
	}

	private static Class<?> loadOrNull(String binaryName) {
		try {
			return Class.forName(binaryName, false, ConfigurationTaskInjectionGuard.class.getClassLoader());
		} catch (ClassNotFoundException | LinkageError notOnThisSide) {
			return null;
		}
	}

	private static boolean isClientPresent() {
		return loadOrNull("net.minecraft.client.Minecraft") != null;
	}
}
