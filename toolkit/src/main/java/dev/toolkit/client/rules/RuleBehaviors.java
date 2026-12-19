package dev.toolkit.client.rules;

import dev.toolkit.core.rules.RuleBehavior;
import dev.toolkit.core.rules.RuleEnvironment;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * The client-side behaviours the rules need beyond a plain attribute modifier.
 *
 * <p>Every behaviour is written so that {@code activate}/{@code deactivate} can be
 * called repeatedly and restore exactly the state it found: original ability
 * flags and {@code noPhysics} are captured once per player instance, and
 * clearing writes them back. Per-tick work is only "ensure the rule is in
 * effect", never a permanent mutation.
 */
public final class RuleBehaviors {

    private RuleBehaviors() {}

    /** Freecam's camera offset from the body, recomputed each client tick. */
    public static final class FreecamState {
        private static volatile Vec3 offset = Vec3.ZERO;

        private FreecamState() {}

        public static Vec3 offset() {
            return offset;
        }

        static void set(Vec3 value) {
            offset = value == null ? Vec3.ZERO : value;
        }
    }

    // ------------------------------------------------------------------ flight

    public static RuleBehavior flight() {
        return new RuleBehavior() {
            private Player clientPlayer;
            private boolean clientMayFly;
            private boolean clientFlying;
            private ServerPlayer serverPlayer;
            private boolean serverMayFly;
            private boolean serverFlying;

            @Override
            public void activate(RuleEnvironment environment) {
                McRuleEnvironment env = (McRuleEnvironment) environment;
                Minecraft mc = env.minecraft();
                Player player = mc.player;
                if (player != null) {
                    if (player != this.clientPlayer) {
                        this.clientPlayer = player;
                        this.clientMayFly = player.getAbilities().mayfly;
                        this.clientFlying = player.getAbilities().flying;
                    }
                    player.getAbilities().mayfly = true;
                    player.getAbilities().flying = true;
                }
                env.onServer(() -> {
                    ServerPlayer server = env.serverPlayer();
                    if (server == null) {
                        return;
                    }
                    if (server != this.serverPlayer) {
                        this.serverPlayer = server;
                        this.serverMayFly = server.getAbilities().mayfly;
                        this.serverFlying = server.getAbilities().flying;
                    }
                    server.getAbilities().mayfly = true;
                    server.getAbilities().flying = true;
                });
            }

            @Override
            public void deactivate(RuleEnvironment environment) {
                McRuleEnvironment env = (McRuleEnvironment) environment;
                Player client = env.minecraft().player;
                if (client != null && client == this.clientPlayer) {
                    client.getAbilities().mayfly = this.clientMayFly;
                    client.getAbilities().flying = this.clientFlying;
                }
                env.onServer(() -> {
                    ServerPlayer server = env.serverPlayer();
                    if (server != null && server == this.serverPlayer) {
                        server.getAbilities().mayfly = this.serverMayFly;
                        server.getAbilities().flying = this.serverFlying;
                    }
                });
                this.clientPlayer = null;
                this.serverPlayer = null;
            }

            @Override
            public void tick(RuleEnvironment environment) {
                // A respawn or dimension change gives a new player object; activate()
                // recaptures then. This keeps the rule in effect across both sides.
                activate(environment);
            }
        };
    }

    // ------------------------------------------------------------------ noclip

    public static RuleBehavior noclip() {
        return new RuleBehavior() {
            private Player clientPlayer;
            private boolean clientNoPhysics;
            private ServerPlayer serverPlayer;
            private boolean serverNoPhysics;

            @Override
            public void activate(RuleEnvironment environment) {
                McRuleEnvironment env = (McRuleEnvironment) environment;
                Player player = env.minecraft().player;
                if (player != null) {
                    if (player != this.clientPlayer) {
                        this.clientPlayer = player;
                        this.clientNoPhysics = player.noPhysics;
                    }
                    player.noPhysics = true;
                }
                env.onServer(() -> {
                    ServerPlayer server = env.serverPlayer();
                    if (server == null) {
                        return;
                    }
                    if (server != this.serverPlayer) {
                        this.serverPlayer = server;
                        this.serverNoPhysics = server.noPhysics;
                    }
                    server.noPhysics = true;
                });
            }

            @Override
            public void deactivate(RuleEnvironment environment) {
                McRuleEnvironment env = (McRuleEnvironment) environment;
                Player client = env.minecraft().player;
                if (client != null && client == this.clientPlayer) {
                    client.noPhysics = this.clientNoPhysics;
                }
                env.onServer(() -> {
                    ServerPlayer server = env.serverPlayer();
                    if (server != null && server == this.serverPlayer) {
                        server.noPhysics = this.serverNoPhysics;
                    }
                });
                this.clientPlayer = null;
                this.serverPlayer = null;
            }

            @Override
            public void tick(RuleEnvironment environment) {
                Player player = ((McRuleEnvironment) environment).minecraft().player;
                if (player != null && player != this.clientPlayer) {
                    activate(environment);
                }
            }
        };
    }

    // --------------------------------------------------------------- fast place

    public static RuleBehavior fastPlace() {
        return new RuleBehavior() {
            private int cooldown;

            @Override
            public void deactivate(RuleEnvironment environment) {
                this.cooldown = 0;
            }

            @Override
            public void tick(RuleEnvironment environment) {
                Minecraft mc = ((McRuleEnvironment) environment).minecraft();
                if (mc.player == null || mc.gameMode == null || mc.level == null) {
                    return;
                }
                if (!mc.options.keyUse.isDown()) {
                    this.cooldown = 0;
                    return;
                }
                if (this.cooldown > 0) {
                    this.cooldown--;
                    return;
                }
                if (mc.hitResult instanceof BlockHitResult blockHit) {
                    mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND, blockHit);
                    this.cooldown = 2;
                }
            }
        };
    }

    // ---------------------------------------------------------------- auto tool

    public static RuleBehavior autoTool() {
        return new RuleBehavior() {
            @Override
            public void tick(RuleEnvironment environment) {
                Minecraft mc = ((McRuleEnvironment) environment).minecraft();
                if (mc.player == null || mc.gameMode == null || mc.level == null
                        || !(mc.hitResult instanceof BlockHitResult blockHit)) {
                    return;
                }
                if (!mc.gameMode.isDestroying()) {
                    return;
                }
                BlockPos pos = blockHit.getBlockPos();
                BlockState state = mc.level.getBlockState(pos);
                if (state.isAir()) {
                    return;
                }
                LocalPlayer player = mc.player;
                int bestSlot = -1;
                float bestSpeed = -1.0F;
                for (int slot = 0; slot < 9; slot++) {
                    ItemStack stack = player.getInventory().getItem(slot);
                    float speed = stack.getDestroySpeed(state);
                    if (speed > bestSpeed) {
                        bestSpeed = speed;
                        bestSlot = slot;
                    }
                }
                if (bestSlot >= 0 && bestSlot != player.getInventory().getSelectedSlot()) {
                    player.getInventory().setSelectedSlot(bestSlot);
                }
            }
        };
    }

    // ----------------------------------------------------------------- freecam

    public static RuleBehavior freecam() {
        return new RuleBehavior() {
            @Override
            public void activate(RuleEnvironment environment) {
                updateOffset(((McRuleEnvironment) environment).minecraft());
            }

            @Override
            public void deactivate(RuleEnvironment environment) {
                FreecamState.set(Vec3.ZERO);
            }

            @Override
            public void tick(RuleEnvironment environment) {
                updateOffset(((McRuleEnvironment) environment).minecraft());
            }
        };
    }

    private static void updateOffset(Minecraft mc) {
        if (mc.player == null) {
            FreecamState.set(Vec3.ZERO);
            return;
        }
        Vec3 look = mc.player.getViewVector(1.0F);
        Vec3 horizontal = new Vec3(look.x, 0.0, look.z);
        if (horizontal.lengthSqr() < 1.0E-6) {
            horizontal = new Vec3(0.0, 0.0, 1.0);
        }
        horizontal = horizontal.normalize().scale(6.0);
        FreecamState.set(horizontal.add(0.0, 2.0, 0.0));
    }

    // ------------------------------------------------------------------- x-ray

    public static RuleBehavior xray() {
        return new RuleBehavior() {
            @Override
            public void activate(RuleEnvironment environment) {
                ((McRuleEnvironment) environment).markSectionsDirty();
            }

            @Override
            public void deactivate(RuleEnvironment environment) {
                // The engine lowered the flag before calling this, so the rebuild
                // compiles the normal blocks again.
                ((McRuleEnvironment) environment).markSectionsDirty();
            }
        };
    }
}
