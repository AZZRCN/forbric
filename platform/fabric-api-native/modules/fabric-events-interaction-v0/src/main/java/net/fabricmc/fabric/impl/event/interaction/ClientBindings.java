package net.fabricmc.fabric.impl.event.interaction;

import net.minecraft.client.Minecraft;
import net.minecraft.client.ScrollWheelHandler;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.level.block.state.BlockState;

import net.neoforged.neoforge.client.event.InputEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.block.BreakBlockEvent;

import net.fabricmc.fabric.api.event.client.player.ClientHotbarScrollEvents;
import net.fabricmc.fabric.api.event.client.player.ClientPlayerBlockBreakEvents;

/**
 * Wires this module's client-side events.
 *
 * <p>Loaded only on a client: {@link NativeBootstrap} calls {@link #installClient()} through a
 * separate method precisely so that this class is never resolved on a dedicated server, where
 * {@code net.minecraft.client.Minecraft} does not exist.
 *
 * <p>The client half of this module is compiled and ledgered, but this project's acceptance
 * harness runs a dedicated server and has <b>not</b> exercised it on a live client. That is stated
 * in the evidence report rather than implied.
 */
public final class ClientBindings {

	private ClientBindings() {
	}

	static void installClient() {
		bindClientBlockBreak();
		bindHotbarScroll();
	}

	// ------------------------------------------------------------------
	// ClientPlayerBlockBreakEvents.AFTER
	// ------------------------------------------------------------------

	private static void bindClientBlockBreak() {
		// MultiPlayerGameMode.destroyBlock posts BreakBlockEvent at its line 120 and calls
		// Block.destroy at its line 150; upstream injects at the latter. The event therefore fires a
		// few statements earlier in the same method, with the same pos and the same pre-break state.
		NeoForge.EVENT_BUS.addListener(BreakBlockEvent.class, event -> {
			if (!(event.getLevel() instanceof ClientLevel clientLevel)) {
				// The host posts BreakBlockEvent from the server side too. This listener is the
				// client-side event, so the level type is the filter.
				return;
			}

			Minecraft client = Minecraft.getInstance();

			if (client == null || client.player == null) {
				return;
			}

			NativeEventProbe.sourceFired("ClientPlayerBlockBreakEvents.AFTER");
			NativeEventProbe.reportOnce("ClientPlayerBlockBreakEvents.AFTER",
					"fires from BreakBlockEvent, posted by CommonHooks.fireBlockBreak in"
							+ " MultiPlayerGameMode.destroyBlock (deployed patched source line 120); upstream"
							+ " injects at the Block.destroy call in that same method (line 150). The arguments"
							+ " are identical - the event carries the same pos and the same pre-break"
							+ " BlockState that upstream captures as oldState - but a listener that reads the"
							+ " LEVEL at pos instead of the state argument sees the block still present here"
							+ " and already removed on Fabric");

			LocalPlayer player = client.player;
			BlockState state = event.getState();
			ClientPlayerBlockBreakEvents.AFTER.invoker()
					.afterBlockBreak(clientLevel, player, event.getPos(), state);
			NativeEventProbe.dispatched("ClientPlayerBlockBreakEvents.AFTER");
		});
	}

	// ------------------------------------------------------------------
	// ClientHotbarScrollEvents
	// ------------------------------------------------------------------

	private static void bindHotbarScroll() {
		// NeoForge posts MouseScrollingEvent from ClientHooks.onMouseScroll, inside
		// MouseHandler.onScroll, before the host's hotbar arithmetic. Upstream wraps
		// Inventory.setSelectedSlot a few statements later, so it reads the host's own currentSlot and
		// newSlot. Both slot numbers are re-derived here with the host's own helper so they agree.
		//
		// WHAT THIS LISTENER MUST NOT DO, and used to: cancel the host event unconditionally. A
		// live-client run measured that an ALLOW that granted the scroll still cancelled
		// MouseScrollingEvent, so a probe at EventPriority.LOWEST with the default
		// receiveCanceled=false was never called - a mod that let the scroll through silenced every
		// other listener on the event. The rule now lives in HotbarScrollPlan, asserted by
		// ContractCheck without a game, and this method contains no setCanceled call that plan did
		// not ask for.
		NeoForge.EVENT_BUS.addListener(InputEvent.MouseScrollingEvent.class, event -> {
			Minecraft client = Minecraft.getInstance();

			if (client == null || client.player == null || client.gui.screen() != null) {
				return;
			}

			LocalPlayer player = client.player;

			if (player.isSpectator()) {
				// The host routes a spectator's scroll to the spectator GUI or to flying speed and
				// never reaches setSelectedSlot, so upstream's wrap point does not run either.
				return;
			}

			Inventory inventory = player.getInventory();
			int accumulatedY = event.getAccumulatedScrollY();
			int accumulatedX = event.getAccumulatedScrollX();
			int wheel = accumulatedY == 0 ? -accumulatedX : accumulatedY;
			int currentSlot = inventory.getSelectedSlot();
			int selectionSize = Inventory.getSelectionSize();
			int newSlot = ScrollWheelHandler.getNextScrollWheelSelection(wheel, currentSlot, selectionSize);

			NativeEventProbe.sourceFired("ClientHotbarScrollEvents.ALLOW");
			NativeEventProbe.reportOnce("ClientHotbarScrollEvents.ALLOW",
					"fires from InputEvent.MouseScrollingEvent (ClientHooks.onMouseScroll,"
							+ " MouseHandler.onScroll line 227); upstream wraps Inventory.setSelectedSlot"
							+ " (line 237) a few statements later. Differences a listener can observe: (1) the"
							+ " current and new slots are re-derived with the host's own"
							+ " ScrollWheelHandler.getNextScrollWheelSelection and Inventory.getSelectionSize,"
							+ " because the event fires before the host computes them; (2) when ALLOW returns"
							+ " FALSE the host event is cancelled, which stops the whole mouse-scroll input and so"
							+ " also silences every other MouseScrollingEvent listener, where upstream returning"
							+ " false only skips the slot change; (3) when ALLOW returns TRUE the event is NOT"
							+ " cancelled and this module does not touch the slot - the host applies it at line"
							+ " 237 - so ClientHotbarScrollEvents.AFTER, which upstream fires inline from the"
							+ " setSelectedSlot wrap, is dispatched here from the client's own task queue after"
							+ " the host has applied the change");

			boolean allow = ClientHotbarScrollEvents.ALLOW.invoker()
					.allowScroll(inventory, currentSlot, newSlot,
							event.getScrollDeltaX(), event.getScrollDeltaY());
			NativeEventProbe.dispatched("ClientHotbarScrollEvents.ALLOW");

			HotbarScrollPlan plan = HotbarScrollPlan.of(allow);

			if (plan.cancelHostEvent()) {
				// The residual superset, declared above and in the module metadata: upstream's
				// "return false" only skips the slot change, whereas cancelling the host event also
				// removes the input from every other listener.
				event.setCanceled(true);
				return;
			}

			if (plan.applySlotChangeHere()) {
				// Unreachable by construction - the plan never asks for it - and kept as a hard
				// failure rather than a silent no-op if a future edit makes it ask.
				throw new IllegalStateException("[Forbric] HotbarScrollPlan asked this listener to apply the"
						+ " slot change itself; that duplicates the host's own setSelectedSlot at"
						+ " MouseHandler.onScroll:237 and would apply the scroll twice");
			}

			// Before the host's change, which is what BEFORE means upstream too.
			NativeEventProbe.sourceFired("ClientHotbarScrollEvents.BEFORE");
			ClientHotbarScrollEvents.BEFORE.invoker()
					.beforeScroll(inventory, currentSlot, newSlot,
							event.getScrollDeltaX(), event.getScrollDeltaY());
			NativeEventProbe.dispatched("ClientHotbarScrollEvents.BEFORE");

			// AFTER must observe the host's own change, and the host applies it after this listener
			// returns, so it cannot be inline. Same thread, same client task queue, one step later.
			if (!plan.fireAfterImmediately()) {
				int firedCurrent = currentSlot;
				int firedNew = newSlot;
				client.execute(() -> {
					NativeEventProbe.sourceFired("ClientHotbarScrollEvents.AFTER");
					ClientHotbarScrollEvents.AFTER.invoker()
							.afterScroll(inventory, firedCurrent, firedNew,
									event.getScrollDeltaX(), event.getScrollDeltaY());
					NativeEventProbe.dispatched("ClientHotbarScrollEvents.AFTER");
				});
			}
		});
	}
}
