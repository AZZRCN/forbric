package net.fabricmc.fabric.api.networking.v1;

import java.util.Collection;
import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;

/**
 * Server-side helpers for finding the players a payload should reach.
 *
 * <h2>Exact, not approximated</h2>
 * Upstream reaches {@code ChunkMap.getPlayers} through an accessor mixin because Fabric cannot
 * assume anything about Minecraft's field visibility. In Minecraft 26.2 that path is <b>public</b>:
 * {@code ServerChunkCache.chunkMap} is a public final field, and {@code ChunkMap.getPlayers(ChunkPos,
 * boolean)} is a public method. So each helper here is the same call upstream makes, in the same
 * order, with the same arguments — including the {@code boundaryOnly=false} flag — and no
 * approximation is involved.
 */
public final class PlayerLookup {

	private PlayerLookup() {
	}

	public static Collection<ServerPlayer> all(MinecraftServer server) {
		return List.copyOf(server.getPlayerList().getPlayers());
	}

	public static Collection<ServerPlayer> level(ServerLevel level) {
		return List.copyOf(level.players());
	}

	public static Collection<ServerPlayer> tracking(ServerLevel level, ChunkPos pos) {
		return List.copyOf(level.getChunkSource().chunkMap.getPlayers(pos, false));
	}

	public static Collection<ServerPlayer> tracking(Entity entity) {
		return tracking((ServerLevel) entity.level(), entity.chunkPosition());
	}

	public static Collection<ServerPlayer> tracking(BlockEntity blockEntity) {
		if (!(blockEntity.getLevel() instanceof ServerLevel level)) {
			throw new IllegalArgumentException("BlockEntity must be on a ServerLevel");
		}

		return tracking(level, new ChunkPos(blockEntity.getBlockPos().getX() >> 4, blockEntity.getBlockPos().getZ() >> 4));
	}

	public static Collection<ServerPlayer> tracking(ServerLevel level, BlockPos pos) {
		return tracking(level, new ChunkPos(pos.getX() >> 4, pos.getZ() >> 4));
	}

	public static Collection<ServerPlayer> around(ServerLevel level, Vec3 pos, double radius) {
		double radiusSquared = radius * radius;
		return level.players().stream()
				.filter(player -> player.position().distanceToSqr(pos) <= radiusSquared)
				.toList();
	}

	public static Collection<ServerPlayer> around(ServerLevel level, Vec3i pos, double radius) {
		return around(level, Vec3.atCenterOf(pos), radius);
	}
}
