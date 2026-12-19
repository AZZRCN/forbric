package net.fabricmc.fabric.impl.registry.sync;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import it.unimi.dsi.fastutil.objects.Object2IntMap;

import net.minecraft.core.IdMap;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import net.fabricmc.api.EnvType;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;

/**
 * Dumps the id tables BOTH ends of a connection use, to one file each, so the two can be diffed.
 *
 * <h2>The question this exists to answer</h2>
 * A Forbric client joining a Forbric dedicated server was kicked on the server's <b>first block
 * update</b> with {@code IdMap.byIdOrThrow(97xxx)} / {@code No value with id ...} out of
 * {@code ByteBufCodecs.idMapper(Block.BLOCK_STATE_REGISTRY)}. Two very different defects produce that
 * symptom and the log alone cannot tell them apart:
 *
 * <ol>
 *   <li>the two sides' <b>block-state id table</b> disagrees - the server writes an id its own table has
 *       and the client's does not, so the number arrives intact and cannot be resolved;</li>
 *   <li>the two sides' <b>packet-type id table</b> disagrees - the client dispatched the bytes to
 *       {@code block_update}'s codec while they belong to a different packet, so the "block state id" is
 *       a VarInt read out of unrelated data.</li>
 * </ol>
 *
 * <p>The numbers separate them without ambiguity: a genuine block-state id can never exceed the size of
 * the table that assigned it, so {@code maxId} on each side is the deciding measurement. It is printed
 * next to {@code size} because this host's table is NeoForge's {@code ClearableObjectIntIdentityMap}
 * ({@code Block.BLOCK_STATE_REGISTRY = GameData.getBlockStateIDMap()}), whose {@code add} appends
 * unconditionally: a second bake of the BLOCK registry re-adds every state and pushes {@code maxId} to
 * roughly twice {@code size} while {@code size} stays the number of distinct states.
 *
 * <h2>How it is switched on, and why it is opt-in</h2>
 * {@code -Dforbric.idCensus=<absolute file path>}. Absent, nothing is registered, nothing is written and
 * no behaviour changes - the same opt-in shape as {@code -Dforbric.injectionLedger=1}. The property is
 * deliberately an absolute path rather than a directory: the two ends are different game directories in
 * different processes, and the harness must be able to say exactly where each file goes.
 *
 * <p>The moment is each side's own {@code ...PlayConnectionEvents.JOIN}: on the server that is the
 * {@code ServerGamePacketListenerImpl} constructor returning (the player exists, the play phase has
 * started), on the client it is {@code ClientPlayConnectionEvents.JOIN} (the play listener exists, so the
 * registry sync has either run or been refused). Those are the tables the first block update is decoded
 * against - dumping at startup would miss anything a connection changes.
 */
public final class IdTableCensus {

	/** The system property. Its value is the file to write; empty or absent disables the census. */
	public static final String PROPERTY = "forbric.idCensus";

	private static final String PATH_TEXT = System.getProperty(PROPERTY, "").trim();
	private static final boolean ENABLED = !PATH_TEXT.isEmpty();
	private static volatile boolean installed;

	private IdTableCensus() {
	}

	/** Registers the two join hooks. Idempotent, and inert without the property. */
	public static void install() {
		if (!ENABLED || installed) {
			return;
		}

		installed = true;
		ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> snapshot("server-play-join"));
		traceBakes();

		if (FabricLoader.getInstance().getEnvironmentType() == EnvType.CLIENT) {
			// Isolated so this class (which loads on both sides) never resolves the client-only
			// listener type on a dedicated server.
			ClientCensus.install();
		}

		System.out.println("[Forbric] id census enabled -> " + PATH_TEXT + " (property " + PROPERTY + ")");
	}

	/** Whether the census is switched on. */
	public static boolean isEnabled() {
		return ENABLED;
	}

	/**
	 * Appends the registry map a server actually sent, <b>before</b> the client applies it.
	 *
	 * <p>This is what makes the crossed pair measurable: the reference lane is a real Fabric server,
	 * which cannot run this platform's census, so the only record of ITS id table is the payload it
	 * put on the wire. Dumping the received map here shows the server's numbers and proves the bytes
	 * arrived as Fabric's {@code fabric:registry/sync} rather than as something this platform invented.
	 *
	 * @param registryMap the decoded payload map, exactly as read from the buffer
	 */
	public static void remotePayload(Map<Identifier, Object2IntMap<Identifier>> registryMap) {
		if (!ENABLED) {
			return;
		}

		try {
			StringBuilder out = new StringBuilder(1 << 14);
			out.append("=== remote registry payload received\n");
			out.append("side=").append(side()).append('\n');
			out.append("at=").append(Instant.now()).append('\n');
			out.append("registries=").append(registryMap.size()).append('\n');

			for (Map.Entry<Identifier, Object2IntMap<Identifier>> entry : registryMap.entrySet()) {
				out.append("remote.registry ").append(entry.getKey()).append(' ')
						.append(entry.getValue().size()).append('\n');

				for (Object2IntMap.Entry<Identifier> id : entry.getValue().object2IntEntrySet()) {
					out.append("remote.entry ").append(entry.getKey()).append(' ')
							.append(id.getIntValue()).append(' ').append(id.getKey()).append('\n');
				}
			}

			append(out.toString());

			System.out.println("[Forbric] ID-CENSUS remote-payload registries=" + registryMap.size()
					+ " side=" + side() + " file=" + PATH_TEXT);
		} catch (Throwable t) {
			System.out.println("[Forbric] ID-CENSUS remote-payload FAILED: "
					+ t.getClass().getName() + ": " + t.getMessage());
		}
	}

	private static void append(String text) throws IOException {
		Path path = Path.of(PATH_TEXT);

		if (path.getParent() != null) {
			Files.createDirectories(path.getParent());
		}

		Files.writeString(path, text, StandardCharsets.UTF_8,
				StandardOpenOption.CREATE, StandardOpenOption.APPEND);
	}

	/**
	 * Records every later freeze of the BLOCK registry, with the caller.
	 *
	 * <p>The census header answers "how many id passes does this side's table have" from
	 * {@code maxId / size}; this answers "who appended them". It matters because the table is
	 * NeoForge's {@code ClearableObjectIntIdentityMap}, whose {@code add} appends unconditionally and
	 * whose {@code onBake} re-adds every state of the BLOCK registry: each freeze of that one registry is
	 * one more full pass over the same 32k states. Registered from the module entrypoint, so it sees the
	 * freezes that happen after mod loading - any earlier ones are already visible in the baseline line
	 * printed here.
	 */
	private static void traceBakes() {
		try {
			System.out.println("[Forbric] ID-CENSUS-BASELINE blockStates=" + Block.BLOCK_STATE_REGISTRY.size()
					+ " maxId=" + blockStateMaxId() + " passes=" + passes());

			((net.neoforged.neoforge.registries.IRegistryExtension<Block>) BuiltInRegistries.BLOCK)
					.addCallback((net.neoforged.neoforge.registries.callback.BakeCallback<Block>) registry -> {
						BAKES.incrementAndGet();
						System.out.println("[Forbric] ID-CENSUS-BAKE n=" + BAKES.get()
								+ " blockStates=" + Block.BLOCK_STATE_REGISTRY.size()
								+ " maxId=" + blockStateMaxId() + " passes=" + passes()
								+ " caller=" + frames());
					});
		} catch (Throwable t) {
			System.out.println("[Forbric] ID-CENSUS-BAKE tracer unavailable: " + t.getClass().getName()
					+ ": " + t.getMessage());
		}
	}

	private static final java.util.concurrent.atomic.AtomicInteger BAKES =
			new java.util.concurrent.atomic.AtomicInteger();

	/** How many full passes over the distinct states this table's ids span. */
	private static String passes() {
		int size = Block.BLOCK_STATE_REGISTRY.size();
		int maxId = blockStateMaxId();

		if (size <= 0) {
			return "?";
		}

		return String.format(java.util.Locale.ROOT, "%.2f", (maxId + 1.0) / size);
	}

	/** The first few frames of whoever caused the bake, most recent first. */
	private static String frames() {
		StackTraceElement[] trace = new Throwable().getStackTrace();
		StringBuilder out = new StringBuilder();

		for (int i = 1; i < trace.length && i <= 7; i++) {
			if (i > 1) {
				out.append(" <- ");
			}

			out.append(trace[i].getClassName()).append('.').append(trace[i].getMethodName());
		}

		return out.toString();
	}

	/** One section per call, appended to the file named by the property. */
	public static void snapshot(String moment) {
		if (!ENABLED) {
			return;
		}

		try {
			StringBuilder out = new StringBuilder(1 << 16);
			appendHeader(out, moment);
			appendBlockStateTable(out);
			appendRegistry(out, "block", BuiltInRegistries.BLOCK);
			appendRegistry(out, "item", BuiltInRegistries.ITEM);
			appendRegistry(out, "entity_type", BuiltInRegistries.ENTITY_TYPE);
			appendRegistry(out, "block_entity_type", BuiltInRegistries.BLOCK_ENTITY_TYPE);
			appendRegistry(out, "menu", BuiltInRegistries.MENU);
			appendRegistry(out, "particle_type", BuiltInRegistries.PARTICLE_TYPE);
			appendRegistry(out, "sound_event", BuiltInRegistries.SOUND_EVENT);
			appendRegistry(out, "fluid", BuiltInRegistries.FLUID);
			appendRegistry(out, "mob_effect", BuiltInRegistries.MOB_EFFECT);
			appendRegistry(out, "attribute", BuiltInRegistries.ATTRIBUTE);
			appendRegistry(out, "data_component_type", BuiltInRegistries.DATA_COMPONENT_TYPE);
			appendRegistry(out, "recipe_type", BuiltInRegistries.RECIPE_TYPE);

			Path path = Path.of(PATH_TEXT);
			if (path.getParent() != null) {
				Files.createDirectories(path.getParent());
			}

			Files.writeString(path, out.toString(), StandardCharsets.UTF_8,
					StandardOpenOption.CREATE, StandardOpenOption.APPEND);

			System.out.println("[Forbric] ID-CENSUS moment=" + moment + " side=" + side()
					+ " blockStates=" + Block.BLOCK_STATE_REGISTRY.size()
					+ " blockStateMaxId=" + blockStateMaxId()
					+ " blocks=" + BuiltInRegistries.BLOCK.size()
					+ " items=" + BuiltInRegistries.ITEM.size()
					+ " file=" + PATH_TEXT);
		} catch (Throwable t) {
			// A diagnostic must never take a session down; say it failed instead.
			System.out.println("[Forbric] ID-CENSUS FAILED moment=" + moment + " side=" + side() + ": "
					+ t.getClass().getName() + ": " + t.getMessage());
		}
	}

	private static void appendHeader(StringBuilder out, String moment) {
		out.append("=== forbric id census\n");
		out.append("moment=").append(moment).append('\n');
		out.append("side=").append(side()).append('\n');
		out.append("at=").append(Instant.now()).append('\n');
	}

	/**
	 * The block-state table, as it actually is: every id the map can answer for, in id order.
	 *
	 * <p>{@code size} is {@link IdMap#size()}, which for this host's map is the number of <b>distinct</b>
	 * states; {@code maxId} is the highest id it will answer {@code byId} for. When a state has been added
	 * more than once those two disagree, and that disagreement is the whole point of printing both.
	 */
	private static void appendBlockStateTable(StringBuilder out) {
		int size = Block.BLOCK_STATE_REGISTRY.size();
		int maxId = blockStateMaxId();

		out.append("block_states.size=").append(size).append('\n');
		out.append("block_states.maxId=").append(maxId).append('\n');
		out.append("block_states.capacity=").append(maxId + 1).append('\n');
		out.append("block_states.sha256=").append(blockStateDigest()).append('\n');

		if (maxId + 1 > 0 && maxId + 1 <= 4_000_000) {
			for (int id = 0; id <= maxId; id++) {
				BlockState state = Block.BLOCK_STATE_REGISTRY.byId(id);

				out.append("state ").append(id).append(' ')
						.append(state == null ? "<null>" : describe(state)).append('\n');
			}
		}
	}

	/** The highest id the block-state map answers for, measured rather than assumed. */
	private static int blockStateMaxId() {
		int max = -1;

		for (Block block : BuiltInRegistries.BLOCK) {
			for (BlockState state : block.getStateDefinition().getPossibleStates()) {
				int id = Block.BLOCK_STATE_REGISTRY.getId(state);

				if (id > max) {
					max = id;
				}
			}
		}

		return max;
	}

	private static String blockStateDigest() {
		MessageDigest digest = sha256();
		int maxId = blockStateMaxId();

		for (int id = 0; id <= maxId; id++) {
			BlockState state = Block.BLOCK_STATE_REGISTRY.byId(id);
			digest.update((id + " " + (state == null ? "<null>" : describe(state)) + "\n")
					.getBytes(StandardCharsets.UTF_8));
		}

		return hex(digest.digest());
	}

	/** One registry's size, digest and ordered id list. The first mismatch names the entry. */
	private static void appendRegistry(StringBuilder out, String name, Registry<?> registry) {
		if (registry == null) {
			out.append("registry.").append(name).append("=<absent>\n");
			return;
		}

		MessageDigest digest = sha256();
		List<String> lines = new ArrayList<>();

		for (int id = 0; id < registry.size(); id++) {
			Identifier key = keyOf(registry, id);
			String line = id + " " + (key == null ? "<null>" : key.toString());
			digest.update((line + "\n").getBytes(StandardCharsets.UTF_8));
			lines.add(line);
		}

		out.append("registry.").append(name).append(".size=").append(registry.size()).append('\n');
		out.append("registry.").append(name).append(".sha256=").append(hex(digest.digest())).append('\n');

		for (String line : lines) {
			out.append("entry ").append(name).append(' ').append(line).append('\n');
		}
	}

	/**
	 * The key at one raw id, in the registry's own numbering. The erase is confined here because
	 * {@code Registry<T>.getKey(T)} cannot be called through a {@code Registry<?>} even though
	 * {@code byId} returned the value that belongs to it.
	 */
	@SuppressWarnings({ "unchecked", "rawtypes" })
	private static Identifier keyOf(Registry<?> registry, int id) {
		return ((Registry) registry).getKey(((Registry) registry).byId(id));
	}

	/** A state as an ordered id-plus-properties string, stable across the two sides. */
	private static String describe(BlockState state) {
		Identifier blockId = BuiltInRegistries.BLOCK.getKey(state.getBlock());
		Map<String, String> properties = new TreeMap<>();

		for (Property<?> property : state.getProperties()) {
			properties.put(property.getName(), propertyValue(state, property));
		}

		return (blockId == null ? "<unregistered>" : blockId.toString()) + properties;
	}

	/**
	 * One property's value. The erase is confined here because {@code getValue} is generic in the property
	 * type while the loop above only knows {@code Property<?>} - the recursive generic
	 * {@code Property<T extends Comparable<T>>} cannot be named from a wildcard.
	 */
	@SuppressWarnings({ "unchecked", "rawtypes" })
	private static String propertyValue(BlockState state, Property<?> property) {
		return String.valueOf(state.getValue((Property) property));
	}

	private static String side() {
		return FabricLoader.getInstance().getEnvironmentType().name();
	}

	private static MessageDigest sha256() {
		try {
			return MessageDigest.getInstance("SHA-256");
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	private static String hex(byte[] bytes) {
		StringBuilder out = new StringBuilder(bytes.length * 2);

		for (byte b : bytes) {
			out.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
		}

		return out.toString();
	}

	/** Split out so the client-only listener type is only resolved on a client. */
	private static final class ClientCensus {
		private ClientCensus() {
		}

		static void install() {
			net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents.JOIN
					.register((handler, sender, client) -> snapshot("client-play-join"));
		}
	}
}
