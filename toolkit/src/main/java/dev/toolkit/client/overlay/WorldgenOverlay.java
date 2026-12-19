package dev.toolkit.client.overlay;

import dev.toolkit.client.I18n;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.toolkit.ToolkitMod;
import dev.toolkit.client.WorldPredictService;
import dev.toolkit.core.worldgen.ChunkSnapshot;
import dev.toolkit.core.worldpredict.WorldPredict;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.RegisterGuiLayersEvent;
import net.neoforged.neoforge.client.event.SubmitCustomGeometryEvent;
import net.neoforged.neoforge.common.NeoForge;
import org.joml.Matrix4f;
import org.joml.Vector4f;

import java.util.List;
import java.util.Locale;

/**
 * Render-only in-world overlays. Four independent layers, each fed from a named
 * data source:
 *
 * <ul>
 *   <li><b>computed ores</b> - the locally replayed chunk ({@link ReplayService} /
 *       {@code core.worldgen.ScratchGenerator}). This is <b>not</b> the client's
 *       chunk block data, so an anti-xray plugin that fakes received block ids
 *       cannot change what this layer draws;</li>
 *   <li><b>predicted structures</b> - {@link WorldPredictService} (the game's own
 *       placement logic over the seed);</li>
 *   <li><b>slime chunks</b> - the game's own
 *       {@code WorldgenRandom.seedSlimeChunk} predicate in {@link WorldPredict};</li>
 *   <li><b>chunk borders</b> - the client's own chunk positions (no world data).</li>
 * </ul>
 *
 * <p>No packet is sent and no block is changed. The overlays are drawn with the
 * level renderer's custom geometry submission, on the client only.
 */
public final class WorldgenOverlay {

    public static final String DATA_SOURCE_ORES = "LOCAL_REPLAY (scratch ChunkGenerator, no server chunk)";
    public static final String DATA_SOURCE_STRUCTURES = "WorldPredict (game placement logic + seed)";
    public static final String DATA_SOURCE_SLIME = "WorldgenRandom.seedSlimeChunk (game helper + seed)";
    public static final String DATA_SOURCE_BORDERS = "client chunk coordinates (no world read)";

    private static final Identifier LAYER_ID = Identifier.fromNamespaceAndPath(ToolkitMod.MOD_ID, "worldgen_overlay");
    private static final int COLOR_ORES = 0xFFFFC030;
    private static final int COLOR_STRUCTURE = 0xFF40A0FF;
    private static final int COLOR_SLIME = 0xFF40FF80;
    private static final int COLOR_BORDER = 0xFFB0B0B0;

    /** Layer toggles. Default off; the overlay screen flips them. */
    private static volatile boolean ores;
    private static volatile boolean structures;
    private static volatile boolean slime;
    private static volatile boolean borders;

    private static volatile ChunkSnapshot replay;
    private static volatile int replayChunkX = Integer.MIN_VALUE;
    private static volatile int replayChunkZ = Integer.MIN_VALUE;

    private static volatile WorldPredict prediction;
    private static volatile long predictionStartedAt;
    private static volatile boolean predictionInFlight;

    private static int tickCounter;
    private static int logCounter;
    private static int screenshotMode; // 0 = all on, 1 = all off; used by the evidence driver only

    private WorldgenOverlay() {}

    public static void init(IEventBus modBus) {
        modBus.addListener(WorldgenOverlay::onRegisterGuiLayers);
        NeoForge.EVENT_BUS.addListener(WorldgenOverlay::onSubmitCustomGeometry);
        NeoForge.EVENT_BUS.addListener(WorldgenOverlay::onClientTick);
        System.out.println("[ToolkitOverlay] registered render hooks: SubmitCustomGeometryEvent, RegisterGuiLayersEvent");
    }

    // ------------------------------------------------------------- toggles/state

    public static boolean oresEnabled() {
        return ores;
    }

    public static boolean structuresEnabled() {
        return structures;
    }

    public static boolean slimeEnabled() {
        return slime;
    }

    public static boolean bordersEnabled() {
        return borders;
    }

    public static void setOres(boolean value) {
        ores = value;
        logLayerSources("toggle");
    }

    public static void setStructures(boolean value) {
        structures = value;
        logLayerSources("toggle");
    }

    public static void setSlime(boolean value) {
        slime = value;
        logLayerSources("toggle");
    }

    public static void setBorders(boolean value) {
        borders = value;
        logLayerSources("toggle");
    }

    public static boolean anyEnabled() {
        return ores || structures || slime || borders;
    }

    public static boolean allEnabled() {
        return ores && structures && slime && borders;
    }

    public static void setAll(boolean value) {
        ores = value;
        structures = value;
        slime = value;
        borders = value;
        logLayerSources("setAll");
    }

    public static ChunkSnapshot replay() {
        return replay;
    }

    /**
     * "What is at (x, y, z)?" answered from the locally replayed chunk only -
     * never from the client's received chunk, so a faked block id cannot change
     * the answer.
     */
    public static String queryAt(int x, int y, int z) {
        ChunkSnapshot snapshot = replay;
        if (snapshot == null) {
            return I18n.s("toolkit.overlay.ore.noData");
        }
        var state = snapshot.stateAt(x, y, z);
        if (state == null) {
            return I18n.s("toolkit.overlay.query.outside", snapshot.chunkX(), snapshot.chunkZ());
        }
        var id = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(state.getBlock());
        return (id == null ? I18n.s("toolkit.overlay.query.unknown") : id.toString())
                + " [LOCAL_REPLAY]";
    }

    public static WorldPredict prediction() {
        return prediction;
    }

    public static String statusLine() {
        if (replay == null) {
            return ReplayService.busy() ? ReplayService.stage()
                    : I18n.s("toolkit.overlay.ore.noReplay");
        }
        return I18n.s("toolkit.overlay.ore.status", replay.chunkX(), replay.chunkZ(),
                String.format(Locale.ROOT, "%.1f", replay.generateMillis()),
                replay.featureRadius(), replay.scratchChunks(), replay.oreTotal());
    }

    // ------------------------------------------------------------------- tick

    private static void onClientTick(net.neoforged.neoforge.client.event.ClientTickEvent.Post event) {
        tick(Minecraft.getInstance());
    }

    public static void tick(Minecraft mc) {
        if (mc.level == null || mc.player == null) {
            return;
        }
        if (!anyEnabled()) {
            return;
        }
        tickCounter++;
        if (ores) {
            ChunkPos current = mc.player.chunkPosition();
            boolean needReplay = replay == null || current.x() != replayChunkX || current.z() != replayChunkZ;
            if (needReplay && !ReplayService.busy()) {
                IntegratedServer server = mc.getSingleplayerServer();
                if (server != null) {
                    ServerLevel level = server.getLevel(mc.level.dimension());
                    if (level != null) {
                        String requestedKey = ReplayService.key(level, current);
                        replayChunkX = current.x();
                        replayChunkZ = current.z();
                        ReplayService.request(level, current).thenAccept(snapshot -> {
                            String nowKey = ReplayService.key(level, current);
                            if (nowKey.equals(requestedKey)) {
                                replay = snapshot;
                                System.out.println("[ToolkitOverlay] layer=ores source=" + DATA_SOURCE_ORES
                                        + " chunk=(" + snapshot.chunkX() + "," + snapshot.chunkZ() + ")"
                                        + " ores=" + snapshot.oreTotal()
                                        + " ms=" + String.format(Locale.ROOT, "%.1f", snapshot.generateMillis()));
                            }
                        }).exceptionally(throwable -> {
                            System.out.println("[ToolkitOverlay] layer=ores source=LOCAL_REPLAY failed: " + throwable);
                            return null;
                        });
                    }
                } else {
                    // Remote: no seed, no generator, the layer says NO DATA instead of
                    // borrowing the client's (possibly faked) chunk.
                    replay = null;
                }
            }
        }
        if (structures) {
            long now = System.currentTimeMillis();
            if (!predictionInFlight && (prediction == null || now - predictionStartedAt > 20_000L)) {
                IntegratedServer server = mc.getSingleplayerServer();
                if (server != null) {
                    ServerLevel level = server.getLevel(mc.level.dimension());
                    if (level != null) {
                        predictionInFlight = true;
                        predictionStartedAt = now;
                        BlockPos origin = mc.player.blockPosition();
                        server.execute(() -> {
                            try {
                                WorldPredict value = WorldPredictService.predictNow(level, origin, 512);
                                prediction = value;
                                System.out.println("[ToolkitOverlay] layer=structures source="
                                        + DATA_SOURCE_STRUCTURES + " rows=" + value.structures().size()
                                        + " seed=" + (value.seed().present() ? value.seed().value() : "NO DATA")
                                        + " ms=" + value.elapsedMillis());
                            } finally {
                                predictionInFlight = false;
                            }
                        });
                    }
                } else {
                    prediction = WorldPredict.remote(mc.level.dimension().identifier().toString());
                }
            }
        }
        if (++logCounter % 200 == 0) {
            logLayerSources("periodic");
        }
    }

    /** One line per enabled layer naming exactly where its data came from. */
    public static void logLayerSources(String reason) {
        Minecraft mc = Minecraft.getInstance();
        if (ores) {
            ChunkSnapshot snapshot = replay;
            System.out.println("[ToolkitOverlay] layer=ores source=" + DATA_SOURCE_ORES
                    + " state=" + (snapshot == null ? "NO DATA yet" : "chunk=(" + snapshot.chunkX() + ","
                    + snapshot.chunkZ() + ") ores=" + snapshot.oreTotal()) + " reason=" + reason);
        }
        if (structures) {
            WorldPredict value = prediction;
            System.out.println("[ToolkitOverlay] layer=structures source=" + DATA_SOURCE_STRUCTURES
                    + " state=" + (value == null ? "NO DATA yet" : value.structures().size() + " rows"
                    + (value.seed().present() ? " seed=" + value.seed().value() : " NO DATA (remote)"))
                    + " reason=" + reason);
        }
        if (slime) {
            System.out.println("[ToolkitOverlay] layer=slime source=" + DATA_SOURCE_SLIME
                    + " state=" + (slimeSeed() == null ? "NO DATA (no seed)" : "seed=" + slimeSeed())
                    + " reason=" + reason);
        }
        if (borders) {
            System.out.println("[ToolkitOverlay] layer=borders source=" + DATA_SOURCE_BORDERS
                    + " state=client chunk grid reason=" + reason
                    + (mc.level == null ? "" : " dimension=" + mc.level.dimension().identifier()));
        }
    }

    private static Long slimeSeed() {
        WorldPredict value = prediction;
        return value != null && value.seed().present() ? value.seed().value() : null;
    }

    // --------------------------------------------------------------- 3D render

    private static void onSubmitCustomGeometry(SubmitCustomGeometryEvent event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null || !anyEnabled()) {
            return;
        }
        Vec3 camera = event.getLevelRenderState().cameraRenderState.pos;
        PoseStack poseStack = event.getPoseStack();
        SubmitNodeCollector collector = event.getSubmitNodeCollector();

        if (ores && replay != null) {
            for (ChunkSnapshot.OrePos ore : replay.ores()) {
                poseStack.pushPose();
                poseStack.translate(ore.x() - camera.x, ore.y() - camera.y, ore.z() - camera.z);
                collector.submitShapeOutline(poseStack,
                        Shapes.box(0.02, 0.02, 0.02, 0.98, 0.98, 0.98),
                        RenderTypes.lines(), COLOR_ORES, 2.0F, true);
                poseStack.popPose();
            }
        }

        if (structures && prediction != null) {
            BlockPos playerPos = mc.player.blockPosition();
            int drawn = 0;
            for (WorldPredict.StructurePrediction row : prediction.structures()) {
                if (drawn++ >= 12) {
                    break;
                }
                if (row.distance() > 256.0) {
                    continue;
                }
                BlockPos locate = row.locatePos();
                int y = row.generationPos().getY();
                poseStack.pushPose();
                poseStack.translate(locate.getX() - camera.x, y - 8 - camera.y, locate.getZ() - camera.z);
                collector.submitShapeOutline(poseStack, Shapes.box(0.0, 0.0, 0.0, 16.0, 24.0, 16.0),
                        RenderTypes.lines(), COLOR_STRUCTURE, 2.5F, false);
                poseStack.popPose();
            }
        }

        if (slime) {
            Long seed = slimeSeed();
            if (seed != null) {
                int centerX = mc.player.chunkPosition().x();
                int centerZ = mc.player.chunkPosition().z();
                int groundY = mc.level.getHeight(Heightmap.Types.MOTION_BLOCKING,
                        (centerX << 4) + 8, (centerZ << 4) + 8) + 1;
                poseStack.pushPose();
                poseStack.translate(-camera.x, -camera.y, -camera.z);
                collector.submitCustomGeometry(poseStack, RenderTypes.lines(), (pose, buffer) -> {
                    for (int dx = -1; dx <= 1; dx++) {
                        for (int dz = -1; dz <= 1; dz++) {
                            int cx = centerX + dx;
                            int cz = centerZ + dz;
                            if (!WorldPredict.slimeChunk(cx, cz, seed)) {
                                continue;
                            }
                            double x0 = (cx << 4) + 0.05;
                            double z0 = (cz << 4) + 0.05;
                            double x1 = (cx << 4) + 15.95;
                            double z1 = (cz << 4) + 15.95;
                            double y = groundY + 0.05;
                            grid(buffer, pose, x0, y, z0, x1, z1, COLOR_SLIME);
                        }
                    }
                });
                poseStack.popPose();
            }
        }

        if (borders) {
            int centerX = mc.player.chunkPosition().x();
            int centerZ = mc.player.chunkPosition().z();
            int minY = mc.level.getMinY();
            int maxY = mc.level.getMaxY();
            poseStack.pushPose();
            poseStack.translate(-camera.x, -camera.y, -camera.z);
            collector.submitCustomGeometry(poseStack, RenderTypes.lines(), (pose, buffer) -> {
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        int cx = centerX + dx;
                        int cz = centerZ + dz;
                        double x0 = cx << 4;
                        double z0 = cz << 4;
                        double x1 = x0 + 16.0;
                        double z1 = z0 + 16.0;
                        line(buffer, pose, x0, minY, z0, x0, maxY, z0, COLOR_BORDER);
                        line(buffer, pose, x1, minY, z0, x1, maxY, z0, COLOR_BORDER);
                        line(buffer, pose, x0, minY, z1, x0, maxY, z1, COLOR_BORDER);
                        line(buffer, pose, x1, minY, z1, x1, maxY, z1, COLOR_BORDER);
                        line(buffer, pose, x0, maxY, z1, x1, maxY, z1, COLOR_BORDER);
                        line(buffer, pose, x1, maxY, z1, x1, maxY, z0, COLOR_BORDER);
                    }
                }
            });
            poseStack.popPose();
        }
    }

    private static void grid(VertexConsumer buffer, PoseStack.Pose pose, double x0, double y, double z0,
                             double x1, double z1, int color) {
        line(buffer, pose, x0, y, z0, x1, y, z0, color);
        line(buffer, pose, x1, y, z0, x1, y, z1, color);
        line(buffer, pose, x1, y, z1, x0, y, z1, color);
        line(buffer, pose, x0, y, z1, x0, y, z0, color);
        line(buffer, pose, x0, y, z0, x1, y, z1, color);
    }

    private static void line(VertexConsumer buffer, PoseStack.Pose pose,
                             double x1, double y1, double z1, double x2, double y2, double z2, int color) {
        buffer.addVertex(pose, (float) x1, (float) y1, (float) z1)
                .setColor(color).setNormal(0.0F, 1.0F, 0.0F).setLineWidth(2.0F);
        buffer.addVertex(pose, (float) x2, (float) y2, (float) z2)
                .setColor(color).setNormal(0.0F, 1.0F, 0.0F).setLineWidth(2.0F);
    }

    // ---------------------------------------------------------------- 2D legend

    private static void onRegisterGuiLayers(RegisterGuiLayersEvent event) {
        event.registerAboveAll(LAYER_ID, WorldgenOverlay::drawHud);
    }

    private static void drawHud(GuiGraphicsExtractor graphics, DeltaTracker delta) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null || !anyEnabled()) {
            return;
        }
        List<String> lines = hudLines(mc);
        int y = 6;
        for (String line : lines) {
            int color = line.startsWith("LOCAL-ONLY") ? 0xFFFFC030 : 0xFFE8E8E8;
            graphics.text(mc.font, line, 6, y, color);
            y += 10;
        }
        // Labels at the predicted structure positions, projected to the screen.
        if (structures && prediction != null) {
            for (WorldPredict.StructurePrediction row : prediction.structures()) {
                if (row.distance() > 192.0) {
                    continue;
                }
                int[] screen = project(mc, row.locatePos().getX() + 8.0,
                        row.generationPos().getY() + 12.0, row.locatePos().getZ() + 8.0);
                if (screen == null) {
                    continue;
                }
                String label = WorldPredict.direction(row.locatePos().getX() - mc.player.getX(),
                        row.locatePos().getZ() - mc.player.getZ()) + " "
                        + row.structureId().substring(row.structureId().indexOf(':') + 1)
                        + " " + String.format(Locale.ROOT, "%.0fm", row.distance());
                graphics.text(mc.font, label, screen[0], screen[1], COLOR_STRUCTURE);
            }
        }
    }

    private static List<String> hudLines(Minecraft mc) {
        List<String> lines = new java.util.ArrayList<>();
        lines.add(I18n.s("toolkit.overlay.hud.local"));
        if (ores) {
            lines.add(I18n.s("toolkit.overlay.hud.ores", replay == null
                    ? I18n.s("toolkit.overlay.hud.noData")
                    : replay.oreTotal() + " " + ReplayService.stage()));
        }
        if (structures) {
            lines.add(I18n.s("toolkit.overlay.hud.structures", prediction == null
                    ? I18n.s("toolkit.overlay.hud.noData")
                    : prediction.seed().present()
                            ? I18n.s("toolkit.overlay.hud.structureRows",
                                    prediction.structures().size())
                            : I18n.s("toolkit.overlay.hud.noDataSeed")));
        }
        if (slime) {
            Long seed = slimeSeed();
            lines.add(I18n.s("toolkit.overlay.hud.slime", seed == null
                    ? I18n.s("toolkit.overlay.hud.noDataSeed")
                    : WorldPredict.slimeChunk(mc.player.chunkPosition().x(),
                            mc.player.chunkPosition().z(), seed)
                            ? I18n.s("toolkit.overlay.hud.slimeYes")
                            : I18n.s("toolkit.overlay.hud.slimeNo")));
        }
        if (borders) {
            lines.add(I18n.s("toolkit.overlay.hud.borders"));
        }
        return lines;
    }

    private static int[] project(Minecraft mc, double x, double y, double z) {
        net.minecraft.client.renderer.state.level.CameraRenderState camera =
                mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState;
        if (!camera.initialized) {
            return null;
        }
        Vec3 cameraPos = camera.pos;
        Matrix4f matrix = new Matrix4f(camera.projectionMatrix).mul(camera.viewRotationMatrix);
        Vector4f vector = new Vector4f((float) (x - cameraPos.x), (float) (y - cameraPos.y),
                (float) (z - cameraPos.z), 1.0F);
        vector.mul(matrix);
        if (vector.w <= 0.0F) {
            return null;
        }
        float ndcX = vector.x / vector.w;
        float ndcY = vector.y / vector.w;
        if (ndcX < -1.2F || ndcX > 1.2F || ndcY < -1.2F || ndcY > 1.2F) {
            return null;
        }
        int sx = Math.round((ndcX * 0.5F + 0.5F) * mc.getWindow().getGuiScaledWidth());
        int sy = Math.round((1.0F - (ndcY * 0.5F + 0.5F)) * mc.getWindow().getGuiScaledHeight());
        return new int[]{Mth.clamp(sx, 2, mc.getWindow().getGuiScaledWidth() - 80),
                Mth.clamp(sy, 2, mc.getWindow().getGuiScaledHeight() - 10)};
    }

    /** Evidence driver: 1 = every layer on, 0 = every layer off (the control shot). */
    public static void setForEvidence(boolean on) {
        setAll(on);
        screenshotMode = on ? 1 : 0;
    }

    public static int screenshotMode() {
        return screenshotMode;
    }

    /** Only used by the evidence driver to make the overlay visible from a chosen view. */
    public static AABB structureBox(WorldPredict.StructurePrediction row) {
        BlockPos locate = row.locatePos();
        int y = row.generationPos().getY();
        return new AABB(locate.getX(), y - 8, locate.getZ(),
                locate.getX() + 16, y + 16, locate.getZ() + 16);
    }
}
