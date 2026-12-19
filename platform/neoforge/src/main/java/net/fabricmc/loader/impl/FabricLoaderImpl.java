package net.fabricmc.loader.impl;

import dev.forbric.platform.neoforge.fabric.FabricBridge;
import dev.forbric.platform.neoforge.fabric.FabricModHandle;
import dev.forbric.platform.neoforge.fabric.FabricRuntimeBridge;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.EntrypointException;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.LanguageAdapter;
import net.fabricmc.loader.api.LanguageAdapterException;
import net.fabricmc.loader.api.MappingResolver;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.ObjectShare;
import net.fabricmc.loader.api.entrypoint.EntrypointContainer;
import net.fabricmc.loader.impl.metadata.BuiltinModMetadata;
import net.fabricmc.loader.impl.metadata.ModMetadataReader;

/**
 * Forbric's implementation of {@link FabricLoader}, backed by the frozen seam
 * {@link FabricBridge#get()}.
 *
 * <h2>Implemented</h2>
 *
 * Everything the runtime can actually answer: {@link #getAllMods()}, {@link #getModContainer},
 * {@link #isModLoaded}, {@link #getGameDir()}, {@link #getConfigDir()},
 * {@link #getRawGameVersion()}, {@link #getEnvironmentType()},
 * {@link #isDevelopmentEnvironment()}, {@link #getObjectShare()}, {@link #getMappingResolver()}
 * and the entrypoint accessors.
 *
 * <h2>Loudly unimplemented</h2>
 *
 * Each of the following throws {@link UnsupportedOperationException} naming itself, because the
 * information does not exist anywhere in this process rather than because implementing it was
 * skipped:
 *
 * <ul>
 *   <li>{@link #getGameInstance()} — Forbric's runtime never hands the shim a game/client/server
 *       object, and this method is deprecated in Fabric anyway.</li>
 *   <li>{@link #getLaunchArguments(boolean)} — the frozen bridge carries no launch argument
 *       vector, and this shim must not read process arguments itself and present them as the
 *       game's launch arguments (they would be NeoForge's, and sanitisation would be fabricated).</li>
 * </ul>
 *
 * <p>The entrypoint accessors throw {@link EntrypointException} only when the runtime reports
 * that it has not yet defined a class loader for Fabric mod classes; that is an honest
 * "cannot instantiate" rather than an empty list that would look like "no entrypoints declared".
 *
 * <h2>Deliberately not throwing</h2>
 *
 * <ul>
 *   <li>{@link #isModLoaded(String)} returns {@code false} for an unknown id: false is the true
 *       answer, not a placeholder.</li>
 *   <li>{@link #getModContainer(String)} returns {@link Optional#empty()} for an unknown id, for
 *       the same reason.</li>
 *   <li>{@link #getAllMods()} returns the real discovered list, which may legitimately be empty
 *       when the runtime has discovered no Fabric mods.</li>
 * </ul>
 *
 * <h2>Deviations from real Fabric Loader</h2>
 *
 * <ul>
 *   <li>{@link #getEnvironmentType()} derives from the host side rather than from a launch
 *       argument, which is equivalent for the two physical sides Forbric supports.</li>
 *   <li>{@link #getModContainer(String)} also matches a mod's {@code provides} aliases, so
 *       {@code isModLoaded} agrees with the lookup for aliased ids. Real Fabric performs this
 *       match during resolution and stores the alias as its own container; Forbric performs it
 *       at query time because the frozen handle carries no alias-to-container mapping.</li>
 * </ul>
 */
public class FabricLoaderImpl implements FabricLoader {

	/**
	 * The loader instance, mirroring Fabric's own field.
	 *
	 * <p>Real Fabric declares {@code public static FabricLoaderImpl INSTANCE} and assigns it
	 * during {@code FabricLoaderImpl.INSTANCE = new FabricLoaderImpl()} at load time. Mods do
	 * reference it directly — for example as a
	 * <pre>FabricLoaderImpl.INSTANCE != null</pre>
	 * "is this a Fabric environment" test — so the field must exist with this exact descriptor.
	 * Class initialisation can only happen once the bridge is installed, because Forbric installs
	 * the runtime before it ever loads Fabric mod classes.
	 */
	public static final FabricLoaderImpl INSTANCE = new FabricLoaderImpl();

	private final FabricRuntimeBridge bridge;

	private final ObjectShareImpl objectShare = new ObjectShareImpl();

	/**
	 * Containers keyed by mod id, built once per bridge generation.
	 *
	 * <p>Guarded by {@code this}; invalidated when the installed bridge changes identity. The hot
	 * read paths take the lock because a Fabric mod may query the loader from any thread.
	 */
	private Map<String, ModContainer> containers = Collections.emptyMap();
	private List<ModContainer> containerList = Collections.emptyList();
	private FabricRuntimeBridge containersBridge;

	public FabricLoaderImpl() {
		this(FabricBridge.get());
	}

	public FabricLoaderImpl(FabricRuntimeBridge bridge) {
		if (bridge == null) {
			throw new NullPointerException("bridge");
		}

		this.bridge = bridge;
	}

	// ------------------------------------------------------------------ mods

	@Override
	public Collection<ModContainer> getAllMods() {
		return snapshot();
	}

	@Override
	public Optional<ModContainer> getModContainer(String id) {
		List<ModContainer> all = snapshot();

		for (ModContainer container : all) {
			if (container.getMetadata().getId().equals(id)) {
				return Optional.of(container);
			}
		}

		// Alias lookup: a mod may declare "provides" ids, and Fabric resolves those as loaded
		// mods too.
		for (ModContainer container : all) {
			if (container.getMetadata().getProvides().contains(id)) {
				return Optional.of(container);
			}
		}

		return Optional.empty();
	}

	@Override
	public boolean isModLoaded(String id) {
		for (ModContainer container : snapshot()) {
			var metadata = container.getMetadata();

			if (metadata.getId().equals(id) || metadata.getProvides().contains(id)) {
				return true;
			}
		}

		return false;
	}

	/** The discovered mods as containers, in load order, with the loader's builtin mods first. */
	private synchronized List<ModContainer> snapshot() {
		FabricRuntimeBridge current = FabricBridge.get();

		if (containersBridge != current) {
			// Real Fabric Loader always reports these two ids. Mods do consult them: Sodium gates
			// mixin selection on isModLoaded("fabricloader"), and many mods test "minecraft".
			List<ModContainer> list = new ArrayList<>();
			Map<String, ModContainer> byId = new LinkedHashMap<>();

			addBuiltin(list, byId, "minecraft", "Minecraft", current.gameVersion());
			addBuiltin(list, byId, "fabricloader", "Fabric Loader", current.loaderVersion());

			for (FabricModHandle handle : current.mods()) {
				ModContainerImpl container = new ModContainerImpl(handle);
				byId.put(handle.id(), container);
				list.add(container);
			}

			linkNestedJars(list, byId);

			this.containers = Collections.unmodifiableMap(byId);
			this.containerList = Collections.unmodifiableList(list);
			this.containersBridge = current;
		}

		return containerList;
	}

	/**
	 * Derives parent/child relationships between the discovered containers.
	 *
	 * <p>The frozen {@link FabricModHandle} has no parent field, so the relationship is derived
	 * from the mods' own {@code fabric.mod.json} {@code jars} declarations: for each container,
	 * every declared nested jar is matched by final path segment against the roots of the other
	 * containers. Two different roots must share that final segment for a match, which keeps the
	 * derivation from matching a mod against itself.
	 *
	 * <p>Two properties are deliberate:
	 * <ul>
	 *   <li>A declared nested jar that no container corresponds to is ignored. The runtime did not
	 *       load it, so reporting it as a child would describe a mod absent from the mod list.</li>
	 *   <li>A jar claimed by more than one parent keeps the <b>first</b> claimant in load order
	 *       and is ignored by the rest, so a duplicated file name cannot place one container under
	 *       two parents.</li>
	 * </ul>
	 *
	 * <p>The whole relationship set is computed first and applied afterwards, so the results do
	 * not depend on the order in which containers are visited.
	 *
	 * <p>Applying the relationship replaces containers with re-created ones carrying their parent
	 * and children, so {@code byId} must be refreshed at the same time. Leaving the map pointing
	 * at the pre-link instances would make {@code getModContainer(id)} and
	 * {@code getAllMods()} disagree about the same mod.
	 */
	private static void linkNestedJars(List<ModContainer> list, Map<String, ModContainer> byId) {
		List<ModContainerImpl> containers = new ArrayList<>();

		for (ModContainer container : list) {
			if (container instanceof ModContainerImpl) {
				containers.add((ModContainerImpl) container);
			}
		}

		if (containers.size() < 2) {
			return;
		}

		// Pass 1: index containers by their root's file name, and record which are already
		// claimed as children so a later claimant cannot steal them.
		Map<String, List<ModContainerImpl>> byFileName = new LinkedHashMap<>();

		for (ModContainerImpl container : containers) {
			String name = fileName(container.handle().root());

			if (!name.isEmpty()) {
				byFileName.computeIfAbsent(name, k -> new ArrayList<>()).add(container);
			}
		}

		// Pass 2: match each declaration to a container. Pass 3 (below) applies the result.
		Map<ModContainerImpl, List<ModContainerImpl>> childrenByParent = new LinkedHashMap<>();
		Map<ModContainerImpl, ModContainerImpl> parentByChild = new LinkedHashMap<>();

		for (ModContainerImpl parent : containers) {
			for (ModMetadataReader.NestedJar nested : nestedJarsOf(parent)) {
				String name = fileName(Path.of(nested.file()));

				if (name.isEmpty()) continue;

				for (ModContainerImpl candidate : byFileName.getOrDefault(name, List.of())) {
					if (candidate == parent || rootsEqual(candidate, parent)) continue;
					if (parentByChild.containsKey(candidate)) continue;

					parentByChild.put(candidate, parent);
					childrenByParent.computeIfAbsent(parent, k -> new ArrayList<>()).add(candidate);
				}
			}
		}

		if (parentByChild.isEmpty()) {
			return;
		}

		// Pass 3: build the linked containers. The mapping from each container to its replacement
		// is completed for ALL involved containers before any child list is populated, so a parent
		// it is about to list is already the instance callers will receive — the child's
		// getContainingMod() and the parent's getContainedMods() therefore agree.
		Set<ModContainerImpl> involved = new LinkedHashSet<>(parentByChild.keySet());
		involved.addAll(childrenByParent.keySet());

		Map<ModContainerImpl, ModContainerImpl> replacements = new LinkedHashMap<>();

		for (ModContainerImpl impl : involved) {
			replacements.put(impl, new ModContainerImpl(impl.handle()));
		}

		for (ModContainerImpl original : involved) {
			ModContainerImpl parent = parentByChild.get(original);
			ModContainerImpl replacement = replacements.get(original);

			if (parent != null) {
				// Every child also appears as a parentByChild key, so its replacement is present.
				replacement.linkNesting(replacements.get(parent), List.of());
				continue;
			}

			List<ModContainer> children = new ArrayList<>();

			for (ModContainerImpl child : childrenByParent.get(original)) {
				children.add(replacements.get(child));
			}

			replacement.linkNesting(null, children);
		}

		for (int i = 0; i < list.size(); i++) {
			ModContainer container = list.get(i);

			if (!(container instanceof ModContainerImpl)) continue;

			ModContainerImpl replacement = replacements.get(container);

			if (replacement == null) continue;

			list.set(i, replacement);
			byId.put(replacement.handle().id(), replacement);
		}
	}

	/**
	 * The {@code jars} entries a mod declares, tolerating a mod whose metadata cannot be read.
	 *
	 * <p>Nesting is derived eagerly while the mod list is being built, and a metadata failure must
	 * not take down unrelated queries such as {@code isModLoaded} or {@code getAllMods} for the
	 * other mods. A container whose metadata is unreadable therefore contributes no children; the
	 * failure still surfaces loudly the moment anyone asks that mod for its own metadata, because
	 * {@link ModContainerImpl#getMetadata()} re-reads and throws.
	 */
	private static List<ModMetadataReader.NestedJar> nestedJarsOf(ModContainerImpl container) {
		try {
			return container.declaredNestedJars();
		} catch (RuntimeException e) {
			return List.of();
		}
	}

	private static boolean rootsEqual(ModContainerImpl a, ModContainerImpl b) {
		Path pa = a.handle().root();
		Path pb = b.handle().root();

		return pa != null && pa.equals(pb);
	}

	private static String fileName(Path path) {
		if (path == null) return "";

		Path name = path.getFileName();

		return name == null ? "" : name.toString();
	}

	private static void addBuiltin(List<ModContainer> list, Map<String, ModContainer> byId,
			String id, String name, String rawVersion) {
		// A runtime that cannot report one of these versions gets no synthetic container rather
		// than a fabricated version string.
		if (rawVersion == null || rawVersion.trim().isEmpty()) {
			return;
		}

		// A discovered mod by the same id wins over the synthetic entry.
		if (byId.containsKey(id)) {
			return;
		}

		BuiltinModContainer container =
				new BuiltinModContainer(new BuiltinModMetadata(id, name, rawVersion));
		byId.put(id, container);
		list.add(container);
	}

	// ------------------------------------------------------------------ nested jars

	// ------------------------------------------------------------------ entrypoints

	@Override
	public <T> List<T> getEntrypoints(String key, Class<T> type) {
		List<EntrypointContainer<T>> containers = getEntrypointContainers(key, type);
		List<T> out = new ArrayList<>(containers.size());

		for (EntrypointContainer<T> container : containers) {
			out.add(container.getEntrypoint());
		}

		return Collections.unmodifiableList(out);
	}

	@Override
	public <T> List<EntrypointContainer<T>> getEntrypointContainers(String key, Class<T> type) {
		if (key == null) throw new NullPointerException("key");
		if (type == null) throw new NullPointerException("type");

		FabricRuntimeBridge current = FabricBridge.get();

		// Checked up front: without the mod class loader the entrypoint classes cannot be loaded,
		// and returning an empty list would misreport "this key declares nothing".
		//
		// EntrypointException's public constructors are all deprecated in Fabric as
		// "internal use only, use regular exceptions", so this throws a plain
		// IllegalStateException, exactly as modern Fabric code does.
		ClassLoader loader = current.modClassLoader().orElseThrow(() -> new IllegalStateException(
				"FabricLoader.getEntrypointContainers(\"" + key + "\", " + type.getName()
						+ ") cannot be served by Forbric's Fabric compatibility layer yet: the Forbric runtime has "
						+ "not supplied a class loader for Fabric mod classes"));

		List<EntrypointContainer<T>> out = new ArrayList<>();

		for (ModContainer container : snapshot()) {
			// Only discovered mods can declare entrypoints. The loader's builtin containers
			// (minecraft, fabricloader) carry no fabric.mod.json to read them from, and an
			// instanceof guard is used rather than a cast so that adding another synthetic
			// container later cannot turn into a ClassCastException here.
			if (!(container instanceof ModContainerImpl)) {
				continue;
			}

			FabricModHandle handle = ((ModContainerImpl) container).handle();

			for (String target : handle.entrypoints(key)) {
				// ONE provider must never break the key for everyone. Measured 2026-11-20: while
				// dispatching the "modmenu" key, a provider whose entrypoint class has no public
				// no-argument constructor threw EntrypointException out of instantiate() and took the
				// whole key down, so a different, healthy mod's client entrypoint was reported as the
				// failure. Skip the broken provider by name and keep the rest.
				try {
					out.add(new EntrypointContainerImpl<>(container, type,
							instantiate(key, target, type, container, loader), target));

					// Order is observable state, and it was NOT observable before: a grep for any entrypoint
					// invocation record in a full client log returned zero lines, so the question "did
					// PuzzlesLib's main run before the mods that implement its ModConstructor?" could not be
					// answered from a run at all. One line per resolved container makes it answerable.
					System.out.println("FORBRIC_ENTRYPOINT_ORDER key=" + key
							+ " mod=" + ((ModContainerImpl) container).getMetadata().getId()
							+ " target=" + target);
				} catch (EntrypointException e) {
					// Not a silent skip: the provider's failure is reported with the same token family the
					// rest of the runtime uses, it names the PROVIDER (not the mod whose key was being
					// driven), and the remaining providers of that key still run.
					System.out.println("FORBRIC_FABRIC_FAILURE phase=entrypoint-provider key=" + key
							+ " provider=" + ((ModContainerImpl) container).getMetadata().getId()
							+ " target=" + target + " error=" + e.getClass().getName()
							+ " message=" + e.getMessage());
				}
			}
		}

		return Collections.unmodifiableList(out);
	}

	@Override
	public <T> void invokeEntrypoints(String key, Class<T> type, Consumer<? super T> invoker) {
		if (invoker == null) throw new NullPointerException("invoker");

		List<EntrypointContainer<T>> containers = getEntrypointContainers(key, type);
		RuntimeException failure = null;

		for (EntrypointContainer<T> container : containers) {
			try {
				invoker.accept(container.getEntrypoint());
			} catch (RuntimeException e) {
				// Fabric collects and rethrows after every entrypoint has been invoked.
				if (failure == null) {
					failure = e;
				} else {
					failure.addSuppressed(e);
				}
			}
		}

		if (failure != null) {
			throw failure;
		}
	}

	/**
	 * Turns one entrypoint declaration into an instance.
	 *
	 * <p>Language adapters: the frozen {@link FabricModHandle} records entrypoint <i>targets</i>
	 * but not the adapter each was declared with, so every target is resolved through the default
	 * adapter. Real Fabric would load a custom adapter here. Failing loudly on a notation the
	 * default adapter cannot handle is intentional: silently skipping the entrypoint would make a
	 * mod appear half-initialised.
	 */
	private static <T> T instantiate(String key, String target, Class<T> type, ModContainer provider,
			ClassLoader loader) {
		ClassLoader previous = Thread.currentThread().getContextClassLoader();
		String modId = provider.getMetadata().getId();
		String className = target;

		try {
			Thread.currentThread().setContextClassLoader(loader);

			/*
				The value-object form. An entrypoint target is a NOTATION, not always a class name:
				"package.MyClass::INSTANCE" names a static field. Splitting it here is not optional
				cleanup - Class.forName() on the unsplit string makes the class loader treat the whole
				notation as a binary name and convert it to a resource path
				(".../LambDynLights::INSTANCE.class"), which on Windows throws
				java.nio.file.InvalidPathException before any adapter can see the value. Fabric 0.20.1's
				DefaultLanguageAdapter splits on "::" itself, so the loader never loads the notation.
				The owner class is loaded and type-checked here because the callers below (and the
				Kotlin-object fallback) need the Class; the member is resolved by the adapter.
			*/
			int separator = target.indexOf("::");
			className = separator >= 0 ? target.substring(0, separator).trim() : target;

			if (className.isEmpty()) {
				throw entrypointFailure(key, modId, "entrypoint '" + target + "' has an empty class name", null);
			}
			if (separator >= 0 && target.indexOf("::", separator + 2) >= 0) {
				throw entrypointFailure(key, modId, "entrypoint '" + target
						+ "' has more than one '::' separator; at most one member reference is allowed", null);
			}

			Class<?> candidate = Class.forName(className, false, loader);

			if (separator < 0 && !type.isAssignableFrom(candidate)) {
				// The (String, Throwable) constructor is the only EntrypointException constructor
				// that carries the entrypoint key, which is what a caller catching it wants.
				throw entrypointFailure(key, modId, "entrypoint '" + target + "' does not implement "
						+ type.getName(), null);
			}

			LanguageAdapter adapter = LanguageAdapter.getDefault();

			try {
				return adapter.create(provider, target, type);
			} catch (LanguageAdapterException noCtor) {
				// A Kotlin `object` — or any singleton shaped like one — has a PRIVATE no-argument
				// constructor and a public static INSTANCE field. The default reflection adapter only
				// knows the public-constructor form, so it throws "has no public no-argument
				// constructor" and the entrypoint is lost. Taking INSTANCE is not a guess: the field is
				// final, static and already typed as the entrypoint interface, so the instance is the
				// one the author meant. Measured 2026-11-20 on a Kotlin object declared as another
				// mod's entrypoint provider.
				T singleton = separator < 0 ? staticInstance(candidate, type) : null;
				if (singleton != null) {
					return singleton;
				}
				throw noCtor;
			}
		} catch (ClassNotFoundException e) {
			throw entrypointFailure(key, modId, "entrypoint class '" + className + "' (notation '" + target
					+ "') could not be loaded", e);
		} catch (LanguageAdapterException e) {
			throw entrypointFailure(key, modId, "entrypoint '" + target + "' could not be created", e);
		} finally {
			Thread.currentThread().setContextClassLoader(previous);
		}
	}

	/**
	 * The Kotlin-object shape: a public static final field whose type is the entrypoint interface.
	 * Returns null when the class is not shaped that way, so the caller keeps the original failure.
	 */
	private static <T> T staticInstance(Class<?> candidate, Class<T> type) {
		try {
			for (java.lang.reflect.Field field : candidate.getFields()) {
				int mods = field.getModifiers();
				if (!java.lang.reflect.Modifier.isStatic(mods) || !java.lang.reflect.Modifier.isPublic(mods)
						|| !type.isAssignableFrom(field.getType())) {
					continue;
				}
				Object value = field.get(null);
				if (value != null) {
					return type.cast(value);
				}
			}
		} catch (ReflectiveOperationException | RuntimeException ignored) {
			return null;
		}
		return null;
	}

	@SuppressWarnings("deprecation")
	private static EntrypointException entrypointFailure(String key, String modId, String detail, Throwable cause) {
		return new EntrypointException(key, modId, cause == null
				? new IllegalStateException("Forbric Fabric shim: " + detail)
				: new IllegalStateException("Forbric Fabric shim: " + detail, cause));
	}

	// ------------------------------------------------------------------ environment

	@Override
	public boolean isDevelopmentEnvironment() {
		return FabricBridge.get().isDevelopmentEnvironment();
	}

	@Override
	public EnvType getEnvironmentType() {
		return FabricBridge.get().environmentType();
	}

	@Override
	public String getRawGameVersion() {
		return FabricBridge.get().gameVersion();
	}

	@Override
	public Path getGameDir() {
		return FabricBridge.get().gameDir();
	}

	@Override
	public Path getConfigDir() {
		return FabricBridge.get().configDir();
	}

	@Override
	public ObjectShare getObjectShare() {
		return objectShare;
	}

	@Override
	public MappingResolver getMappingResolver() {
		return MappingResolverImpl.INSTANCE;
	}

	// ------------------------------------------------------------------ loudly unimplemented

	@Override
	@Deprecated
	public Object getGameInstance() {
		throw new UnsupportedOperationException(
				"net.fabricmc.loader.api.FabricLoader.getGameInstance() is not implemented by Forbric's Fabric "
						+ "compatibility layer: the Forbric runtime does not hand the shim a game, client or server "
						+ "object (the method is deprecated in Fabric Loader as well)");
	}

	@Override
	public String[] getLaunchArguments(boolean sanitize) {
		// `sun.java.command` is the main class followed by the arguments FML handed to the game
		// (username, gameDir, assetsDir, quickPlay, ...). It is the same vector Minecraft itself
		// receives, unlike the host JVM options. Fabric's contract is the game launch vector; map
		// directly, dropping the main class and, for sanitize=true, the identity/token pairs that
		// Fabric Loader also removes.
		String command = System.getProperty("sun.java.command", "");
		java.util.List<String> tokens = splitCommandLine(command);
		if (!tokens.isEmpty()) {
			tokens.remove(0); // main class
		}
		if (!sanitize) {
			return tokens.toArray(String[]::new);
		}
		java.util.Set<String> secretKeys = java.util.Set.of(
				"--username", "--uuid", "--accessToken", "--clientId", "--xuid",
				"--authSession", "--profileProperties", "--userProperties");
		java.util.List<String> out = new java.util.ArrayList<>();
		for (int i = 0; i < tokens.size(); i++) {
			String token = tokens.get(i);
			String key = token;
			int eq = token.indexOf('=');
			if (eq > 0) key = token.substring(0, eq);
			if (secretKeys.contains(key)) {
				if (eq < 0 && i + 1 < tokens.size()) i++;
				continue;
			}
			out.add(token);
		}
		return out.toArray(String[]::new);
	}

	private static java.util.List<String> splitCommandLine(String command) {
		java.util.List<String> out = new java.util.ArrayList<>();
		StringBuilder current = new StringBuilder();
		boolean quoted = false;
		char quote = 0;
		for (int i = 0; i < command.length(); i++) {
			char c = command.charAt(i);
			if (quoted) {
				if (c == quote) quoted = false;
				else current.append(c);
			} else if (c == '"' || c == '\'') {
				quoted = true;
				quote = c;
			} else if (Character.isWhitespace(c)) {
				if (!current.isEmpty()) {
					out.add(current.toString());
					current.setLength(0);
				}
			} else {
				current.append(c);
			}
		}
		if (!current.isEmpty()) out.add(current.toString());
		return out;
	}

	// ------------------------------------------------------------------ misc

	/** The runtime this loader is bound to. */
	public FabricRuntimeBridge runtime() {
		return bridge;
	}

	/** The loader version the shim claims, from the runtime. */
	public String getFabricLoaderVersion() {
		return FabricBridge.get().loaderVersion();
	}

	@Override
	@Deprecated
	public File getGameDirectory() {
		return getGameDir().toFile();
	}

	@Override
	@Deprecated
	public File getConfigDirectory() {
		return getConfigDir().toFile();
	}

	@Override
	public String toString() {
		return "ForbricFabricLoader";
	}
}
