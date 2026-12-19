package net.fabricmc.fabric.api.networking.v1;

import net.minecraft.server.network.ConfigurationTask;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;

/**
 * The interface upstream's mixin injects into {@code ServerConfigurationPacketListenerImpl} so that
 * a mod can add configuration tasks to a live connection.
 *
 * <h2>Implemented on the host, by interface injection rather than by a mixin</h2>
 * Upstream's {@code ServerConfigurationPacketListenerImplMixin} makes the host class implement this
 * interface. Forbric does not patch Minecraft, but it does inject interfaces through a class
 * tweaker, and this module's own {@code fabric-networking-api-v1.classtweaker} declares
 * {@code transitive-inject-interface ServerConfigurationPacketListenerImpl
 * FabricServerConfigurationPacketListenerImpl} — upstream's own line, taken from upstream's own file.
 * {@code listener instanceof FabricServerConfigurationPacketListenerImpl} is therefore <b>true</b>
 * on a live connection, and a cast succeeds.
 *
 * <p>Before 2026-10-23 this interface was published but never injected, and both defaults threw.
 * The two lines that made that unnecessary were measured, not assumed:
 *
 * <ul>
 *   <li>{@code addTask} appends to the very queue the host polls. The deployed class declares
 *       {@code private final java.util.Queue<ConfigurationTask> configurationTasks}, its constructor
 *       assigns {@code new java.util.concurrent.ConcurrentLinkedQueue()}, and the module's
 *       classtweaker widens the field. That is <b>the same queue object</b> upstream's mixin shadows,
 *       so this is not a re-implementation of the behaviour — it is the same field.</li>
 *   <li>{@code completeTask} forwards to the host's own {@code public void finishCurrentTask(Type)},
 *       which disassembles to: read {@code currentTask}, throw {@code IllegalStateException} if its
 *       type does not {@code equals} the argument, set {@code currentTask = null}, then call
 *       {@code startNextTask()} — exactly what upstream's own non-early path does.</li>
 * </ul>
 *
 * <h2>The one divergence that remains, stated rather than hidden</h2>
 * Upstream's {@code completeTask} has a second branch: while its <i>early task</i> window is open it
 * checks the running task itself, nulls it and re-enters {@code startConfiguration()} instead of
 * calling {@code finishCurrentTask}. That window is opened by upstream's
 * {@code @Inject(method = "startConfiguration")} and its {@code ServerConfigurationNetworkAddon},
 * neither of which this module reproduces (it ships no mixin at all). Calls made before the host has
 * started a task therefore reach the host's {@code finishCurrentTask} and throw the host's
 * {@code IllegalStateException} — the same class of failure, raised by the host rather than by this
 * module, and it names the two types involved rather than guessing.
 *
 * <p>{@code addTask} has no such caveat: {@code configurationTasks} is the host's queue and is
 * mutable at any time, which is upstream's semantics too.
 */
public interface FabricServerConfigurationPacketListenerImpl {

	default void addTask(ConfigurationTask task) {
		((ServerConfigurationPacketListenerImpl) this).configurationTasks.add(task);
	}

	default void completeTask(ConfigurationTask.Type type) {
		((ServerConfigurationPacketListenerImpl) this).finishCurrentTask(type);
	}
}
