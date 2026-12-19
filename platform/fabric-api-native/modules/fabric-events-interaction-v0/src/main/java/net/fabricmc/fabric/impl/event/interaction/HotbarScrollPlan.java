package net.fabricmc.fabric.impl.event.interaction;

/**
 * What the client hotbar-scroll listener must do, given what the Fabric {@code ALLOW} callback
 * answered.
 *
 * <h2>Why this rule is a named, game-free object</h2>
 * The first version of this module cancelled {@code InputEvent.MouseScrollingEvent}
 * <b>unconditionally</b> — on the allow path as well as the deny path — while its Javadoc and its
 * runtime divergence string both described the cancellation as the price of <i>refusing</i> the
 * scroll. A live-client run measured what that actually did:
 *
 * <pre>
 * hostevent=host.MouseScrollingEvent.LOWEST_default         observed=0
 * hostevent=host.MouseScrollingEvent.LOWEST_receiveCanceled observed=2
 * finding scroll.allow.canceledBeforeLowestReached=true
 * finding scroll.deny.canceledBeforeLowestReached=true
 * </pre>
 *
 * <p>Two fixture drives, one with {@code ALLOW} answering {@code true} and one with it answering
 * {@code false}; in <b>both</b>, a probe at {@code EventPriority.LOWEST} with the default
 * {@code receiveCanceled=false} was never called, because the event was already cancelled. So a mod
 * that handled the scroll and let it through still silenced every other
 * {@code MouseScrollingEvent} listener — the exact silent, cross-mod failure this project exists to
 * prevent.
 *
 * <p>The rule is therefore not written as a boolean living in an {@code if} inside a listener; it is
 * this object, so that the rule and the claim about the rule are the same thing and
 * {@code ContractCheck} can assert its truth table without a game. {@link ClientBindings} contains no
 * {@code setCanceled} call that this object did not ask for.
 *
 * <h2>The three answers, and where the remaining superset is</h2>
 * <ul>
 *   <li><b>ALLOW denied</b> — the host event is cancelled. Upstream's {@code return false} skips
 *       {@code Inventory.setSelectedSlot} and lets the rest of {@code MouseHandler.onScroll} run;
 *       NeoForge's event has no narrower mechanism, so cancelling stops the whole scroll input. That
 *       is a <b>residual superset</b> and it is declared.</li>
 *   <li><b>ALLOW granted</b> — the host event is <b>not</b> cancelled and this module does <b>not</b>
 *       touch the slot. {@code MouseHandler.onScroll} continues to line 237 and calls
 *       {@code inventory.setSelectedSlot(ScrollWheelHandler.getNextScrollWheelSelection(wheel,
 *       inventory.getSelectedSlot(), Inventory.getSelectionSize()))}, which is the call upstream
 *       wraps, with the arguments this module re-derived. Every other listener on the host event
 *       therefore runs, which is the point.</li>
 *   <li><b>ALLOW granted, AFTER</b> — {@code AFTER} cannot be fired inline any more: the host applies
 *       the slot change <i>after</i> this listener returns. It is dispatched from the client's own
 *       task queue ({@code Minecraft.execute}) instead, on the same thread, after the host has
 *       applied the change. That the deferral is new is itself a declared divergence.</li>
 * </ul>
 */
public final class HotbarScrollPlan {

	private static final HotbarScrollPlan GRANTED = new HotbarScrollPlan(false, false, false);
	private static final HotbarScrollPlan DENIED = new HotbarScrollPlan(true, false, false);

	private final boolean cancelHostEvent;
	private final boolean applySlotChangeHere;
	private final boolean fireAfterImmediately;

	private HotbarScrollPlan(boolean cancelHostEvent, boolean applySlotChangeHere, boolean fireAfterImmediately) {
		this.cancelHostEvent = cancelHostEvent;
		this.applySlotChangeHere = applySlotChangeHere;
		this.fireAfterImmediately = fireAfterImmediately;
	}

	/** The plan for an {@code ALLOW} answer. */
	public static HotbarScrollPlan of(boolean allow) {
		return allow ? GRANTED : DENIED;
	}

	/** Whether the host's {@code MouseScrollingEvent} must be cancelled. */
	public boolean cancelHostEvent() {
		return cancelHostEvent;
	}

	/** Whether this module applies the slot change itself (it must not, on either path). */
	public boolean applySlotChangeHere() {
		return applySlotChangeHere;
	}

	/** Whether {@code ClientHotbarScrollEvents.AFTER} may be dispatched inline. */
	public boolean fireAfterImmediately() {
		return fireAfterImmediately;
	}

	@Override
	public String toString() {
		return "HotbarScrollPlan[cancelHostEvent=" + cancelHostEvent
				+ " applySlotChangeHere=" + applySlotChangeHere
				+ " fireAfterImmediately=" + fireAfterImmediately + "]";
	}
}
