package dev.forbric.bootstrap;

import java.lang.module.ModuleDescriptor;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import net.neoforged.fml.loading.moddiscovery.ModFile;
import net.neoforged.neoforgespi.locating.IModFile;

/**
 * The whole-module-layer contract check for split packages, run from
 * {@link FabricNestedJarLocator#scanMods} once every nested mod file has been added and before FML
 * builds the layer.
 *
 * <h2>Why a second, independent check is needed on top of {@link SplitPackagePlan}</h2>
 * {@code SplitPackagePlan} repairs overlaps inside <em>one top-level Fabric mod</em>, because that is
 * the scope one {@code IModFileReader} invocation can see. Two <em>different</em> top-level mods that
 * ship the same package are outside that scope, and no promotion mechanism can fix them quietly: each
 * top-level mod is its own module and its own mod-id, so there is no honest owner to pick. This check
 * therefore measures the layer that is actually about to be built - it reads each
 * {@code ModFile.getModuleDescriptor()}, the exact object {@code FMLLoader} will hand to
 * {@code Configuration.resolveAndBind} - and reports every package more than one module exports.
 *
 * <p>It is deliberately the authority rather than a courtesy. {@code SplitPackagePlan} can only mask
 * what it can prove is safe, and it refuses rather than guesses; if the repair is switched off, or if
 * a collision it could not reach exists, this check names the package, the modules and the classes
 * <em>before</em> FML fails with a message that names only the package and two modules.
 *
 * <h2>What it cannot do</h2>
 * It cannot repair anything. A cross-module collision has no honest owner, so Forbric names it and
 * lets the launch fail at the JPMS layer with the cause already on the log. Reporting it as resolved
 * would be the lie this project exists to remove.
 */
final class SplitPackageCheck {

    /** Greppable label; the e2e harness asserts on {@code SPLIT-PACKAGE CHECK: PASS}. */
    static final String LABEL = "SPLIT-PACKAGE CHECK";

    private SplitPackageCheck() {}

    /**
     * Inspects every module that is about to enter the game layer, and re-verifies every package
     * ownership repair that was applied.
     *
     * @param repairs the repairs registered by {@link SplitPackagePlan}; each one asserts that the
     *                listed class paths are served by exactly one module of the layer
     * @return the number of packages exported by more than one module
     */
    static int check(List<IModFile> modFiles, List<SplitPackagePlan.Repair> repairs) {
        Map<String, Set<String>> packagesToModules = new TreeMap<>();
        Map<String, List<IModFile>> modulesToFiles = new TreeMap<>();
        Map<IModFile, String> names = new IdentityHashMap<>();
        List<String> skippedNames = new ArrayList<>();

        for (IModFile modFile : modFiles) {
            if (!(modFile instanceof ModFile impl)) {
                continue;
            }
            // Only mod files that actually carry mods reach the layer. A plain jar in mods/ (the
            // bootstrap's own jar is one: it is a service provider, not a mod) is a discovery-time
            // candidate that UniqueModListBuilder drops, and measuring it would report a collision
            // between a module and something that is not a module at all - MEASURED, and the reason
            // this filter exists: without it the first run reported
            //   package=dev.forbric.platform.neoforge.fabric.transform
            //   modules=[dev.forbric.bootstrap, forbric]
            // while the layer that FML then built had 50 modules and no such collision, because
            // forbric-bootstrap.jar is not one of them.
            if (impl.getModFileInfo() == null || impl.getModInfos() == null
                    || impl.getModInfos().isEmpty()) {
                skippedNames.add(describe(modFile));
                continue;
            }
            ModuleDescriptor descriptor;
            try {
                descriptor = impl.getModuleDescriptor();
            } catch (Throwable t) {
                // FMLLoader computes this too and will attribute the failure to this file; a check
                // must never be the thing that breaks discovery.
                Trace.warn(LABEL + ": could not read the module descriptor of " + describe(modFile)
                        + ": " + t);
                continue;
            }
            String moduleName = descriptor.name();
            names.put(modFile, moduleName);
            modulesToFiles.computeIfAbsent(moduleName, k -> new ArrayList<>()).add(modFile);
            for (String packageName : descriptor.packages()) {
                packagesToModules.computeIfAbsent(packageName, k -> new TreeSet<>()).add(moduleName);
            }
        }

        Map<String, Set<String>> collisions = new TreeMap<>();
        for (Map.Entry<String, Set<String>> entry : packagesToModules.entrySet()) {
            if (entry.getValue().size() > 1) {
                collisions.put(entry.getKey(), entry.getValue());
            }
        }

        if (collisions.isEmpty()) {
            int unverified = verifyRepairs(repairs, packagesToModules, modulesToFiles);
            if (unverified == 0) {
                Trace.info(LABEL + ": PASS modules=" + names.size() + " packages="
                        + packagesToModules.size() + " collisions=0 repairs=" + repairs.size()
                        + " repairsVerified=" + repairs.size() + skippedNote(skippedNames));
                return 0;
            }
            // A repair that did not survive into the layer means a class that used to be served by a
            // module is served by none. That is the silent-death case, so it is a FAIL even though no
            // two modules overlap.
            Trace.error(LABEL + ": FAIL modules=" + names.size() + " packages="
                    + packagesToModules.size() + " collisions=0 repairs=" + repairs.size()
                    + " repairsVerified=" + (repairs.size() - unverified)
                    + " -- " + unverified + " package ownership repair(s) did NOT survive into the"
                    + " layer, so the classes listed above are in the layer's package set nowhere and"
                    + " would be silently missing" + skippedNote(skippedNames));
            return unverified;
        }

        Trace.error(LABEL + ": FAIL modules=" + names.size() + " packages=" + packagesToModules.size()
                + " collisions=" + collisions.size()
                + " -- " + collisions.size() + " package(s) are exported by more than one module of the"
                + " game layer. FML makes every mod jar one automatic module, and its class loader"
                + " resolves a package to exactly one module, so this cannot be loaded and cannot be"
                + " repaired by choosing an owner without being told which one is correct.");
        for (Map.Entry<String, Set<String>> entry : collisions.entrySet()) {
            Trace.error("split-package-collision package=" + entry.getKey()
                    + " modules=" + entry.getValue()
                    + " classes=" + SplitPackagePlan.elide(classNames(entry.getKey(), entry.getValue(),
                            modulesToFiles, names))
                    + duplicateIdNote(entry.getValue(), modulesToFiles, names));
        }
        return collisions.size();
    }

    /**
     * Re-derives, from the descriptors FML is about to resolve, that every class a repair moved is
     * served by exactly one module - and that the module is the one that claims the package.
     *
     * @return the number of repairs that did NOT hold
     */
    private static int verifyRepairs(List<SplitPackagePlan.Repair> repairs,
            Map<String, Set<String>> packagesToModules, Map<String, List<IModFile>> modulesToFiles) {
        int failed = 0;
        for (SplitPackagePlan.Repair repair : repairs) {
            Set<String> owners = packagesToModules.getOrDefault(repair.packageName(), Set.of());
            if (owners.size() != 1) {
                failed++;
                Trace.error("split-package-repair FAIL package=" + repair.packageName()
                        + " expected exactly one owning module in the layer, found " + owners.size()
                        + " " + owners + "; the " + repair.paths().size() + " class(es) it unified are"
                        + " served by no module: " + SplitPackagePlan.elide(repair.paths()));
                continue;
            }
            String owner = owners.iterator().next();
            List<String> missing = new ArrayList<>();
            for (String path : repair.paths()) {
                boolean served = false;
                for (IModFile modFile : modulesToFiles.getOrDefault(owner, List.of())) {
                    try {
                        if (modFile.getContents().containsFile(path)) {
                            served = true;
                            break;
                        }
                    } catch (Throwable t) {
                        // fall through: unreadable is not served
                    }
                }
                if (!served) {
                    missing.add(path);
                }
            }
            if (!missing.isEmpty()) {
                failed++;
                Trace.error("split-package-repair FAIL package=" + repair.packageName() + " owner=" + owner
                        + " does not serve " + missing.size() + " of the " + repair.paths().size()
                        + " class(es) the repair moved: " + SplitPackagePlan.elide(missing)
                        + " -- those classes are in the layer's package set nowhere and would be"
                        + " silently missing");
            }
        }
        return failed;
    }

    /**
     * Names the candidate jars that were not inspected because they carry no mod, so the denominator
     * on the PASS line can be audited instead of trusted.
     */
    private static String skippedNote(List<String> skippedNames) {
        if (skippedNames.isEmpty()) {
            return " (no candidate jar was skipped; every mod file seen at locator time was inspected)";
        }
        return " (skipped " + skippedNames.size() + " candidate jar(s) that carry no mod and therefore"
                + " never enter the game layer: " + SplitPackagePlan.elide(skippedNames) + ")";
    }

    /** Every class resource of {@code packageName} served by any of the colliding modules. */    private static List<String> classNames(String packageName, Set<String> moduleNames,
            Map<String, List<IModFile>> modulesToFiles, Map<IModFile, String> names) {
        String prefix = packageName.replace('.', '/') + "/";
        Set<String> classes = new TreeSet<>();
        for (String moduleName : moduleNames) {
            for (IModFile modFile : modulesToFiles.getOrDefault(moduleName, List.of())) {
                try {
                    modFile.getContents().visitContent(prefix, (relativePath, resource) ->
                            classes.add(moduleName + " -> " + relativePath));
                } catch (Throwable t) {
                    classes.add(moduleName + " -> <contents unreadable: " + t + ">");
                }
            }
        }
        return new ArrayList<>(classes);
    }

    /**
     * Two colliding mod files with the same mod id are a duplicate-mod situation that
     * {@code UniqueModListBuilder} may discard one of, so the collision may never reach the layer.
     * Saying so is the difference between a diagnosis and a false alarm.
     */
    private static String duplicateIdNote(Set<String> moduleNames, Map<String, List<IModFile>> files,
            Map<IModFile, String> names) {
        Set<String> ids = new LinkedHashSet<>();
        Path location = null;
        for (String moduleName : moduleNames) {
            for (IModFile modFile : files.getOrDefault(moduleName, List.of())) {
                ids.add(modFile.getId());
                location = modFile.getFilePath();
            }
        }
        if (ids.size() < moduleNames.size()) {
            return " note=these modules share mod id(s) " + ids + " (last seen at " + location
                    + "), so FML may discard one as a duplicate before the layer is built; run with"
                    + " -Dforbric.bootstrap.splitPackage=off to see the layer's own verdict";
        }
        return "";
    }

    private static String describe(IModFile modFile) {
        try {
            return modFile.getId() + " (" + modFile.getFilePath() + ")";
        } catch (Throwable t) {
            return String.valueOf(modFile);
        }
    }
}
