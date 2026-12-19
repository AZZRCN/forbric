package dev.forbric.platform.neoforge.fabric;

import java.lang.reflect.Method;

/**
 * Opens, for the duration of one Fabric entrypoint drive, the registry window that Fabric hosts leave
 * open permanently.
 *
 * <h2>The defect this exists for</h2>
 *
 * <p>A Fabric mod doing the documented thing in {@code onInitialize} - registering a command argument
 * type - fails on this host:
 *
 * <pre>
 *   java.lang.IllegalStateException: Registry is already frozen
 *     (trying to add key ResourceKey[minecraft:command_argument_type / ...])
 * </pre>
 *
 * <p>It comes from {@code MappedRegistry.validateWrite()}, which throws exactly that string when its
 * {@code frozen} field is set. The freeze is applied by
 * {@code net.neoforged.neoforge.registries.GameData.freezeData()}, which iterates
 * {@code BuiltInRegistries.REGISTRY} and freezes every registry in it.
 *
 * <h2>The ordering, measured on the deployed host, not read from a source file</h2>
 *
 * <p>{@code CommonModLoader} has exactly two phases and they are the whole story:
 *
 * <pre>
 *   begin(Runnable, boolean):
 *      0- 9  ModLoader.gatherAndInitializeMods
 *     12-21  "Registry initialization" -&gt; runInitTask(..., lambda$begin$0)
 *              lambda$begin$0:
 *                 0: RegistryManager.postNewRegistryEvent()
 *                 3: GameData.unfreezeData()            &lt;- window OPENS
 *                 6: GameData.postRegisterEvents()      &lt;- NeoForge mods register here
 *                 9: GameData.freezeData()              &lt;- window CLOSES
 *                13: registriesLoaded = true
 *     40-43  NeoForge.EVENT_BUS.start()
 *
 *   load(Runnable):
 *      8-18  "Common setup"  -&gt; FMLCommonSetupEvent   &lt;- Fabric main entrypoints (node P09)
 *     21-48  "Sided setup"   -&gt; FMLClientSetupEvent / FMLDedicatedServerSetupEvent  (node P10)
 * </pre>
 *
 * <p>and the client's call sites, from {@code net.minecraft.client.main.Main.main}:
 *
 * <pre>
 *   791: BackgroundWaiter.runAndTick(...)
 *   806: Bootstrap.validate()
 *   809: ClientModLoader.begin()          &lt;- runs begin(), which freezes
 *  1607: new Minecraft(...)
 *  1613: Minecraft.&lt;init&gt;               &lt;- Forbric's Fabric client anchor, offset 541 inside
 * </pre>
 *
 * <p>So on this host <b>every Fabric entrypoint that can register runs after the freeze</b>: P09 in
 * {@code load}, and P10 on the client from inside {@code Minecraft.&lt;init&gt;}. {@code P06}
 * (preLaunch) is the one exception - it is driven from {@code FMLConstructModEvent}, which fires
 * inside {@code gatherAndInitializeMods}, before "Registry initialization" runs at all.
 *
 * <h2>Why reopening the window is faithful rather than a workaround</h2>
 *
 * <p>Vanilla's {@code Bootstrap.bootStrap()} contains <b>no</b> freeze call - measured with
 * {@code javap -p -c} - and {@code GameData} is a NeoForge class with no counterpart in Fabric Loader.
 * So the frozen state at this moment is something <b>this host added</b>; Fabric's entrypoint moment
 * has no such state. Reopening the window for exactly the drive restores the condition the mod is
 * written against, and re-closing it preserves everything NeoForge built on top.
 *
 * <p>Re-closing is not merely safe, it is <b>required for correctness</b>: {@code freezeData()}
 * finishes with {@code RegistryManager.takeFrozenSnapshot()}, which takes a fresh snapshot of the
 * now-final registries. A Fabric-registered entry that was not in the re-taken snapshot would be
 * absent from server-to-client registry sync. Verified by reading {@code takeFrozenSnapshot}: it is
 * {@code frozenSnapshot = takeSnapshot(SYNC_TO_CLIENT)} and nothing else - a rebuild, not an
 * accumulation.
 *
 * <h2>What could become visible that should not</h2>
 *
 * <p>During the window a Fabric mod can write any built-in registry, which is exactly what it can do
 * on Fabric - and NeoForge's own {@code RegisterEvent} consumers have already finished by then, so
 * nothing Forbric does <i>later</i> re-reads those registries while the window is open. The real
 * exposure is the reverse: a mod registering something NeoForge later assumes is final. That is
 * inherent to being faithful to Fabric here, it is reported per drive, and it is bounded by the
 * window being closed again in a {@code finally}.
 *
 * <h2>Failure is named, never silent</h2>
 *
 * <p>If the reflective handle to {@code GameData} cannot be obtained, this reports
 * {@link #NOT_ARMED} <b>and still runs the entrypoints</b> - the previous behaviour - rather than
 * skipping them, because a compatibility layer that silently stops calling mods is worse than one
 * whose registration throws.
 */
public final class BuiltInRegistryWindow {

    /** Proof of life, printed once per open/close so "ran" is distinguishable from "never ran". */
    static final String STATE = "FORBRIC-REGISTRY-WINDOW";

    /** The loud line when the window could not be opened. */
    static final String NOT_ARMED = "FORBRIC-REGISTRY-WINDOW-NOT-ARMED";

    /** {@code -Dforbric.bootstrap.registryWindow=false} disables it, for the control run. */
    static final String PROP = "forbric.bootstrap.registryWindow";

    private BuiltInRegistryWindow() {}

    /** Per-method availability, so one failing call (freeze) does not disable an unrelated one. */
    private static final java.util.Map<String, Boolean> METHOD_OK = new java.util.concurrent.ConcurrentHashMap<>();
    private static boolean reportedFailure;

    private static boolean enabled() {
        return !"false".equalsIgnoreCase(System.getProperty(PROP, "true"));
    }

    /**
     * Runs {@code body} with the host's own registry window reopened, then closes it again.
     *
     * <p>Deliberately not reentrant-safe by construction: it is called once per entrypoint drive, and
     * a nested drive (a mod that drives another entrypoint) would unfreeze an already-unfrozen
     * registry. {@code unfreezeData} on an unfrozen registry is a no-op walk, so the sequence
     * degrades to "closed once at the outer level" rather than to a leak.
     */
    static void runUnfrozen(Runnable body) {
        if (!enabled()) {
            body.run();
            return;
        }
        if (!hostWindowIsClosed()) {
            // The host has not finished its own registry phase yet; its window is already open and
            // opening a second one would close it early.
            body.run();
            return;
        }
        boolean opened = call("unfreezeData");
        opened |= unfreezeRootRegistry();
        System.out.println("[Forbric] " + STATE + " open action=unfreezeData+root armed=" + opened);
        try {
            body.run();
        } finally {
            // An entrypoint that threw after constructing objects leaves their intrusive holders
            // unbound; the close can then not re-freeze the registries. Forbric continues after
            // entrypoint failures by design, so the registry side has to be completed too.
            sweepUnregisteredHolders("entrypoint-window-close");
            boolean closed = closeWindow();
            System.out.println("[Forbric] " + STATE + " close action=" + closeAction + " armed=" + closed);
        }
    }

    private static boolean bootstrapWindowOpened;

    /** Called from the {@code BuiltInRegistries.bootStrap} mixin at HEAD. */
    public static void openForBootstrap() {
        if (!enabled() || bootstrapWindowOpened || !hostWindowIsClosed()) {
            return;
        }
        bootstrapWindowOpened = call("unfreezeData");
        System.out.println("[Forbric] " + STATE + " open action=unfreezeData bootstrap=true armed="
                + bootstrapWindowOpened);
        sweepUnregisteredHolders("bootstrap-window-open");
    }

    /** Called from the same mixin at RETURN. */
    public static void closeAfterBootstrap() {
        if (!bootstrapWindowOpened) {
            return;
        }
        sweepUnregisteredHolders("bootstrap-window-close");
        boolean closed = closeWindow();
        bootstrapWindowOpened = false;
        System.out.println("[Forbric] " + STATE + " close action=" + closeAction
                + " bootstrap=true armed=" + closed);
    }

    /**
     * Called from the HEAD of {@code BuiltInRegistries.freeze()}, i.e. from inside the bootstrap
     * body and immediately before the host's unregistered-holder check.
     *
     * <p>This is the one place a leak created <b>inside</b> the bootstrap body (by a mod hook that
     * builds objects before the freeze) can still be removed; the body's own {@code freeze()} is
     * the throw site, so a cleanup at RETURN would be too late.
     */
    public static void sweepBeforeBootstrapFreeze() {
        if (bootstrapWindowOpened) {
            sweepUnregisteredHolders("bootstrap-freeze");
        }
    }

    /**
     * Removes intrusive holders that were created but never registered, when a Fabric entrypoint
     * has failed in this process.
     *
     * <h2>Why this is the registry side of an existing Forbric contract</h2>
     *
     * <p>Forbric isolates a throwing Fabric entrypoint
     * ({@code FORBRIC_FABRIC_FAILURE ... failed=}) and keeps launching. A mod that throws
     * <b>after</b> {@code new Item}/{@code new Block}/{@code new Fluid} and <b>before</b>
     * {@code Registry.register} leaves those values in {@code MappedRegistry}'s
     * {@code unregisteredIntrusiveHolders}; {@code freeze()} then throws
     * {@code Some intrusive holders were not registered}. Nothing references those values from any
     * registry, and Fabric would have aborted at the mod's original exception instead, so dropping
     * the unbound holders is what makes "continue after a failed entrypoint" also true of the
     * registries.
     *
     * <p>It runs only when {@code FabricBridge.failureCount() > 0}, so a healthy process keeps the
     * host's check as a real invariant. Every dropped holder is logged
     * ({@code FORBRIC-INTRUSIVE-HOLDER}, with the construction stack when
     * {@code -Dforbric.registryCensus=true}).
     */
    static int sweepUnregisteredHolders(String reason) {
        if (!entrypointFailuresIsolated()) {
            return 0;
        }

        Iterable<?> registries = builtInRegistries();

        if (registries == null) {
            return 0;
        }

        int dropped = 0;
        int affected = 0;

        for (Object registry : registries) {
            if (!(registry instanceof dev.forbric.platform.neoforge.mixin.MappedRegistryIntrusiveHoldersAccessor accessor)) {
                continue;
            }
            int n = RegistryHolderCensus.reportAndDrop(registry,
                    accessor.forbric$unregisteredIntrusiveHolders(), reason);
            if (n > 0) {
                dropped += n;
                affected++;
            }
        }

        if (dropped > 0) {
            System.out.println("[Forbric] FORBRIC-REGISTRY-LEAK dropped=" + dropped
                    + " registries=" + affected + " reason=" + reason
                    + " -- a Fabric entrypoint failed after constructing these objects and before"
                    + " registering them; Forbric continues after entrypoint failures, so the"
                    + " unbound holders are removed before the freeze");
        }

        return dropped;
    }

    /** Whether any Fabric entrypoint/bootstrap failure has been isolated so far. */
    private static boolean entrypointFailuresIsolated() {
        try {
            return FabricBridge.get().failureCount() > 0;
        } catch (Throwable t) {
            // No runtime installed (very early launch) - nothing was driven, nothing can have leaked.
            return false;
        }
    }

    private static Iterable<?> builtInRegistries() {
        try {
            Class<?> builtIn = Class.forName("net.minecraft.core.registries.BuiltInRegistries", false,
                    BuiltInRegistryWindow.class.getClassLoader());
            Object registryOfRegistries = builtIn.getField("REGISTRY").get(null);
            return registryOfRegistries instanceof Iterable<?> iterable ? iterable : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * The action name the last {@link #closeWindow()} used, so the log says which path ran.
     */
    private static String closeAction = "freezeData";

    /**
     * Re-freezes what the window opened, <b>idempotently</b>.
     *
     * <h2>Why not just {@code GameData.freezeData()}</h2>
     *
     * <p>Measured 2026-11-07 with the real client: calling {@code GameData.freezeData()} a second
     * time throws
     *
     * <pre>
     *   java.lang.IllegalStateException: Registry is already frozen
     *     at net.minecraft.core.MappedRegistry.validateWrite(MappedRegistry.java:77)
     *     at net.minecraft.core.MappedRegistry.bindAllTagsToEmpty(MappedRegistry.java:389)
     *     at net.neoforged.neoforge.registries.GameData.lambda$freezeData$1(GameData.java:81)
     * </pre>
     *
     * <p>{@code freezeData()} calls {@code bindAllTagsToEmpty()} on <b>every</b> {@code MappedRegistry}
     * before {@code freeze()}. {@code freeze()} is idempotent (it returns early when already frozen),
     * but {@code bindAllTagsToEmpty()} starts with {@code validateWrite()}, which throws on a frozen
     * registry. Any registry that some other mixin (Fabric registry sync, a mod) re-froze during the
     * window therefore turns the close into an exception, and the frozen snapshot is never rebuilt.
     *
     * <p>So: freeze each registry that is still writable, leave already-frozen ones alone, and rebuild
     * the {@code RegistryManager} frozen snapshot. The snapshot rebuild is what keeps server-to-client
     * registry sync correct for entries registered inside the window; if it cannot be reached the
     * close still succeeds and says {@code snapshot=unavailable}.
     */
    private static boolean closeWindow() {
        // The root registry was unfrozen by unfreezeRootRegistry(); freeze it again first so the host's own
        // close path cannot trip over a writable container.
        refreezeRootRegistry();
        boolean frozenEach = freezeEachRegistry();
        if (frozenEach) {
            closeAction = "freezeEachRegistry";
            return true;
        }
        // Do NOT fall back to a bare freezeData(): when the body already re-froze the registries it
        // throws the same "already frozen" from bindAllTagsToEmpty and the snapshot is never rebuilt.
        // Unfreezing first makes the second call legal from any state (cost: one extra blockstate
        // bake), and it is the only fallback that always leaves a fresh snapshot.
        closeAction = "unfreezeThenFreezeData";
        boolean reopened = call("unfreezeData");
        boolean closed = reopened && call("freezeData");
        return closed;
    }

    /**
     * Unfreezes the ROOT registry ({@code minecraft:root}) itself.
     *
     * <p>{@code GameData.unfreezeData()} walks the MEMBERS of the root registry, so a mod that creates a NEW dynamic
     * registry during the window still gets
     *
     * <pre>
     *   IllegalStateException: Registry is already frozen
     *     (trying to add key ResourceKey[minecraft:root / iteminteractions:item_storage])
     * </pre>
     *
     * <p>which is exactly what iteminteractions does from {@code onInitialize} - measured 2026-11-21. The root is the
     * container of all registries, Fabric never freezes anything, so the reopened window has to include it.
     */
    private static boolean unfreezeRootRegistry() {
        return setRootFrozen(false);
    }

    private static boolean refreezeRootRegistry() {
        return setRootFrozen(true);
    }

    private static boolean setRootFrozen(boolean frozen) {
        try {
            Class<?> builtIn = Class.forName("net.minecraft.core.registries.BuiltInRegistries", false,
                    BuiltInRegistryWindow.class.getClassLoader());
            Object root = builtIn.getField("REGISTRY").get(null);

            if (root == null) {
                return false;
            }

            for (Class<?> type = root.getClass(); type != null; type = type.getSuperclass()) {
                for (java.lang.reflect.Field field : type.getDeclaredFields()) {
                    if (field.getType() == boolean.class && field.getName().equals("frozen")) {
                        field.setAccessible(true);
                        field.setBoolean(root, frozen);
                        return true;
                    }
                }
            }

            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean freezeEachRegistry() {        try {
            Class<?> builtIn = Class.forName("net.minecraft.core.registries.BuiltInRegistries", false,
                    BuiltInRegistryWindow.class.getClassLoader());
            Object registryOfRegistries = builtIn.getField("REGISTRY").get(null);
            if (!(registryOfRegistries instanceof Iterable<?> registries)) {
                return false;
            }
            Class<?> mappedType = Class.forName("net.minecraft.core.MappedRegistry", false,
                    BuiltInRegistryWindow.class.getClassLoader());
            java.lang.reflect.Method bindAllTagsToEmpty = mappedType.getMethod("bindAllTagsToEmpty");
            java.lang.reflect.Method freeze = mappedType.getMethod("freeze");
            java.lang.reflect.Field frozen = mappedType.getDeclaredField("frozen");
            frozen.setAccessible(true);

            int frozenNow = 0;
            int alreadyFrozen = 0;
            for (Object registry : registries) {
                if (!mappedType.isInstance(registry)) {
                    continue;
                }
                if (Boolean.TRUE.equals(frozen.get(registry))) {
                    alreadyFrozen++;
                    continue;
                }
                bindAllTagsToEmpty.invoke(registry);
                freeze.invoke(registry);
                frozenNow++;
            }
            String snapshot = rebuildSnapshot();
            System.out.println("[Forbric] " + STATE + " close-detail frozen=" + frozenNow
                    + " already=" + alreadyFrozen + " snapshot=" + snapshot);
            return true;
        } catch (Throwable t) {
            Throwable cause = t;
            if (t instanceof java.lang.reflect.InvocationTargetException ite && ite.getCause() != null) {
                cause = ite.getCause();
            }
            System.out.println("[Forbric] " + NOT_ARMED + " close-by-registry error="
                    + cause.getClass().getName() + ": " + cause.getMessage());
            return false;
        }
    }

    /** {@code RegistryManager.takeFrozenSnapshot()} is package-private; reflect it. */
    private static String rebuildSnapshot() {
        try {
            Class<?> manager = Class.forName("net.neoforged.neoforge.registries.RegistryManager", false,
                    BuiltInRegistryWindow.class.getClassLoader());
            java.lang.reflect.Method take = manager.getDeclaredMethod("takeFrozenSnapshot");
            take.setAccessible(true);
            take.invoke(null);
            return "rebuilt";
        } catch (Throwable t) {
            return "unavailable(" + t.getClass().getSimpleName() + ")";
        }
    }

    /**
     * Whether the host's own window has already closed, i.e. whether {@code freezeData()} has run.
     *
     * <p>Read from {@code CommonModLoader.areRegistriesLoaded()}, which is set to {@code true}
     * immediately after {@code freezeData()} in the same method. If the class cannot be reached this
     * answers {@code false}, which means "do not open a window" - the conservative direction.
     */
    private static boolean hostWindowIsClosed() {
        try {
            Class<?> loader = Class.forName(
                    "net.neoforged.neoforge.internal.CommonModLoader", false,
                    BuiltInRegistryWindow.class.getClassLoader());
            Method m = loader.getMethod("areRegistriesLoaded");
            return Boolean.TRUE.equals(m.invoke(null));
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean call(String name) {
        Boolean known = METHOD_OK.get(name);
        if (Boolean.FALSE.equals(known)) {
            return false;
        }
        try {
            Class<?> gameData = Class.forName("net.neoforged.neoforge.registries.GameData", false,
                    BuiltInRegistryWindow.class.getClassLoader());
            Method m = gameData.getMethod(name);
            m.invoke(null);
            METHOD_OK.put(name, Boolean.TRUE);
            return true;
        } catch (Throwable t) {
            // Deliberately NOT cached: a transient failure must not disable the action for the
            // rest of the process. Only a success is remembered.
            Throwable cause = t;
            if (t instanceof java.lang.reflect.InvocationTargetException ite && ite.getCause() != null) {
                cause = ite.getCause();
            }
            if (!reportedFailure) {
                reportedFailure = true;
                System.out.println("[Forbric] " + NOT_ARMED + " method=GameData." + name
                        + " error=" + t.getClass().getName() + ": " + t.getMessage()
                        + " cause=" + cause.getClass().getName() + ": " + cause.getMessage()
                        + " -- Fabric entrypoints are still driven, at the host's frozen moment, so a"
                        + " mod that registers a built-in entry will fail rather than be skipped");
                StackTraceElement[] stack = cause.getStackTrace();
                for (int i = 0; i < Math.min(stack.length, 12); i++) {
                    System.out.println("    at " + stack[i]);
                }
            }
            return false;
        }
    }
}
