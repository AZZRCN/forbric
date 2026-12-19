package net.fabricmc.fabric.impl.event.interaction;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;

import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.player.AttackEntityEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.entity.player.UseItemOnBlockEvent;
import net.neoforged.neoforge.event.level.block.BreakBlockEvent;

import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.BlockEvents;
import net.fabricmc.fabric.api.event.player.ItemEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;

/**
 * Wires the interaction module's Fabric events onto the real NeoForge event bus.
 *
 * <h2>Rules this class follows</h2>
 * <ol>
 *   <li><b>The event class is always passed explicitly.</b> {@code addListener(Class<T>,
 *       Consumer<T>)} rather than the one-argument overload. The deployed {@code bus-8.0.5}
 *       derives the event type from the lambda's <i>generic signature</i>; with the one-argument
 *       form {@code javac} may infer {@code T = Event} and the listener is registered for the
 *       wrong type, which the bus only logs about. Passing the class removes the inference.</li>
 *   <li><b>The probe is told before the dispatch.</b> {@link NativeEventProbe#sourceFired(String)}
 *       runs before any Fabric listener, so a listener that throws cannot make the event look
 *       like it never arrived.</li>
 *   <li><b>Nothing is swallowed.</b> There is no {@code catch (Throwable)} around a dispatch. A
 *       listener exception propagates into the host's bus exactly as it would on Fabric.</li>
 *   <li><b>Divergences are reported once, when the event fires.</b> Not at install time, because a
 *       divergence that never becomes observable during a run is not evidence of anything.</li>
 * </ol>
 *
 * <h2>Threading</h2>
 * No thread and no executor: each Fabric event fires on whichever thread the host used, as on
 * Fabric, whose events are synchronous.
 */
public final class NativeEventBindings {

	private NativeEventBindings() {
	}

	/** Wire every server-side event. Idempotent. */
	static void installServer() {
		bindAttackBlock();
		bindAttackEntity();
		bindBlockInteract();
		bindItemInteract();
		bindBlockBreak();
		bindUseBlock();
		bindUseEntity();
		bindUseItem();
	}

	// ------------------------------------------------------------------
	// AttackBlockCallback
	// ------------------------------------------------------------------

	private static void bindAttackBlock() {
		NeoForge.EVENT_BUS.addListener(PlayerInteractEvent.LeftClickBlock.class, event -> {
			// Upstream's injector only runs for START_DESTROY_BLOCK; NeoForge's event is also posted
			// for STOP, ABORT and the client's CLIENT_HOLD. Filtering on the converted action is the
			// same predicate upstream's early `if` applies.
			if (event.getAction() != PlayerInteractEvent.LeftClickBlock.Action.START) {
				return;
			}

			NativeEventProbe.sourceFired("AttackBlockCallback.EVENT");
			NativeEventProbe.reportOnce("AttackBlockCallback.EVENT",
					"fires from the HEAD of ServerPlayerGameMode.handleBlockBreakAction"
							+ " (deployed patched source line 154) / MultiPlayerGameMode.startDestroyBlock and"
							+ " continueDestroyBlock; upstream's injector is at the same method but after the"
							+ " interaction-range, spawn-protection, mayInteract and blockActionRestricted"
							+ " checks. This event is therefore a SUPERSET of upstream's: it can fire for a"
							+ " left-click upstream would not reach. The listener's return value is honoured"
							+ " identically - anything but PASS cancels, as upstream's cir.cancel() does");

			InteractionResult result = AttackBlockCallback.EVENT.invoker()
					.interact(event.getEntity(), event.getLevel(), InteractionHand.MAIN_HAND, event.getPos(), event.getFace());
			NativeEventProbe.dispatched("AttackBlockCallback.EVENT");

			if (result != InteractionResult.PASS) {
				event.setCanceled(true);
			}
		});
	}

	// ------------------------------------------------------------------
	// AttackEntityCallback
	// ------------------------------------------------------------------

	private static void bindAttackEntity() {
		NeoForge.EVENT_BUS.addListener(AttackEntityEvent.class, event -> {
			NativeEventProbe.sourceFired("AttackEntityCallback.EVENT");
			NativeEventProbe.reportOnce("AttackEntityCallback.EVENT",
					"fires from the first statement of Player.attack(Entity) (the host's"
							+ " CommonHooks.onPlayerAttackTarget call, deployed patched source line 1002), which"
							+ " is upstream's HEAD. Hand and hit result are MAIN_HAND and null because"
							+ " upstream's own mixin hard-codes exactly those. The divergence is afterwards:"
							+ " NeoForge moved Player.onAttack() - which resets the attack-strength ticker -"
							+ " from the head of attack() to its end (lines 1067-1068), so a cancelled attack"
							+ " skips that reset here whereas on Fabric the callback's HEAD already preceded it");

			Player player = event.getEntity();
			InteractionResult result = AttackEntityCallback.EVENT.invoker()
					.interact(player, player.level(), InteractionHand.MAIN_HAND, event.getTarget(), null);
			NativeEventProbe.dispatched("AttackEntityCallback.EVENT");

			if (result != InteractionResult.PASS) {
				event.setCanceled(true);
			}
		});
	}

	// ------------------------------------------------------------------
	// BlockEvents
	// ------------------------------------------------------------------

	private static void bindBlockInteract() {
		// Fired from BlockBehaviour.BlockStateBase.useItemOn, which is upstream's own injection
		// method (BlockBehaviourBlockStateBaseMixin @At("HEAD")). NeoForge posts this phase at the
		// head of that same method, so this is not a mapping: it is the same point.
		NeoForge.EVENT_BUS.addListener(UseItemOnBlockEvent.class, event -> {
			if (event.getUsePhase() != UseItemOnBlockEvent.UsePhase.BLOCK) {
				return;
			}

			NativeEventProbe.sourceFired("BlockEvents.USE_ITEM_ON");
			Level level = event.getLevel();
			BlockPos pos = event.getPos();
			BlockState state = level.getBlockState(pos);
			ItemStack stack = event.getPlayer().getItemInHand(event.getHand());

			InteractionResult result = BlockEvents.USE_ITEM_ON.invoker()
					.useItemOn(stack, state, level, pos, event.getPlayer(), event.getHand(),
							new BlockHitResult(event.getUseOnContext().getClickLocation(), event.getFace(), pos,
									event.getUseOnContext().isInside()));
			NativeEventProbe.dispatched("BlockEvents.USE_ITEM_ON");

			if (result != null) {
				event.cancelWithResult(result);
			}
		});
	}

	// ------------------------------------------------------------------
	// ItemEvents
	// ------------------------------------------------------------------

	private static void bindItemInteract() {
		NeoForge.EVENT_BUS.addListener(UseItemOnBlockEvent.class, event -> {
			if (event.getUsePhase() != UseItemOnBlockEvent.UsePhase.ITEM_AFTER_BLOCK) {
				return;
			}

			NativeEventProbe.sourceFired("ItemEvents.USE_ON");
			UseOnContext context = event.getUseOnContext();

			InteractionResult result = ItemEvents.USE_ON.invoker().useOn(context);
			NativeEventProbe.dispatched("ItemEvents.USE_ON");

			if (result != null) {
				event.cancelWithResult(result);
			}
		});

		NeoForge.EVENT_BUS.addListener(PlayerInteractEvent.RightClickItem.class, event -> {
			NativeEventProbe.sourceFired("ItemEvents.USE");
			NativeEventProbe.reportOnce("ItemEvents.USE",
					"fires from CommonHooks.onItemRightClick / ServerPlayerGameMode.useItem (deployed"
							+ " patched source line 337) and MultiPlayerGameMode.useItem; upstream's mixin"
							+ " wraps the Item.use call INSIDE ItemStack.use instead. Both short-circuit on a"
							+ " non-null result, but a mod that calls ItemStack.use directly - outside the"
							+ " right-click path - reaches upstream's event and NOT this one. NeoForge also"
							+ " posts this after the spectator and item-cooldown guards, where upstream's HEAD"
							+ " precedes them");

			InteractionResult result = ItemEvents.USE.invoker()
					.use(event.getLevel(), event.getEntity(), event.getHand());
			NativeEventProbe.dispatched("ItemEvents.USE");

			if (result != null) {
				event.setCancellationResult(result);
				event.setCanceled(true);
			}
		});
	}

	// ------------------------------------------------------------------
	// PlayerBlockBreakEvents
	// ------------------------------------------------------------------

	private static void bindBlockBreak() {
		// One host event carries both Fabric events. Upstream's own mixin does the same thing: on a
		// false BEFORE it invokes CANCELED itself with the same five arguments and cancels the break.
		NeoForge.EVENT_BUS.addListener(BreakBlockEvent.class, event -> {
			LevelAccessor accessor = event.getLevel();

			if (!(accessor instanceof Level level)) {
				// BreakBlockEvent extends BlockEvent, whose level is a LevelAccessor. Every posting
				// site in the deployed sources passes a Level (server and client destroyBlock), so
				// this branch is unreachable; if it ever is reached, saying so beats a ClassCastException
				// with no context.
				System.out.println("[Forbric] fabric-events-interaction-v0: BreakBlockEvent carried a"
						+ " LevelAccessor that is not a Level (" + accessor.getClass().getName()
						+ "); refusing to dispatch PlayerBlockBreakEvents for it");
				return;
			}

			NativeEventProbe.sourceFired("PlayerBlockBreakEvents.BEFORE");
			NativeEventProbe.reportOnce("PlayerBlockBreakEvents.BEFORE",
					"fires from BreakBlockEvent, posted by CommonHooks.fireBlockBreak in"
							+ " ServerPlayerGameMode.destroyBlock (deployed patched source line 271) and"
							+ " MultiPlayerGameMode.destroyBlock (line 120). Upstream injects PlayerBlockBreakEvents"
							+ " .BEFORE at the Block.playerWillDestroy call (server line 287), which is AFTER"
							+ " NeoForge's post. This event is therefore a SUPERSET: it can fire for a break the"
							+ " host then refuses on GameMasterBlock, blockActionRestricted or"
							+ " playerWillDestroy grounds. The BlockState and BlockEntity handed to a listener are"
							+ " the pre-break ones in both cases");

			BlockState state = event.getState();
			BlockPos pos = event.getPos();
			Player player = event.getPlayer();
			BlockEntity blockEntity = level.getBlockEntity(pos);

			boolean allowed = PlayerBlockBreakEvents.BEFORE.invoker()
					.beforeBlockBreak(level, player, pos, state, blockEntity);
			NativeEventProbe.dispatched("PlayerBlockBreakEvents.BEFORE");

			if (!allowed) {
				// Upstream's mixin fires CANCELED itself at this exact point, with the same five
				// arguments, and only then cancels the break. Reproduced rather than reinterpreted.
				NativeEventProbe.sourceFired("PlayerBlockBreakEvents.CANCELED");
				PlayerBlockBreakEvents.CANCELED.invoker()
						.onBlockBreakCanceled(level, player, pos, state, blockEntity);
				NativeEventProbe.dispatched("PlayerBlockBreakEvents.CANCELED");
				event.setCanceled(true);
			}
		});
	}

	// ------------------------------------------------------------------
	// UseBlockCallback
	// ------------------------------------------------------------------

	private static void bindUseBlock() {
		NeoForge.EVENT_BUS.addListener(PlayerInteractEvent.RightClickBlock.class, event -> {
			NativeEventProbe.sourceFired("UseBlockCallback.EVENT");
			NativeEventProbe.reportOnce("UseBlockCallback.EVENT",
					"fires from ServerPlayerGameMode.useItemOn (deployed patched source line 383) and"
							+ " MultiPlayerGameMode.useItemOn, which is upstream's own injection method. One"
							+ " difference: NeoForge posts it AFTER the state.getBlock().isEnabled("
							+ "level.enabledFeatures()) guard (line 379), which upstream's HEAD precedes, so"
							+ " this callback cannot fire for a feature-disabled block. The BlockHitResult is"
							+ " the host's own, passed through unchanged");

			BlockHitResult hit = event.getHitVec();
			InteractionResult result = UseBlockCallback.EVENT.invoker()
					.interact(event.getEntity(), event.getLevel(), event.getHand(), hit);
			NativeEventProbe.dispatched("UseBlockCallback.EVENT");

			if (result != InteractionResult.PASS) {
				event.setCancellationResult(result);
				event.setCanceled(true);
			}
		});
	}

	// ------------------------------------------------------------------
	// UseEntityCallback
	// ------------------------------------------------------------------

	private static void bindUseEntity() {
		NeoForge.EVENT_BUS.addListener(PlayerInteractEvent.EntityInteract.class, event -> {
			NativeEventProbe.sourceFired("UseEntityCallback.EVENT");
			NativeEventProbe.reportOnce("UseEntityCallback.EVENT",
					"fires from CommonHooks.onInteractEntity at the head of Player.interactOn (deployed"
							+ " patched source line 873), which the server's handleInteract and the client's"
							+ " Minecraft.startUseItem both reach - upstream's two injection sites. The"
							+ " EntityHitResult is rebuilt as target + event.getLocation(), which is upstream's"
							+ " own expression: EntityInteract.getLocation() carries the RELATIVE vector from"
							+ " ServerboundInteractPacket unchanged (the client subtracts the entity position in"
							+ " MultiPlayerGameMode.interact line 482, and CommonHooks.onInteractEntity's"
							+ " bytecode constructs the event straight from that Vec3), so the addition is"
							+ " required, not decorative");

			Entity target = event.getTarget();
			Vec3 location = event.getLocation();
			EntityHitResult hit = new EntityHitResult(target,
					location.add(target.getX(), target.getY(), target.getZ()));

			InteractionResult result = UseEntityCallback.EVENT.invoker()
					.interact(event.getEntity(), event.getEntity().level(), event.getHand(), target, hit);
			NativeEventProbe.dispatched("UseEntityCallback.EVENT");

			if (result != InteractionResult.PASS) {
				event.setCancellationResult(result);
				event.setCanceled(true);
			}
		});
	}

	// ------------------------------------------------------------------
	// UseItemCallback
	// ------------------------------------------------------------------

	private static void bindUseItem() {
		NeoForge.EVENT_BUS.addListener(PlayerInteractEvent.RightClickItem.class, event -> {
			NativeEventProbe.sourceFired("UseItemCallback.EVENT");
			NativeEventProbe.reportOnce("UseItemCallback.EVENT",
					"fires from CommonHooks.onItemRightClick in ServerPlayerGameMode.useItem (deployed"
							+ " patched source line 337) and MultiPlayerGameMode.useItem, which is upstream's"
							+ " own injection method. NeoForge posts it after the spectator and item-cooldown"
							+ " guards, which upstream's HEAD precedes, so a spectator's or a cooled-down"
							+ " item's right-click does not reach this event");

			InteractionResult result = UseItemCallback.EVENT.invoker()
					.interact(event.getEntity(), event.getLevel(), event.getHand());
			NativeEventProbe.dispatched("UseItemCallback.EVENT");

			if (result != InteractionResult.PASS) {
				event.setCancellationResult(result);
				event.setCanceled(true);
			}
		});
	}
}
