package net.fabricmc.fabric.impl.command;

import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;

/**
 * The whole host integration of this module: one game-bus listener.
 *
 * <h2>Which host facility, where it lives, and how it was measured</h2>
 * NeoForge <b>does</b> have a command-registration event, and it is reachable.
 *
 * <ol>
 *   <li>{@code net.neoforged.neoforge.event.RegisterCommandsEvent} extends
 *       {@code net.neoforged.bus.api.Event} and <b>implements nothing else</b> — in particular it
 *       is <b>not</b> an {@code IModBusEvent}. Measured with {@code javap -v -p} of the deployed
 *       {@code neoforge-26.2.0.88-universal.jar}: {@code super_class: net/neoforged/bus/api/Event},
 *       {@code interfaces: 0}. That is the difference from the two modules that had to refuse
 *       ({@code fabric-entity-events-v1}'s mob-effect events, {@code fabric-key-mapping-api-v1}'s
 *       {@code ClientHooks.onRegisterKeyMappings}), both of which live on FML's mod event bus.</li>
 *   <li>It is posted on {@code NeoForge.EVENT_BUS}. Measured from the deployed
 *       {@code EventHooks.onCommandRegister(CommandDispatcher, CommandSelection, CommandBuildContext)}:
 *       {@code new RegisterCommandsEvent(...)} then
 *       {@code getstatic NeoForge.EVENT_BUS; invokeinterface IEventBus.post}.</li>
 *   <li>Its firing point is where upstream's mixin injects. Measured from the deployed patched
 *       {@code net.minecraft.commands.Commands.<init>}:
 *       <pre>
 *       ...  all of vanilla's own register() calls  ...
 *       789: invokestatic EventHooks.onCommandRegister(dispatcher, selection, buildContext)
 *       799: invokevirtual CommandDispatcher.setConsumer(ExecutionCommandSource.resultConsumer())
 *       802: return
 *       </pre>
 *       Upstream's {@code CommandsMixin} is
 *       {@code @Inject(method = "&lt;init&gt;", at = @At(value = "INVOKE", target = "...CommandDispatcher;setConsumer(...)V"))},
 *       i.e. the default {@code Shift.BEFORE} of offset 799. So the host's event fires at the same
 *       point of the same constructor: after every vanilla command is registered, before
 *       {@code setConsumer}, and the two arguments are the same objects the injector would have
 *       read ({@code this.dispatcher} and the constructor's {@code buildContext} and
 *       {@code selection}, in upstream's own order).</li>
 * </ol>
 *
 * <p>Verdict for upstream's {@code CommandsMixin}: <b>OBSOLETED</b> — the host's own hook is at the
 * injector's anchor, so the injector is unnecessary rather than merely substituted.
 *
 * <h2>The one occasion that differs</h2>
 * Upstream's callbacks all run in one batch at offset 799, <i>after</i> every NeoForge
 * {@code RegisterCommandsEvent} listener has returned. Here they run <i>inside</i> that dispatch,
 * so their order relative to a NeoForge mod that registers the same literal is the bus's order
 * rather than "Fabric last". Nothing inside Fabric's own callback ordering changes. This is
 * recorded by name in the module's {@code fabric.mod.json} and printed at install.
 */
public final class NativeCommandBindings {
	/** The name this divergence is recorded under, in code and in {@code fabric.mod.json}. */
	public static final String DIVERGENCE_CALLBACK_INSIDE_HOST_EVENT =
			NativeCommandDivergences.CALLBACK_INSIDE_HOST_EVENT;

	private static volatile boolean installed;

	private NativeCommandBindings() {
	}

	/** Binds the Fabric event to the host's event. Idempotent. */
	public static synchronized void install() {
		if (installed) {
			return;
		}

		NeoForge.EVENT_BUS.addListener(RegisterCommandsEvent.class, NativeCommandBindings::onRegisterCommands);
		installed = true;

		System.out.println("[Forbric] fabric-command-api-v2 native: registered"
				+ " CommandRegistrationCallback.EVENT <- neo RegisterCommandsEvent"
				+ " (NeoForge.EVENT_BUS, posted by EventHooks.onCommandRegister from Commands.<init>)");
		System.out.println("[Forbric] NATIVE-DIVERGENCE " + DIVERGENCE_CALLBACK_INSIDE_HOST_EVENT + ":"
				+ " Fabric's CommandRegistrationCallback listeners run INSIDE NeoForge's"
				+ " RegisterCommandsEvent dispatch instead of immediately before"
				+ " CommandDispatcher.setConsumer at Commands.<init> offset 799. Same constructor,"
				+ " same dispatcher, same CommandBuildContext, same CommandSelection; the only"
				+ " difference is the order relative to a NeoForge mod listening to the same event.");
	}

	/**
	 * The bridge. Package-visible so the module's own guard can drive the identical code path, and
	 * so that "the guard and the product are the same statement" stays true.
	 */
	static void onRegisterCommands(RegisterCommandsEvent event) {
		NativeCommandProbe.markBridgeFired();
		CommandRegistrationCallback.EVENT.invoker().register(event.getDispatcher(), event.getBuildContext(),
				event.getCommandSelection());
	}
}
