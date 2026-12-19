#requires -Version 5.1
<#
.SYNOPSIS
    Build the native Fabric API modules, package them as Fabric mod jars, and verify them.

.DESCRIPTION
    Plain javac. No Gradle, no network, no external dependency resolution. Everything the build
    needs is a path on disk and is listed in Get-CompileClasspath below, so "what did this build
    depend on" has exactly one answer.

    Steps:
      1. locate the DEPLOYED compile class path (patched Minecraft, NeoForge universal, event bus)
      2. compile each module with javac --release 21
      3. package each module as a Fabric mod jar (fabric.mod.json at the root, no
         META-INF/neoforge.mods.toml, so platform/bootstrap promotes it to a game-layer mod)
      4. run ContractCheck against the built jars
      5. copy the jars into bin/dist for the acceptance harness

    Keep this file ASCII-only: Windows PowerShell 5.1 reads .ps1 using the ANSI code page unless a
    UTF-8 BOM is present, and PowerShell 5.1 also reads UTF-8 data files as GBK. Nothing here does
    string round-trips on text files; all text handling is left to javac and the JVM.

.PARAMETER SkipCheck
    Build only; do not run the contract harness.

.PARAMETER Clean
    Delete bin/ first.

.PARAMETER Module
    Compile, package and (unless -SkipCheck) verify only this module and the modules it
    depends on. Added so a workstream adding one module can compile it while another module
    in the same tree is mid-edit. A full build is the default and is what the acceptance
    harness runs; this switch exists for iteration only, and it still refuses to compile a
    module whose declared dependencies are absent, so it cannot hide a broken order.
#>
param(
    [switch]$SkipCheck,
    [switch]$Clean,
    [string]$Module
)

$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

$root = Split-Path -Parent $MyInvocation.MyCommand.Path

# The repository root is the nearest ancestor that holds the read-only shared trees this build
# reads from (probe/, platform/neoforge/). It is FOUND by walking up rather than written as a fixed
# number of "..\" hops, because a parallel worktree copy does not sit at the same depth as the
# canonical tree and a hardcoded depth resolves to the wrong repository there - silently, and only
# as "missing the deployed patched Minecraft jar" much later.
$repo = $root
while ($true) {
    $parent = Split-Path -Parent $repo
    if (-not $parent -or $parent -eq $repo) {
        throw "Could not locate the repository root above $root (no ancestor of it contains 'probe')"
    }
    $repo = $parent
    if (Test-Path -LiteralPath (Join-Path $repo 'probe')) { break }
}

# ---------------------------------------------------------------- toolchain

$env:JAVA_HOME = 'C:\Program Files\Java\jdk-25.0.4.1'
$javac = Join-Path $env:JAVA_HOME 'bin\javac.exe'
$java  = Join-Path $env:JAVA_HOME 'bin\java.exe'
$jarExe = Join-Path $env:JAVA_HOME 'bin\jar.exe'

foreach ($tool in @($javac, $java, $jarExe)) {
    if (-not (Test-Path $tool)) { throw "Missing JDK tool: $tool" }
}

# ---------------------------------------------------------------- compile class path

<#
    Two declarative configuration files, and no module name anywhere in this script:

      config\compile-classpath.json   the PLATFORM class path: what every module sees, because it is
                                      the surface of the game and of NeoForge itself
      modules\<module>\module.json    that module's own release, dependencies and extra compile
                                      class path entries, EACH WITH ITS WRITTEN REASON

    Why the split exists: before it, the per-module facts were switch/case branches and prose inside
    this file, so two agents working on two different modules both had to edit this one file. An
    agent that touches one module now edits only files under that module's own directory.

    The compile class path comes from the DEPLOYED artifacts, never from a clone (FORBRIC-BASELINE.md
    section 4: conclusions about runtime behaviour must come from the deployed artifact).
#>

$script:FileCache = Join-Path $env:USERPROFILE '.gradle\caches\modules-2\files-2.1'

<#
    Reads a JSON configuration file with .NET rather than Get-Content, because PowerShell 5.1 reads a
    UTF-8 file without a BOM as GBK and this parser must not be the thing that corrupts a reason.
#>
function Read-JsonConfig($path) {
    if (-not (Test-Path -LiteralPath $path)) {
        throw "Missing configuration file: $path"
    }
    $text = [System.IO.File]::ReadAllText($path, [System.Text.Encoding]::UTF8)
    try { return ($text | ConvertFrom-Json) } catch { throw "Configuration file $path is not valid JSON: $_" }
}

<#
    Locates one cache jar from its coordinates. Version-pinned, and exactly one match or it throws: a
    cache layout change must fail loudly rather than silently pick a different version.
#>
function Resolve-CacheJar($entry) {
    $jarName = "$($entry.artifact)-$($entry.version)"
    if ($entry.classifier) { $jarName = "$jarName-$($entry.classifier)" }
    $jarName = "$jarName.jar"
    # String concatenation, not Join-Path: Join-Path validates wildcards and rejects the '*' these
    # cache paths need.
    #
    # Note the layout: Gradle's module cache names the group directory VERBATIM -
    # files-2.1\io.netty\netty-buffer\... - and does not split it on dots. Splitting it produces a
    # path that simply does not exist, which reads as "the library is not cached".
    $pattern = "$script:FileCache\$($entry.group)\$($entry.artifact)\$($entry.version)\*\$jarName"
    $hit = @(Get-ChildItem -Path $pattern -ErrorAction SilentlyContinue | Where-Object { $_.Name -notmatch 'sources|javadoc' })
    if ($hit.Count -ne 1) { throw "Expected exactly one $pattern, found $($hit.Count)" }
    return $hit[0].FullName
}

function Get-PlatformClasspath {
    $cfg = Read-JsonConfig (Join-Path $root 'config\compile-classpath.json')
    $paths = New-Object System.Collections.Generic.List[string]
    foreach ($e in $cfg.entries) {
        if ($e.kind -eq 'cache') {
            $paths.Add((Resolve-CacheJar $e))
        } elseif ($e.kind -eq 'path') {
            $p = Join-Path $repo $e.path
            if (-not (Test-Path -LiteralPath $p)) {
                throw "Missing a declared platform class path entry: $p`nReason it is declared: $($e.why)"
            }
            $paths.Add($p)
        } else {
            throw "Unknown class path entry kind '$($e.kind)' in config\compile-classpath.json"
        }
    }
    if ($paths.Count -eq 0) { throw 'config\compile-classpath.json declared no entries' }
    return @($paths)
}

function Get-ModuleConfig($module) {
    $path = Join-Path $root "modules\$module\module.json"
    if (-not (Test-Path -LiteralPath $path)) {
        throw "Module $module has no module.json at $path. Every module declares its release, its dependencies and its extra compile class path there, because a module built from silent defaults is a module whose contract nobody wrote down."
    }
    return Read-JsonConfig $path
}

<#
    A module's OWN extra compile class path entries, each of which must carry a written reason. The
    reason is enforced, not decorative: an entry without one is refused, so widening a module's
    compile surface is always a deliberate act whose justification is recorded at the module.
#>
function Get-ModuleExtraClasspath($module) {
    $cfg = Get-ModuleConfig $module
    $paths = New-Object System.Collections.Generic.List[string]
    if ($cfg.compileClasspath) {
        foreach ($e in $cfg.compileClasspath) {
            if (-not $e.why) {
                throw "Module $module declares the compile class path entry '$($e.group):$($e.artifact):$($e.version)' with no reason. Write the reason in modules\$module\module.json."
            }
            $paths.Add((Resolve-CacheJar $e))
        }
    }
    return @($paths)
}

<#
    The union of every module's extra entries. Used for the harness, the tools and the acceptance
    test mod - never for compiling a module, which sees only its own.

    Two modules are allowed to declare the same jar, because each declaration is a statement about
    that module. They are NOT allowed to declare DIFFERENT VERSIONS of the same artifact: the union
    is one class path, and two versions of one jar on it would be resolved by order rather than by
    intent. That is checked here rather than discovered as a strange runtime failure later.
#>
function Get-AllModuleExtras {
    $paths = New-Object System.Collections.Generic.List[string]
    $versionOf = @{}
    $ownerOf = @{}
    foreach ($m in Get-ModuleNames) {
        $cfg = Get-ModuleConfig $m
        if ($cfg.compileClasspath) {
            foreach ($e in $cfg.compileClasspath) {
                $key = "$($e.group):$($e.artifact)"
                $v = "$($e.version)"
                if ($versionOf.ContainsKey($key) -and $versionOf[$key] -ne $v) {
                    throw "Modules $($ownerOf[$key]) and $m declare different versions of $key ($($versionOf[$key]) vs $v). The harness class path is the union of both, so one version would silently win by order."
                }
                $versionOf[$key] = $v
                $ownerOf[$key] = $m
            }
        }
        foreach ($p in Get-ModuleExtraClasspath $m) {
            if (-not $paths.Contains($p)) { $paths.Add($p) }
        }
    }
    return @($paths)
}

<#
    Declared inter-module compile dependencies, read from each module's own module.json.

    Declared rather than discovered because there is no build tool here to discover them, and a
    dependency that exists only in javac's head is one that silently breaks the day the modules are
    compiled in a different order. Adding a dependency means adding it to the module that has it.
#>
function Get-ModuleDependencies($module) {
    $cfg = Get-ModuleConfig $module
    if (-not $cfg.dependsOn) { return @() }
    return @($cfg.dependsOn)
}

<#
    The javac release per module, read from the module's own module.json.

    Everything compiles at 21 except where a module says otherwise and writes down why, in its own
    module.json under "release" and "releaseWhy". Two modules could legitimately disagree, and that
    disagreement lives with the modules rather than in a switch here. The JDK this project builds
    with is 25, so a module that asks for 25 changes which classes are emitted for that one module
    and nothing else.
#>
function Get-ModuleRelease($module) {
    $cfg = Get-ModuleConfig $module
    if (-not $cfg.release) { throw "Module $module's module.json declares no release" }
    return [int]$cfg.release
}

<#
    The COMPILE-TIME class-tweaker overlay a module declares, or $null.

    Why a module can need one, and why this is not module-specific code: a Fabric mod that ships a
    class tweaker compiles against a Minecraft in which that class tweaker has ALREADY been applied.
    That is not a build-tool convenience, it is what the source means. fabric-renderer-api-v1's
    MultiPartModelMixin is `implements BlockStateModel` and marks emitQuads @Override; emitQuads is
    not on the deployed BlockStateModel, it arrives through the class tweaker's
    `transitive-inject-interface BlockStateModel FabricBlockStateModel`. Without the overlay javac
    rejects 43 members across 15 files of upstream's unmodified source, and the diagnostics point at
    the call sites rather than at the missing injection.

    Forbric already applies exactly this transformation at RUNTIME (dev.forbric.bootstrap
    .InterfaceInjectionIndex, run by InterfaceInjectionProcessor before Mixin), so the honest
    compile-time view is the same transformation, not a rewrite of upstream's source. The overlay
    jar is derived on every build from the module's own class tweaker and the DEPLOYED patched
    Minecraft jar, and it is placed FIRST on that module's compile class path, so javac reads the
    tweaked definition of the dozen classes the tweaker names and the deployed definition of
    everything else.

    The declaration lives in the module's own module.json, with a mandatory reason, exactly like a
    compile class path entry - this script still contains no module name:
      "classTweakerCompile": { "resource": "src/main/resources/<module>.classtweaker", "why": "..." }
#>
function Get-ModuleClassTweakerOverlay($module) {
    $cfg = Get-ModuleConfig $module
    if (-not $cfg.classTweakerCompile) { return $null }
    if (-not $cfg.classTweakerCompile.why) {
        throw "Module $module declares classTweakerCompile with no reason. Write the reason in modules\$module\module.json: a compile-time overlay is a claim about what the module's source means."
    }
    $rel = [string]$cfg.classTweakerCompile.resource
    if (-not $rel) { throw "Module $module declares classTweakerCompile with no resource" }
    $path = Join-Path $root "modules\$module\$rel"
    if (-not (Test-Path -LiteralPath $path)) {
        throw "Module $module declares classTweakerCompile resource '$rel', which does not exist at $path"
    }
    return $path
}

<#
    Whether a module contributes DATA rather than code.

    Why this exists at all: a Fabric module is not necessarily a jar of classes.
    fabric-transitive-access-wideners-v1's deployed upstream jar is 12,508 B and contains ZERO class
    files - its entire published surface is the .classtweaker file its own fabric.mod.json names, which
    the discovery layer translates into a NeoForge access transformer and applies to the game. There is
    nothing to compile, and a build that demanded sources would force a placeholder .java into a jar
    whose measured shape is "no class files", so the placeholder would be the only thing in it with no
    upstream counterpart.

    Declared, with a reason, exactly like classTweakerCompile and for the same reason: a module that
    compiles nothing because that is what it is, and a module that compiles nothing because its source
    directory was deleted, must not look the same. A data-only module still has to ship a
    fabric.mod.json, and the package step below still refuses one without it - this flag skips javac, it
    does not skip the contract.
#>
function Get-ModuleDataOnly($module) {
    $cfg = Get-ModuleConfig $module
    if ($cfg.dataOnly -ne $true) { return $false }
    if (-not $cfg.dataOnlyWhy) {
        throw "Module $module declares dataOnly with no reason. Write the reason in modules\$module\module.json: a module that compiles nothing is a claim about what it contributes."
    }
    return $true
}

<#
    Every jar Minecraft itself pulls in, resolved from Minecraft's own dependency metadata.

    Why this is needed at all: a class initialiser is not a compile-time dependency. Our compile
    class path is sufficient to COMPILE the modules - nothing in this project names netty - but
    net.minecraft.resources.Identifier's <clinit> touches netty, and Event's <clinit> touches
    Identifier (for DEFAULT_PHASE). So the contract harness, which actually loads and initialises
    these classes, needs Minecraft's runtime libraries as well.

    Resolved from net.neoforged:minecraft-dependencies:26.2's Gradle module metadata, which pins each
    library to exactly one version, rather than by globbing the cache for a name and hoping. The
    parser is deliberately literal: it looks for the three keys in sequence and takes the "strictly"
    version. Anything it cannot parse is reported and skipped, never guessed.
#>
function Get-MinecraftRuntimeClasspath($fileCache) {
    $modulePattern = Join-Path $fileCache 'net.neoforged\minecraft-dependencies\26.2\*\minecraft-dependencies-26.2.module'
    $module = @(Get-ChildItem -Path $modulePattern -ErrorAction SilentlyContinue)

    # Missing metadata is a DEGRADED environment, not an error in the tree: on 2026-11-06 the whole
    # net.neoforged\minecraft-dependencies directory had been pruned from the Gradle cache while the repository was
    # untouched, and this host cannot reach maven.neoforged.net to fetch it again. Failing here makes every clean build
    # and three gate items impossible for a reason that has nothing to do with Forbric.
    #
    # The fallback returns nothing and says so LOUDLY, because the list this function adds is a small superset of the
    # libraries config\compile-classpath.json already pins: that file carries netty (buffer, transport, common,
    # codec-base), guava, brigadier, gson, fastutil, authlib, datafixerupper, slf4j, commons-lang3, annotations, jspecify,
    # mergetool, bus and the NeoForge jar. Whether the extra entries matter is decided by the CONTRACT-CHECK gate, which
    # actually loads and initialises the classes - not by this comment.
    #
    # More than one file is still an error: ambiguity is a real defect, absence is an environment fact.
    if ($module.Count -gt 1) { throw "Expected exactly one $modulePattern, found $($module.Count)" }

    if ($module.Count -eq 0) {
        Write-Warning ('Gradle metadata absent ({0}); continuing WITHOUT the extra Minecraft runtime libraries. config\compile-classpath.json still pins the library set, so the build may be complete - CONTRACT-CHECK decides that. Re-resolve when the host can reach maven.neoforged.net again.' -f $modulePattern)
        return @()
    }

    $text = [System.IO.File]::ReadAllText($module[0].FullName)
    $regex = [regex]'"group"\s*:\s*"(?<g>[^"]+)"\s*,\s*"module"\s*:\s*"(?<m>[^"]+)"\s*,\s*"version"\s*:\s*\{\s*"strictly"\s*:\s*"(?<v>[^"]+)"'
    $coords = New-Object System.Collections.Generic.List[string]
    $seen = New-Object System.Collections.Generic.HashSet[string]

    foreach ($match in $regex.Matches($text)) {
        $coord = "$($match.Groups['g'].Value):$($match.Groups['m'].Value):$($match.Groups['v'].Value)"
        if ($seen.Add($coord)) { $coords.Add($coord) }
    }

    if ($coords.Count -eq 0) { throw "Parsed no dependencies out of $($module[0].FullName); the metadata format changed" }

    $resolved = New-Object System.Collections.Generic.List[string]
    $missing = New-Object System.Collections.Generic.List[string]

    foreach ($coord in $coords) {
        $parts = $coord.Split(':')
        $group = $parts[0]
        $artifact = $parts[1]
        $version = $parts[2]
        $pattern = "$fileCache\$group\$artifact\$version\*\$artifact-$version.jar"
        $found = @(Get-ChildItem -Path $pattern -ErrorAction SilentlyContinue | Where-Object { $_.Name -notmatch 'sources|javadoc' })

        if ($found.Count -eq 1) {
            $resolved.Add($found[0].FullName)
        } else {
            $missing.Add("$coord (matched $($found.Count))")
        }
    }

    if ($missing.Count -gt 0) {
        Write-Host ("  minecraft runtime: {0} resolved, {1} not present in the cache:" -f $resolved.Count, $missing.Count)
        foreach ($m in $missing) { Write-Host ("    not found: " + $m) }
    } else {
        Write-Host ("  minecraft runtime: {0} libraries resolved" -f $resolved.Count)
    }

    return $resolved
}

<#
    The two lists this build keeps apart on purpose:

      Platform  - what every module is allowed to compile against
      Union     - Platform plus the union of every module's own extras: what the harness, the tools
                  and the acceptance test mod compile and run against. The module jars are still
                  deliberately NOT part of it; see the note at the contract check.
      HarnessOnly - jars only the harness needs at run time.

    Keeping Platform and Union apart is the point: if a module starts needing a jar it did not
    declare, that is a signal the module has grown a dependency it should not have, and the build
    fails at that module rather than quietly widening every module's compile surface.
#>
function Get-CompileClasspath {
    $platform = Get-PlatformClasspath
    $extras = Get-AllModuleExtras

    # Minecraft's own runtime libraries, resolved from the dependency metadata rather than guessed.
    # (brigadier and guava used to be listed here as harness-only; each is now declared by the module
    # that needs it on the COMPILE class path, with its reason, because a module's published text
    # dereferences a type from each of them.)
    $harnessOnlyPaths = @()

    $harnessOnlyPaths += Get-MinecraftRuntimeClasspath $script:FileCache

    <#
        The two jars the TOOLS link, as distinct from the jars the modules and the harness link.

        This is a separate list on purpose. $toolsExtra is used for exactly one thing - compiling and
        running tools\ClassTweakerOverlay.java, which rewrites class files and links nothing else -
        so it is the narrowest class path in the build. In particular it does NOT go near the module
        compile: a module that could name org.objectweb.asm would be a module that had drifted into
        tool territory, and the platform list is where that would be noticed.

        Both are already resolved for the harness below; declaring them a second time here is what
        makes the dependency visible at the place it is taken.
    #>
    $toolsExtra = @()
    foreach ($glob in @(
        'org.ow2.asm\asm\9.10.1\*\asm-9.10.1.jar',
        'org.ow2.asm\asm-tree\9.10.1\*\asm-tree-9.10.1.jar'
    )) {
        $hit = @(Get-ChildItem -Path "$script:FileCache\$glob" -ErrorAction SilentlyContinue | Where-Object { $_.Name -notmatch 'sources|javadoc' })
        if ($hit.Count -ne 1) { throw "Expected exactly one cached $glob, found $($hit.Count)" }
        $toolsExtra += $hit[0].FullName
    }

    $fmlExtras = @(
        'net.neoforged\mergetool\2.0.7\*\mergetool-2.0.7-api.jar',
        'net.neoforged\JarJarSelector\0.5.1\*\JarJarSelector-0.5.1.jar',
        'net.neoforged\JarJarMetadata\0.5.1\*\JarJarMetadata-0.5.1.jar',
        'net.neoforged\accesstransformers\11.0.2\*\accesstransformers-11.0.2.jar',
        'com.electronwill.night-config\toml\3.9.0\*\toml-3.9.0.jar',
        'com.electronwill.night-config\core\3.9.0\*\core-3.9.0.jar',
        'net.jodah\typetools\0.6.3\*\typetools-0.6.3.jar',
        'net.minecrell\terminalconsoleappender\1.3.0\*\terminalconsoleappender-1.3.0.jar',
        'net.fabricmc\sponge-mixin\0.17.3+mixin.0.8.7\*\sponge-mixin-0.17.3+mixin.0.8.7.jar',
        'io.github.llamalad7\mixinextras-neoforge\0.5.4\*\mixinextras-neoforge-0.5.4.jar',
        'org.ow2.asm\asm\9.10.1\*\asm-9.10.1.jar',
        'org.ow2.asm\asm-tree\9.10.1\*\asm-tree-9.10.1.jar',
        'org.ow2.asm\asm-analysis\9.10.1\*\asm-analysis-9.10.1.jar',
        'org.ow2.asm\asm-commons\9.10.1\*\asm-commons-9.10.1.jar',
        'org.ow2.asm\asm-util\9.10.1\*\asm-util-9.10.1.jar',
        'org.apache.maven\maven-artifact\3.9.16\*\maven-artifact-3.9.16.jar',
        'org.codehaus.plexus\plexus-utils\3.6.1\*\plexus-utils-3.6.1.jar',
        'com.google.code.gson\gson\2.14.0\*\gson-2.14.0.jar',
        'org.apache.commons\commons-lang3\3.20.0\*\commons-lang3-3.20.0.jar',
        'commons-io\commons-io\2.20.0\*\commons-io-2.20.0.jar',
        'org.apache.logging.log4j\log4j-api\2.26.0\*\log4j-api-2.26.0.jar',
        'org.apache.logging.log4j\log4j-core\2.26.0\*\log4j-core-2.26.0.jar',
        'org.apache.logging.log4j\log4j-slf4j2-impl\2.26.0\*\log4j-slf4j2-impl-2.26.0.jar',
        'net.sf.jopt-simple\jopt-simple\5.0.4\*\jopt-simple-5.0.4.jar'
    )

    foreach ($glob in $fmlExtras) {
        $pattern = "$script:FileCache\$glob"
        $hit = @(Get-ChildItem -Path $pattern -ErrorAction SilentlyContinue | Where-Object { $_.Name -notmatch 'sources|javadoc' })
        if ($hit.Count -ge 1) {
            $harnessOnlyPaths += $hit[0].FullName
        } else {
            Write-Host ("  warning: FML runtime library not cached, harness may fail to load it: " + $glob)
        }
    }

    return @{
        Platform = $platform
        Union = @($platform + $extras)
        Extras = $extras
        HarnessOnly = $harnessOnlyPaths
        ToolsExtra = $toolsExtra
    }
}

<#
    Compile order: a module's dependencies always precede it. Verified rather than assumed, so a
    cycle in the declarations above fails the build instead of producing a class-not-found.
#>
function Get-CompileOrder($modules) {
    $order = New-Object System.Collections.Generic.List[string]
    $state = @{}

    function Visit($m) {
        if ($state[$m] -eq 'done') { return }
        if ($state[$m] -eq 'visiting') { throw "Module dependency cycle involving $m" }
        $state[$m] = 'visiting'
        foreach ($d in Get-ModuleDependencies $m) {
            if ($modules -notcontains $d) { throw "Module $m depends on $d, which is not a module here" }
            Visit $d
        }
        $state[$m] = 'done'
        $order.Add($m)
    }

    foreach ($m in $modules) { Visit $m }
    return @($order)
}

# ---------------------------------------------------------------- helpers

function Write-Section($text) {
    Write-Host ''
    Write-Host ('=' * 72)
    Write-Host $text
    Write-Host ('=' * 72)
}

function Get-ModuleNames {
    $modulesDir = Join-Path $root 'modules'
    return @(Get-ChildItem -LiteralPath $modulesDir -Directory | Sort-Object Name | ForEach-Object { $_.Name })
}

function Get-ModuleSourceDirs($module) {
    $src = Join-Path $root ("modules\$module\src\main\java")
    if (-not (Test-Path $src)) { throw "Module $module has no sources at $src" }
    return @($src)
}

function Get-ModuleResources($module) {
    $res = Join-Path $root ("modules\$module\src\main\resources")
    if (Test-Path $res) { return $res }
    return $null
}

<#
    Every jar Minecraft itself pulls in, resolved from Minecraft's own dependency metadata.

    Why this is needed at all: a class initialiser is not a compile-time dependency. Our compile
    class path is sufficient to COMPILE the modules - nothing in this project names netty - but
    net.minecraft.resources.Identifier's <clinit> touches netty, and Event's <clinit> touches
    Identifier (for DEFAULT_PHASE). So the contract harness, which actually loads and initialises
    these classes, needs Minecraft's runtime libraries as well.

    Resolved from net.neoforged:minecraft-dependencies:26.2's Gradle module metadata, which pins
    each library to exactly one version, rather than by globbing the cache for a name and hoping.
    The parser is deliberately literal: it looks for the three keys in sequence and takes the
    "strictly" version. Anything it cannot parse is reported and skipped, never guessed.
#>
function Get-MinecraftRuntimeClasspath($fileCache) {
    $modulePattern = Join-Path $fileCache 'net.neoforged\minecraft-dependencies\26.2\*\minecraft-dependencies-26.2.module'
    $module = @(Get-ChildItem -Path $modulePattern -ErrorAction SilentlyContinue)

    # Missing metadata is a DEGRADED environment, not an error in the tree: on 2026-11-06 the whole
    # net.neoforged\minecraft-dependencies directory had been pruned from the Gradle cache while the repository was
    # untouched, and this host cannot reach maven.neoforged.net to fetch it again. Failing here makes every clean build
    # and three gate items impossible for a reason that has nothing to do with Forbric.
    #
    # The fallback returns nothing and says so LOUDLY, because the list this function adds is a small superset of the
    # libraries config\compile-classpath.json already pins: that file carries netty (buffer, transport, common,
    # codec-base), guava, brigadier, gson, fastutil, authlib, datafixerupper, slf4j, commons-lang3, annotations, jspecify,
    # mergetool, bus and the NeoForge jar. Whether the extra entries matter is decided by the CONTRACT-CHECK gate, which
    # actually loads and initialises the classes - not by this comment.
    #
    # More than one file is still an error: ambiguity is a real defect, absence is an environment fact.
    if ($module.Count -gt 1) { throw "Expected exactly one $modulePattern, found $($module.Count)" }

    if ($module.Count -eq 0) {
        Write-Warning ('Gradle metadata absent ({0}); continuing WITHOUT the extra Minecraft runtime libraries. config\compile-classpath.json still pins the library set, so the build may be complete - CONTRACT-CHECK decides that. Re-resolve when the host can reach maven.neoforged.net again.' -f $modulePattern)
        return @()
    }

    $text = [System.IO.File]::ReadAllText($module[0].FullName)
    $regex = [regex]'"group"\s*:\s*"(?<g>[^"]+)"\s*,\s*"module"\s*:\s*"(?<m>[^"]+)"\s*,\s*"version"\s*:\s*\{\s*"strictly"\s*:\s*"(?<v>[^"]+)"'
    $coords = New-Object System.Collections.Generic.List[string]
    $seen = New-Object System.Collections.Generic.HashSet[string]

    foreach ($match in $regex.Matches($text)) {
        $coord = "$($match.Groups['g'].Value):$($match.Groups['m'].Value):$($match.Groups['v'].Value)"
        if ($seen.Add($coord)) { $coords.Add($coord) }
    }

    if ($coords.Count -eq 0) { throw "Parsed no dependencies out of $($module[0].FullName); the metadata format changed" }

    $resolved = New-Object System.Collections.Generic.List[string]
    $missing = New-Object System.Collections.Generic.List[string]

    foreach ($coord in $coords) {
        $parts = $coord.Split(':')
        $group = $parts[0]
        $artifact = $parts[1]
        $version = $parts[2]
        # Built with string concatenation rather than Join-Path, because Join-Path validates
        # wildcards and rejects the two-star pattern these cache paths need.
        #
        # Note the layout: Gradle's module cache names the group directory VERBATIM -
        # files-2.1\io.netty\netty-buffer\... - and does not split it on dots. Splitting it
        # produces a path that simply does not exist, which reads as "the library is not cached".
        $pattern = "$fileCache\$group\$artifact\$version\*\$artifact-$version.jar"
        $found = @(Get-ChildItem -Path $pattern -ErrorAction SilentlyContinue | Where-Object { $_.Name -notmatch 'sources|javadoc' })

        if ($found.Count -eq 1) {
            $resolved.Add($found[0].FullName)
        } else {
            $missing.Add("$coord (matched $($found.Count))")
        }
    }

    if ($missing.Count -gt 0) {
        Write-Host ("  minecraft runtime: {0} resolved, {1} not present in the cache:" -f $resolved.Count, $missing.Count)
        foreach ($m in $missing) { Write-Host ("    not found: " + $m) }
    } else {
        Write-Host ("  minecraft runtime: {0} libraries resolved" -f $resolved.Count)
    }

    return $resolved
}

<#
    Runs javac with an argument file. An argument file rather than a command line because
    PowerShell 5.1 splits on spaces inside paths and the JDK lives under "Program Files"; the
    @-file form is the JDK's own answer to that and needs no quoting at all.

    javac reads @-files as UTF-8 since JDK 9, so non-ASCII paths survive.
#>
<#
    Writes a javac argument file as UTF-8 WITHOUT a byte-order mark.

    This is not a detail to skip: Set-Content -Encoding UTF8 in PowerShell 5.1 emits a BOM, and
    javac reads the @-file as a stream of options whose first byte is then U+FEFF. The failure is
    the thoroughly misleading "invalid flag: ?-encoding", which looks like a broken javac
    installation. .NET's UTF8Encoding($false) is the only way to get a BOM-less UTF-8 file from
    PowerShell 5.1 without a string round trip.
#>
function Write-ArgFile($path, $lines) {
    $encoding = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllLines($path, [string[]]$lines, $encoding)
}

function Invoke-Javac($argsFile) {
    # javac localises its diagnostics from the JVM's default locale. On this host that locale is a
    # non-English code page, so every diagnostic this build printed arrived as mojibake - not merely
    # hard to read, but IMPOSSIBLE to quote, which is what a refusal or a falsification has to do.
    # The -J options must be on the command line: javac rejects them inside an @argfile ("invalid
    # flag"). This changes the rendering of a diagnostic and nothing else - a message's identity,
    # its position and its exit code are untouched, and no source or argfile is re-encoded.
    #
    # A WARNING must not become an abort. Windows PowerShell turns every line a native command writes
    # to stderr into an ErrorRecord, and this file runs under $ErrorActionPreference = 'Stop', so a
    # single deprecation warning out of the acceptance test mod ended the build before section 4 and
    # ContractCheck never ran (measured 2026-11-20: ContentRegistryDrive.java:67 warned about
    # ComposterBlock.COMPOSTABLES and the whole build reported exit 1 with the contract unverified).
    # The exit code is the contract with javac - it is what the callers branch on, and 'Continue' here
    # does not weaken it, because a real compile failure still returns non-zero and still stops the
    # caller. Suppress only the throw, never the check.
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'

    try {
        & $javac '-J-Duser.language=en' '-J-Duser.country=US' "@$argsFile" 2>&1 | ForEach-Object { Write-Host $_ }
    } finally {
        $ErrorActionPreference = $previous
    }

    return $LASTEXITCODE
}

# ---------------------------------------------------------------- main

Write-Section '1. compile class path (deployed artifacts only)'
$classpathResult = Get-CompileClasspath
$platformClasspath = $classpathResult.Platform
$classpath = $classpathResult.Union
$harnessOnly = $classpathResult.HarnessOnly
$toolsExtra = $classpathResult.ToolsExtra
foreach ($entry in $platformClasspath) { Write-Host ("  (platform) {0}" -f $entry) }
foreach ($entry in $classpathResult.Extras) { Write-Host ("  (module-declared) {0}" -f $entry) }
foreach ($entry in $harnessOnly) { Write-Host ("  (harness only) {0}" -f $entry) }
# CONTENT hashes, not lengths, and this is the fix for a defect that was demonstrated rather than
# theorised. Lengths were a cheap proxy for content and the proxy lied in the one way that matters:
# a class-path jar whose bytes change while its size stays identical left this key unchanged, so
# every module compiled against it was reported "up to date" while holding classes produced against
# different bytecode. That is not hypothetical - the same proxy shape was found in three places in
# this file on 2026-10-07 (here, $moduleExtras, and the skip condition below).
#
# Measured before choosing: SHA256 over the 100.3 MB of platform artifacts takes 0.19 s, and this
# key is SHARED across modules, so the strong signal costs 0.19 s once per build. There was no
# performance argument for the weak one.
$cacheKey = (($classpath + $harnessOnly) | ForEach-Object {
    (Get-FileHash -LiteralPath $_ -Algorithm SHA256).Hash
}) -join '-'
Write-Host ("  cacheKey={0} (content, {1} entries)" -f $cacheKey.Substring(0, [Math]::Min(48, $cacheKey.Length)), ($classpath + $harnessOnly).Count)

# The toolchain belongs in the key too: a javac change recompiles differently with no source, no
# class path and no module.json change at all, and nothing else in the key would notice.
#
# Newlines are folded to spaces because the stamp is a LINE-oriented record and this value is one of
# its lines: a multi-line component would silently shift every following component onto a line the
# reader attributes to a different name, which is a staleness detector corrupting its own evidence.
#
# `try` is a STATEMENT in PowerShell, not an expression: `(try { ... } catch { ... })` parses without
# error and then fails at run time with "The term 'try' is not recognized as the name of a cmdlet".
# The parser accepting it is why this has to be run rather than merely parsed.
$javacVersion = '(javac -version failed)'
try { $javacVersion = ((& $javac -version 2>&1 | Out-String).Trim() -replace '\r?\n', ' ') } catch { }
Write-Host ("  javac={0}" -f $javacVersion)

# build.ps1's OWN hash. Everything that decides how a module is compiled lives in this file - the
# javac flags, the release level, the class path assembly - so an edit here must invalidate every
# cached module or the edit silently does not take effect.
$buildScriptHash = (Get-FileHash -LiteralPath $PSCommandPath -Algorithm SHA256).Hash

if ($Clean) {
    $bin = Join-Path $root 'bin'
    if (Test-Path $bin) { Remove-Item -LiteralPath $bin -Recurse -Force }
}

$binDir = Join-Path $root 'bin'
$distDir = Join-Path $binDir 'dist'
$tmpDir = Join-Path $binDir 'tmp'
New-Item -ItemType Directory -Force -Path $distDir | Out-Null
New-Item -ItemType Directory -Force -Path $tmpDir | Out-Null

# The compile class path, written down, because it was being reconstructed by hand elsewhere and
# reconstructed wrongly.
#
# WHY: a pre-flight survey (probe\module-preflight.ps1) has to answer "is every library this module
# imports actually reachable from the class path the build uses". The first version of that survey
# looked for this file, did not find it, and fell back to reporting `False` for EVERY import - which is
# not a measurement, it is the absence of one wearing a measurement's clothes. It missed
# com.mojang.logging that way and the module failed its first build with "package does not exist".
#
# Two classes of entry, kept apart on purpose, because they answer different questions:
#   platform\t<path>          what every module gets without declaring anything
#   module-declared\t<path>   what some module asked for; an import satisfied ONLY by one of these is
#                             a dependency the module has not declared for itself, which is the thing
#                             this survey exists to catch
#
# Written on every build rather than cached, so the file cannot disagree with what was just compiled:
# Get-CompileClasspath has already resolved these by this point. `-Clean` removes bin\ and this file is
# rewritten at the start of the next build, so there is no stale-copy window.
$cpFile = Join-Path $binDir 'platform-classpath.txt'
$cpLines = New-Object System.Collections.Generic.List[string]
foreach ($entry in $platformClasspath) { $cpLines.Add("platform`t" + $entry) }
foreach ($entry in $classpathResult.Extras) { $cpLines.Add("module-declared`t" + $entry) }
[System.IO.File]::WriteAllLines($cpFile, $cpLines, (New-Object System.Text.UTF8Encoding($false)))
Write-Host ("  wrote {0} ({1} platform, {2} module-declared)" -f $cpFile, $platformClasspath.Count, $classpathResult.Extras.Count)

$allModules = Get-CompileOrder (Get-ModuleNames)
$modules = $allModules

if ($Module) {
    # The closure of $Module over the declared dependency edges. Computed from the FULL module
    # list so a missing dependency still fails the way it does in a full build, then narrowed,
    # so -Module can never turn "the module I depend on is gone" into a clean compile.
    $needed = New-Object System.Collections.Generic.HashSet[string]
    $queue = New-Object System.Collections.Generic.Queue[string]
    $queue.Enqueue($Module)

    while ($queue.Count -gt 0) {
        $m = $queue.Dequeue()
        if (-not $needed.Add($m)) { continue }
        foreach ($d in Get-ModuleDependencies $m) { $queue.Enqueue($d) }
    }

    foreach ($m in $needed) {
        if ($allModules -notcontains $m) { throw "Module $m is required by $Module but is not a module here" }
    }
    $modules = @($allModules | Where-Object { $needed.Contains($_) })
}

Write-Host ''
Write-Host ("modules (compile order): {0}" -f ($modules -join ' -> '))

# ------------------------------------------------------------------ compile

Write-Section '2. compile'

<#
    STEP 2a: the compile-time class-tweaker overlays, for the modules that declare one.

    This runs BEFORE the module compile, so it cannot be satisfied by the tools compilation in step 4.
    It is deliberately self-contained and guarded: a tree in which no module declares
    classTweakerCompile skips it entirely, with no javac invocation and no artifact, so this step
    costs the nine modules that do not need it exactly nothing.

    The tool itself is compiled with ONLY the two ASM jars (see $toolsExtra): it is a class-file
    rewriter, and every wider class path would be a wider thing for it to link by accident.
#>
$overlayJars = @{}

$overlayModules = @($modules | Where-Object { Get-ModuleClassTweakerOverlay $_ })
if ($overlayModules.Count -gt 0) {
    $overlayClasses = Join-Path $binDir 'overlay-classes'
    New-Item -ItemType Directory -Force -Path $overlayClasses | Out-Null
    Get-ChildItem -LiteralPath $overlayClasses -Recurse -File -Filter *.class -ErrorAction SilentlyContinue |
        Remove-Item -Force

    $toolSources = @(Get-ChildItem -LiteralPath (Join-Path $root 'tools') -Recurse -File -Filter 'ClassTweakerOverlay.java')
    if ($toolSources.Count -ne 1) {
        throw "Expected exactly one ClassTweakerOverlay.java under tools\, found $($toolSources.Count)"
    }

    $overlayArgs = Join-Path $tmpDir 'overlay-tool.javac.args'
    $olines = New-Object System.Collections.Generic.List[string]
    $olines.Add('-encoding'); $olines.Add('UTF-8')
    $olines.Add('--release'); $olines.Add('21')
    $olines.Add('-classpath'); $olines.Add(($toolsExtra -join ';'))
    $olines.Add('-d'); $olines.Add($overlayClasses)
    $olines.Add($toolSources[0].FullName)
    Write-ArgFile $overlayArgs $olines
    if ((Invoke-Javac $overlayArgs) -ne 0) { throw 'javac failed for the class-tweaker overlay tool' }

    # The DEPLOYED patched Minecraft jar, located by the same config the platform class path uses
    # rather than by a hardcoded version string, so a host upgrade fails as "no patched jar", loudly.
    $mcJar = @($platformClasspath | Where-Object { $_ -match 'minecraft-patched-.*\.jar$' })
    if ($mcJar.Count -ne 1) {
        throw "Expected exactly one minecraft-patched-*.jar on the platform class path, found $($mcJar.Count)"
    }

    foreach ($m in $overlayModules) {
        $tw = Get-ModuleClassTweakerOverlay $m
        $overlayJar = Join-Path $binDir "$m\compile-overlay.jar"
        New-Item -ItemType Directory -Force -Path (Split-Path $overlayJar -Parent) | Out-Null
        Write-Host ("  {0}: class-tweaker overlay from {1}" -f $m, (Split-Path $tw -Leaf))

        # Conflicting default methods the module declares it resolves, each with its own reason.
        # Passed explicitly because the injected interface is the MODULE'S OWN class, which does not
        # exist yet at this point - the overlay is what lets the module compile at all, so the method
        # list cannot be read from a jar here. ContractCheck checks the claim against artefacts.
        $resolveArgs = @()
        $cfg = Get-ModuleConfig $m
        if ($cfg.classTweakerCompile.resolveConflictingDefaults) {
            foreach ($rc in $cfg.classTweakerCompile.resolveConflictingDefaults) {
                if (-not $rc.why) {
                    throw "Module $m declares a resolveConflictingDefaults entry for $($rc.target).$($rc.method) with no reason. Write the reason in modules\$m\module.json."
                }
                $resolveArgs += '--resolve'
                $resolveArgs += ($rc.target + '|' + $rc.interface + '|' + $rc.method + '|' + $rc.descriptor)
            }
        }

        & $java '-Dstdout.encoding=UTF-8' '-Dfile.encoding=UTF-8' -cp ($overlayClasses + ';' + ($toolsExtra -join ';')) `
            dev.forbric.fabricapi.nativecheck.ClassTweakerOverlay `
            '--classtweaker' $tw `
            '--minecraft' $mcJar[0] `
            '--out' $overlayJar `
            @resolveArgs
        if ($LASTEXITCODE -ne 0) { throw "ClassTweakerOverlay failed for $m (exit $LASTEXITCODE)" }
        $overlayJars[$m] = $overlayJar
        Write-Host ("    -> {0:N0} B  sha256={1}" -f (Get-Item -LiteralPath $overlayJar).Length,
                (Get-FileHash -LiteralPath $overlayJar -Algorithm SHA256).Hash.Substring(0, 16))
    }
}

$moduleJars = @()

foreach ($module in $modules) {
    # A data-only module has no sources to compile and no class directory to create; its resources are
    # the whole artefact. Skipped here, before Get-ModuleSourceDirs is consulted, so that "the module
    # has no src\main\java" is a declaration the build honours rather than an error it reports.
    if (Get-ModuleDataOnly $module) {
        Write-Host ("  {0}: data-only module (no sources, no classes; resources are the artefact)" -f $module)
        continue
    }

    $classesDir = Join-Path $binDir "$module\classes"
    New-Item -ItemType Directory -Force -Path $classesDir | Out-Null

    # Incremental shortcut: javac's own dependency tracking is not used, so a cached build is
    # only trusted when no source is newer than the newest class file.
    $sources = @(Get-ChildItem -LiteralPath (Get-ModuleSourceDirs $module) -Recurse -File -Filter *.java)
    if ($sources.Count -eq 0) { throw "Module $module has no .java sources" }

    $newestSource = ($sources | Sort-Object LastWriteTime -Descending | Select-Object -First 1).LastWriteTime
    $existingClasses = @(Get-ChildItem -LiteralPath $classesDir -Recurse -File -Filter *.class -ErrorAction SilentlyContinue)
    $newestClass = if ($existingClasses.Count -gt 0) {
        ($existingClasses | Sort-Object LastWriteTime -Descending | Select-Object -First 1).LastWriteTime
    } else { [datetime]::MinValue }

    $stampFile = Join-Path $binDir "$module\.cachekey"
    # The stamp's FIRST line is the key; the lines after it are the components that produced it.
    # Reading only the first line is what keeps the comparison exact while still letting a rebuild
    # say WHICH input moved - and "which input moved" is the question that took two workstreams a
    # combined several hours to answer by hand on 2026-10-07.
    $cachedStamp = if (Test-Path $stampFile) { @(Get-Content -LiteralPath $stampFile) } else { @() }
    $cachedKey = if ($cachedStamp.Count -gt 0) { $cachedStamp[0].Trim() } else { '' }

    # A module's OWN extra compile class path, which only this module sees.
    $moduleExtras = Get-ModuleExtraClasspath $module

    # The stamp covers this module's own declaration as well as the shared class path. A shared-only
    # key would leave a module whose module.json just gained a jar marked "up to date" with the
    # classes it compiled before that jar existed - the exact silent staleness the key exists to stop.
    $moduleCfgFile = Join-Path $root "modules\$module\module.json"

    # The SOURCE FILE LIST is part of the key, not just the newest timestamp.
    #
    # It was not, and that was a real defect rather than a theoretical one: deleting a .java file does
    # not touch any remaining file's timestamp, so the stamp still matched, the build reported "up to
    # date", and the previous run's .class file stayed in bin/<module>/classes and went into the
    # packaged jar. That is how fabric-renderer-api-v1 kept shipping a mixin whose source had been
    # deleted, and ContractCheck caught it - but as "the module still ships LevelExtractorMixin", which
    # reads as a source that was never deleted rather than as a stale artefact. The same shape was fixed
    # for the tools classes earlier ("an EMPTY .java compiles to nothing, javac exits 0, and the
    # previous run's ContractCheck.class is still there to be run").
    $sourcesFile = Join-Path $tmpDir "sources-$module.txt"
    Write-ArgFile $sourcesFile @((($sources | Sort-Object FullName | ForEach-Object { $_.Name }) -join ','))

    # The CONTENT of every source, written to its own file so the key stays a fixed-size hash.
    #
    # $sourcesFile above is javac's argument list and carries only NAMES; hashing it therefore proves
    # only that the same set of files exists. It was the whole of the staleness protection for
    # source CONTENT, and it protected nothing: the counter-example below changes a file's bytes
    # while leaving its name, its size in the name list, and (with a restored backup) its
    # timestamp untouched.
    $sourcesFingerprintFile = Join-Path $tmpDir "srchash-$module.txt"
    Set-Content -LiteralPath $sourcesFingerprintFile -Encoding ASCII -Value (
        ($sources | Sort-Object FullName | ForEach-Object {
            $_.Name + '=' + (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash
        }) -join ';')

    # The key is the CONCATENATION of its components' hashes, and the components are kept by name so
    # that a rebuild can print which one moved. Order is fixed and meaningful; changing it
    # invalidates every stamp once, which is harmless.
    #
    # $cacheKey is shared across modules and is already a long joined string, so it is reduced to a
    # single hash in a file written once per build rather than re-derived 29 times.
    $classpathFingerprintFile = Join-Path $tmpDir 'classpath.fingerprint'
    if (-not (Test-Path -LiteralPath $classpathFingerprintFile)) {
        Set-Content -LiteralPath $classpathFingerprintFile -Encoding ASCII -Value $cacheKey
    }

    $keyComponents = @(
        ('classpath=' + (Get-FileHash -LiteralPath $classpathFingerprintFile -Algorithm SHA256).Hash)
        ('script=' + $buildScriptHash)
        ('javac=' + $javacVersion)
        ('config=' + (Get-FileHash -LiteralPath $moduleCfgFile -Algorithm SHA256).Hash.Substring(0, 16))
        ('extras=' + (($moduleExtras | ForEach-Object { (Get-FileHash -LiteralPath $_ -Algorithm SHA256).Hash }) -join ','))
        ('srcnames=' + (Get-FileHash -LiteralPath $sourcesFile -Algorithm SHA256).Hash)
        ('srchash=' + (Get-FileHash -LiteralPath $sourcesFingerprintFile -Algorithm SHA256).Hash)
    )

    $moduleKey = ($keyComponents | ForEach-Object { ($_ -split '=', 2)[1] }) -join '|'

    # ---------------------------------------------------------------------------------------------
    # SKIP ONLY ON THE KEY. The timestamp comparison that used to stand here - `$newestClass -gt
    # $newestSource` - is GONE, and removing it is the fix for a defect that was DEMONSTRATED on
    # this file rather than theorised.
    #
    # COUNTER-EXAMPLE, run 2026-10-07. With every module freshly built, a line of nonsense was
    # appended to fabric-crash-report-info-v1's SystemReportMixin.java and the file's LastWriteTime
    # was set to 2000-01-01. The next build printed
    #
    #     fabric-crash-report-info-v1: up to date (6 classes)
    #
    # and exited 0, and the .class file was byte-identical to the one produced before the corruption.
    # The source did not compile and the build said it was up to date. ContractCheck could not have
    # caught it either: it runs against the PACKAGED JAR, which held the stale class - so the entire
    # verification chain reported green on code nobody had compiled.
    #
    # A timestamp can only ever be a PROXY for "the sources changed", and it fails whenever content
    # changes while the mtime does not move forward - which is exactly what Copy-Item restoring a
    # backup does, because it restores the ORIGINAL, older timestamp. Two independent workstreams
    # hit it; the second lost two builds to a selector its source no longer contained.
    #
    # The key is now the authoritative signal and it covers CONTENT: every source's hash, every
    # module-extra jar's hash, every class-path jar's hash, module.json, this script itself and the
    # javac version. A timestamp adds nothing to that. It is deliberately NOT kept as a
    # belt-and-braces pre-filter: a test that can only cause extra work is harmless, but a test that
    # is consulted for SKIPPING is precisely the one that lied, and keeping it would leave the next
    # reader unable to tell which signal is load-bearing.
    #
    # The timestamps are still computed and still PRINTED on rebuild. They are diagnostics now, not
    # a decision - which is the only role they were ever trustworthy in.
    # ---------------------------------------------------------------------------------------------
    if ($cachedKey -eq $moduleKey) {
        Write-Host ("  {0}: up to date by content key ({1} classes)" -f $module, $existingClasses.Count)
    } else {
        # -----------------------------------------------------------------------------------------
        # WHY this module is being recompiled, by name. The key is a hash of hashes, so without this
        # the answer to "why did everything just rebuild?" is a pair of 300-character strings nobody
        # can read. A stale build is invisible by construction; a rebuild that cannot say why is only
        # slightly better. Nothing here affects the decision - that was made above.
        # -----------------------------------------------------------------------------------------
        if ($cachedStamp.Count -eq 0) {
            Write-Host ("  {0}: rebuilding (no stamp yet)" -f $module)
        } else {
            $oldParts = @{}
            for ($i = 1; $i -lt $cachedStamp.Count; $i++) {
                $p = $cachedStamp[$i] -split '=', 2
                if ($p.Count -eq 2) { $oldParts[$p[0]] = $p[1] }
            }
            $moved = @()
            foreach ($c in $keyComponents) {
                $p = $c -split '=', 2
                if ($p.Count -ne 2) { continue }
                $prev = if ($oldParts.ContainsKey($p[0])) { $oldParts[$p[0]] } else { '(absent)' }
                if ($prev -ne $p[1]) { $moved += $p[0] }
            }
            if ($moved.Count -eq 0) {
                Write-Host ("  {0}: rebuilding (stamp predates the component format and will be rewritten)" -f $module)
            } else {
                Write-Host ("  {0}: rebuilding, moved: {1}" -f $module, ($moved -join ', '))
            }
        }

        # Diagnostics, NOT a decision. If a source's timestamp sits BEHIND the class files, that is
        # the exact signature of the defect this branch replaced - it used to be read as "nothing to
        # do" and it means "somebody restored a backup, or a copy preserved an older mtime".
        Write-Host ("      timestamps: newest source={0:yyyy-MM-dd HH:mm:ss}  newest class={1:yyyy-MM-dd HH:mm:ss}  ({2} sources, {3} classes)" -f `
            $newestSource, $newestClass, $sources.Count, $existingClasses.Count)

        # -----------------------------------------------------------------------------------------
        # THE STAMP IS DESTROYED BEFORE ANYTHING ELSE IS TOUCHED.
        #
        # This is not tidiness, it closes a hole in the content key that was found by refusing to
        # accept a green tree as an explanation for ten failures. The sequence that exposed it:
        #
        #   1. build succeeds              -> stamp written, classes present
        #   2. a source is corrupted       -> next build decides to rebuild, CLEARS the classes dir,
        #                                     javac fails, the script throws BEFORE writing a new stamp
        #   3. the source is restored      -> the content key now equals the stamp exactly (it is the
        #                                     same key the last SUCCESSFUL build wrote), so the build
        #                                     says "up to date by content key", SKIPS javac, and
        #                                     packages the EMPTY classes directory
        #   4. ContractCheck then fails ten assertions about a module whose source is perfect
        #
        # The key means "the inputs have not changed since the last successful compile". It does not
        # and cannot mean "the OUTPUT still exists", and step 2 destroyed the output without touching
        # the inputs. So the stamp is removed the moment a rebuild is decided: a build that does not
        # finish must never leave behind a claim that it did.
        #
        # Written BEFORE the classes directory is cleared, so a crash anywhere after this point -
        # including a kill, which no finally can catch - still forces the next build to recompile.
        # -----------------------------------------------------------------------------------------
        Remove-Item -LiteralPath $stampFile -Force -ErrorAction SilentlyContinue

        # The classes directory is cleared before javac, for the reason above: javac never deletes the
        # class file of a source that no longer exists, so an incremental compile would otherwise
        # package it.
        if (Test-Path -LiteralPath $classesDir) { Remove-Item -LiteralPath $classesDir -Recurse -Force }
        New-Item -ItemType Directory -Force -Path $classesDir | Out-Null

        $argFile = Join-Path $tmpDir "$module.javac.args"
        $lines = New-Object System.Collections.Generic.List[string]
        $lines.Add('-encoding')
        $lines.Add('UTF-8')
        $lines.Add('--release')
        $lines.Add((Get-ModuleRelease $module).ToString())
        $lines.Add('-Xlint:all')
        # NOT -Werror. The patched Minecraft classes carry annotations whose classes are only in
        # mergetool/annotations jars, and -Xlint:classfile reports those as warnings that would
        # otherwise turn a good build red for a reason that has nothing to do with this module.
        # The real diagnostics are errors and are not affected.
        $lines.Add('-classpath')
        # A module's declared dependencies come first, then the extra jars the module itself
        # declares, then the platform. Nothing else is reachable, so an undeclared dependency is a
        # compile error rather than a silent success that breaks when the order changes.
        $moduleCp = @()
        foreach ($dep in Get-ModuleDependencies $module) {
            $moduleCp += (Join-Path $binDir "$dep\classes")
        }
        # The compile-time class-tweaker overlay goes FIRST, ahead of the deployed Minecraft jar in
        # $platformClasspath below. javac resolves a class from the first class path entry that
        # defines it, so first is what makes the overlay an overlay; anywhere else and it would be
        # dead weight that silently changed nothing.
        if ($overlayJars.ContainsKey($module)) { $moduleCp += $overlayJars[$module] }
        # A DEPENDENCY'S overlay goes here too, and this was measured rather than reasoned about.
        # Gradle's moduleDependencies applies a depended-on module's access transformer transitively
        # at compile time; the class-path entry above did not, and only the module's own overlay was
        # added, so a module could see its dependency's CLASSES but not its dependency's INJECTIONS.
        # fabric-renderer-indigo is the case that exposed it: it calls BlockStateModel.emitQuads,
        # which does not exist on the deployed Minecraft interface and is injected onto it by
        # fabric-renderer-api-v1's classtweaker `transitive-inject-interface BlockStateModel
        # FabricBlockStateModel`. indigo's own classtweaker carries no such directive - upstream's
        # three lines are all commented out - so without this the module fails to compile with
        # `cannot find symbol: method emitQuads(...)`, which names the call site and not the missing
        # injection. Adding a dependency's overlay can only ADD declarations that the dependency's own
        # build already assumed every consumer had; the nine modules that depend on nothing that
        # declares one are unaffected, and the ordering rule above is preserved.
        foreach ($dep in Get-ModuleDependencies $module) {
            if ($overlayJars.ContainsKey($dep)) { $moduleCp += $overlayJars[$dep] }
        }
        $moduleCp += $moduleExtras
        $moduleCp += $platformClasspath
        $lines.Add(($moduleCp -join ';'))
        $lines.Add('-d')
        $lines.Add($classesDir)
        foreach ($s in Get-ModuleSourceDirs $module) {
            $lines.Add('-sourcepath')
            $lines.Add($s)
        }
        foreach ($s in $sources) { $lines.Add($s.FullName) }
        Write-ArgFile $argFile $lines

        Write-Host ("  {0}: javac {1} sources (release {2}, {3} module-declared jar(s))" -f $module, $sources.Count, (Get-ModuleRelease $module), $moduleExtras.Count)
        $code = Invoke-Javac $argFile
        if ($code -ne 0) { throw "javac failed for $module (exit $code)" }
        # Line 1 is the key; the rest are the components that produced it, so the next build can say
        # which input moved instead of making a human diff hashes by hand.
        Set-Content -LiteralPath $stampFile -Encoding ASCII -Value (@($moduleKey) + $keyComponents)
        $existingClasses = @(Get-ChildItem -LiteralPath $classesDir -Recurse -File -Filter *.class)
        Write-Host ("    -> {0} class files" -f $existingClasses.Count)
    }
}

# ------------------------------------------------------------------ package

Write-Section '3. package as Fabric mod jars'

<#
    Apache-2.0 section 4 requires that a recipient of the Work receive a copy of the Licence, and
    every one of the 31 upstream module jars this build stands in for carries one as
    LICENSE-<module-id>.

    MEASURED on 2026-10-08: 31 of 31 upstream jars carry it, and only 2 of the 32 jars this build
    then produced did. So 29 Apache-2.0 derivative works were being packaged without the licence
    they are distributed under. The two that had it were modules whose author happened to copy the
    file into src/main/resources, which makes this an inconsistency and not a policy - and a policy
    it is not, because the correct count is 32.

    It is handled HERE rather than by asking every module to carry its own copy, because a rule each
    new module must remember is a rule that gets forgotten exactly once and then is wrong silently.
    The content is IDENTICAL across every upstream module - verified by SHA-256 rather than assumed:
    the three sampled LICENSE-<id> files are 11,357 B each and hash to B40930BBCF80744C - so one
    copy is read once here and written into any stage that lacks one.

    NOT a licence decision: the licence is not chosen here, it is the one these modules are already
    derivative works under. This only makes the build honour it.
#>
$licenceText = $null
$licenceSource = $null
$fapiJarsDir = Join-Path (Split-Path $root -Parent) 'probe\analysis\fapi-jars'
foreach ($dir in @($fapiJarsDir, (Join-Path $root 'upstream'))) {
    if (-not (Test-Path -LiteralPath $dir)) { continue }

    foreach ($jar in (Get-ChildItem -LiteralPath $dir -File -Filter '*.jar')) {
        $listing = & $jarExe tf $jar.FullName 2>&1
        $entry = @($listing | Where-Object { "$_" -match '^LICENSE-fabric-.*' }) | Select-Object -First 1

        if (-not $entry) { continue }

        $scratch = Join-Path $tmpDir 'licence-scratch'
        if (Test-Path $scratch) { Remove-Item -LiteralPath $scratch -Recurse -Force }
        New-Item -ItemType Directory -Force -Path $scratch | Out-Null
        Push-Location $scratch
        try { & $jarExe xf $jar.FullName "$entry" 2>&1 | Out-Null } finally { Pop-Location }

        $extracted = Join-Path $scratch "$entry"

        if (Test-Path $extracted) {
            $licenceText = [System.IO.File]::ReadAllText($extracted)
            $licenceSource = "$($jar.Name)!$entry"
            break
        }
    }

    if ($licenceText) { break }
}

if (-not $licenceText) {
    throw ("Could not find any upstream LICENSE-fabric-* entry to carry into the packaged jars. Apache-2.0 section 4 requires a recipient to receive a copy of the licence, these modules are derivative works of Fabric API, and this build will not emit artefacts that do not carry it. Looked in: " + $fapiJarsDir + " and " + (Join-Path $root 'upstream'))
}
Write-Host ("  upstream licence text: {0:N0} chars from {1}" -f $licenceText.Length, $licenceSource)

foreach ($module in $modules) {
    $classesDir = Join-Path $binDir "$module\classes"
    $resources = Get-ModuleResources $module

    $stage = Join-Path $tmpDir "$module.pkg"
    if (Test-Path $stage) { Remove-Item -LiteralPath $stage -Recurse -Force }
    New-Item -ItemType Directory -Force -Path $stage | Out-Null

    # Conditional rather than unconditional: a data-only module has no classes directory at all, and
    # Copy-Item with a wildcard that matches nothing is an error - a module whose entire surface is data
    # must not be able to fail the build for having no classes to copy.
    if (Test-Path -LiteralPath $classesDir) {
        Copy-Item -Path (Join-Path $classesDir '*') -Destination $stage -Recurse -Force
    }
    if ($resources) {
        Copy-Item -Path (Join-Path $resources '*') -Destination $stage -Recurse -Force
    }

    # Apache-2.0 section 4: the recipient must receive a copy of the Licence. A module that ships its
    # own (two of them do, under src/main/resources) keeps it; every other one gets the upstream text
    # read once above. Named LICENSE-<module>, the same name upstream uses, so a diff against upstream
    # is meaningless in exactly one way fewer.
    $stageLicence = @(Get-ChildItem -LiteralPath $stage -Recurse -File -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -match '^(LICENSE|NOTICE)' })

    if ($stageLicence.Count -eq 0) {
        [System.IO.File]::WriteAllText((Join-Path $stage "LICENSE-$module"), $licenceText,
            (New-Object System.Text.UTF8Encoding($false)))
    }

    $metaFile = Join-Path $stage 'fabric.mod.json'
    if (-not (Test-Path $metaFile)) { throw "$module has no fabric.mod.json; a jar without one is not a Fabric mod and would never be discovered" }

    # Hard check, not a convention: platform/bootstrap's FabricModFileReader refuses to claim a jar
    # that carries META-INF/neoforge.mods.toml (it defers to FML's own reader), and a module that
    # silently stopped being promoted to the game layer would fail as "class not found" deep in
    # another mod's stack trace.
    $toml = Join-Path $stage 'META-INF\neoforge.mods.toml'
    if (Test-Path $toml) { throw "$module staged a META-INF/neoforge.mods.toml; that makes it an FML mod and bypasses the Fabric mod reader" }

    $jarPath = Join-Path $distDir "$module.jar"
    if (Test-Path $jarPath) { Remove-Item -LiteralPath $jarPath -Force }
    Push-Location $stage
    try {
        & $jarExe cf $jarPath .
        if ($LASTEXITCODE -ne 0) { throw "jar failed for $module" }
    } finally { Pop-Location }

    $moduleJars += $jarPath
    $size = (Get-Item -LiteralPath $jarPath).Length
    $hash = (Get-FileHash -LiteralPath $jarPath -Algorithm SHA256).Hash
    Write-Host ("  {0,-32} {1,8:N0} B  sha256={2}" -f "$module.jar", $size, $hash.Substring(0, 16))
}

# ------------------------------------------------------------------ test mod

Write-Section '3b. build the acceptance test mod'

<#
    The test mod is compiled against the module JARS, not against the module source trees, and
    against the host's shim for net.fabricmc.api.*. Compiling against the jars is the point: it
    makes the test mod exactly as capable as a third-party mod that has the two jars on its
    compile class path, and no more. If it compiled against sources it could accidentally use
    something that is in a package-private corner of the source tree and not in the published
    artefact - and then the acceptance test would pass for a mod nobody could build.
#>
$testmodSrc = Join-Path $root 'testmod\src\main\java'
if (Test-Path $testmodSrc) {
    $testmodClasses = Join-Path $binDir 'testmod\classes'
    New-Item -ItemType Directory -Force -Path $testmodClasses | Out-Null

    $testmodCompilerCp = @()
    $testmodCompilerCp += (Get-ChildItem -LiteralPath $distDir -File -Filter *.jar | ForEach-Object { $_.FullName })
    $testmodCompilerCp += $classpath

    $argFile = Join-Path $tmpDir 'testmod.javac.args'
    $lines = New-Object System.Collections.Generic.List[string]
    $lines.Add('-encoding')
    $lines.Add('UTF-8')
    $lines.Add('--release')
    $lines.Add('21')
    $lines.Add('-Xlint:all')
    $lines.Add('-classpath')
    $lines.Add(($testmodCompilerCp -join ';'))
    $lines.Add('-d')
    $lines.Add($testmodClasses)
    foreach ($s in Get-ChildItem -LiteralPath $testmodSrc -Recurse -File -Filter *.java) { $lines.Add($s.FullName) }
    Write-ArgFile $argFile $lines

    $code = Invoke-Javac $argFile
    if ($code -ne 0) { throw "javac failed for the acceptance test mod (exit $code)" }

    $stage = Join-Path $tmpDir 'testmod.pkg'
    if (Test-Path $stage) { Remove-Item -LiteralPath $stage -Recurse -Force }
    New-Item -ItemType Directory -Force -Path $stage | Out-Null
    Copy-Item -Path (Join-Path $testmodClasses '*') -Destination $stage -Recurse -Force
    Copy-Item -Path (Join-Path (Split-Path $testmodSrc -Parent) 'resources\*') -Destination $stage -Recurse -Force

    $testmodJar = Join-Path $distDir 'forbric-native-check-testmod.jar'
    if (Test-Path $testmodJar) { Remove-Item -LiteralPath $testmodJar -Force }
    Push-Location $stage
    try {
        & $jarExe cf $testmodJar .
        if ($LASTEXITCODE -ne 0) { throw "jar failed for the acceptance test mod" }
    } finally { Pop-Location }

    Write-Host ("  {0,-32} {1,8:N0} B  sha256={2}" -f 'forbric-native-check-testmod.jar',
            (Get-Item -LiteralPath $testmodJar).Length,
            (Get-FileHash -LiteralPath $testmodJar -Algorithm SHA256).Hash.Substring(0, 16))
} else {
    Write-Host "  (no testmod sources at $testmodSrc)"
}

# ------------------------------------------------------------------ no Mojang code in dist

Write-Section '3c. no Mojang or NeoForge code in any packaged jar'

<#
    A HARD CHECK, and it is compliance-shaped rather than correctness-shaped, so its reasoning is
    written down rather than implied.

    Minecraft is proprietary. This tree necessarily CONTAINS Mojang's own bytecode: the NeoForm
    pipeline puts it under platform/neoforge/build/moddev/artifacts, where
    minecraft-patched-26.2.0.88.jar, its -sources sibling and the -merged jar total about 105 MB.
    Those files are INPUTS. Nothing this build PACKAGES may contain any of their content, and until
    this check existed that was a convention held up by nothing: the packaging loop copies a
    module's classes directory and its resources directory into a staging folder and jars it, so a
    stray net/minecraft class in either would have been shipped silently and nobody would have been
    told.

    MEASURED on 2026-10-08 before this was written: all 32 jars then in bin/dist, 1,858,599 B
    together, contained ZERO entries under net/minecraft/, net/neoforged/ or com/mojang/. So this
    guard passes today - and that is exactly why it is worth having. A guard written after an
    incident is a post-mortem; a guard written before one costs twenty lines.

    It is deliberately NOT a licence decision and does not express one. Whether Forbric is
    distributed at all, under what licence, and to whom, is not this script's to settle and is
    recorded as an open question in FORBRIC-PLAN.md. What this settles is narrower and not in doubt:
    this build must not emit Mojang's code, or NeoForge's (LGPL) code, inside its own artefacts.
#>
$forbidden = @()
$unlicensed = @()
$packagedJars = @(Get-ChildItem -LiteralPath $distDir -File -Filter *.jar)
foreach ($jar in $packagedJars) {
    $entries = & $jarExe tf $jar.FullName 2>&1
    if ($LASTEXITCODE -ne 0) { throw "jar tf failed for $($jar.Name)" }

    $hasLicence = $false

    foreach ($entry in $entries) {
        if ("$entry" -match '^(net/minecraft|net/neoforged|com/mojang|assets/minecraft)/') {
            $forbidden += ("{0}!{1}" -f $jar.Name, $entry)
        }

        if ("$entry" -match '^(LICENSE|NOTICE)') { $hasLicence = $true }
    }

    # The acceptance test mod is deliberately NOT required to carry one: it is this project's own
    # code rather than a derivative of an upstream artefact, and Forbric itself carries no licence
    # yet - which is an OPEN QUESTION recorded in FORBRIC-PLAN.md and deliberately not settled here.
    # Requiring it of the test mod would turn a licensing decision this script must not make into a
    # build failure.
    if (-not $hasLicence -and $jar.Name -ne 'forbric-native-check-testmod.jar') {
        $unlicensed += $jar.Name
    }
}

if ($unlicensed.Count -gt 0) {
    Write-Host ("  {0} packaged module jar(s) carry no LICENSE or NOTICE:" -f $unlicensed.Count)
    $unlicensed | Select-Object -First 20 | ForEach-Object { Write-Host ("    " + $_) }
    $licenceFailure = "{0} packaged module jar(s) carry no LICENSE or NOTICE. Every one of the 31 upstream module jars these stand in for carries LICENSE-<module-id>, these modules are derivative works of Fabric API under Apache-2.0, and section 4 of that licence requires a recipient to receive a copy of it. The packaging step copies it in; this check is what proves that happened."
    throw ($licenceFailure -f $unlicensed.Count)
}

if ($forbidden.Count -gt 0) {
    Write-Host ("  {0} forbidden entr(ies) found in packaged jars:" -f $forbidden.Count)
    $forbidden | Select-Object -First 20 | ForEach-Object { Write-Host ("    " + $_) }
    $mojangMessage = "{0} packaged jar entr(ies) hold Mojang's or NeoForge's own code. Minecraft is proprietary and NeoForge is LGPL 2.1, so neither may be redistributed inside these artefacts. See the note above section 3c, and FORBRIC-PLAN.md for the open licensing question that this check deliberately does NOT answer."
    throw ($mojangMessage -f $forbidden.Count)
}

$cleanMessage = "  {0} packaged jar(s) carry no net/minecraft, net/neoforged, com/mojang or assets/minecraft entry - measured, not assumed"
Write-Host ($cleanMessage -f $packagedJars.Count)

# ------------------------------------------------------------------ verify

if ($SkipCheck) {
    Write-Host ''
    Write-Host 'contract check skipped (-SkipCheck)'
} else {
    Write-Section '4. contract check'

    $toolsDir = Join-Path $root 'tools'
    $toolsClasses = Join-Path $binDir 'tools-classes'
    New-Item -ItemType Directory -Force -Path $toolsClasses | Out-Null

    $toolSources = @(Get-ChildItem -LiteralPath $toolsDir -Recurse -File -Filter *.java)
    if ($toolSources.Count -eq 0) { throw "No harness sources under $toolsDir" }

    # Older .class files under tools-classes are removed first. They are not regenerated when a
    # source file stops declaring a class - an EMPTY .java compiles to nothing, javac exits 0, and
    # the previous run's ContractCheck.class is still there to be run. That happened during the
    # parallel-merge experiment and it reported CONTRACT-CHECK: PASS for a harness that had no
    # source at all, which is exactly the kind of green result this project treats as worthless.
    Get-ChildItem -LiteralPath $toolsClasses -Recurse -File -Filter *.class -ErrorAction SilentlyContinue |
        Remove-Item -Force

    $argFile = Join-Path $tmpDir 'tools.javac.args'
    $lines = New-Object System.Collections.Generic.List[string]
    $lines.Add('-encoding')
    $lines.Add('UTF-8')
    $lines.Add('--release')
    $lines.Add('21')
    $lines.Add('-classpath')
    # toolsExtra is here for exactly TWO source files, and for no other reason. (1)
    # tools\ClassTweakerOverlay.java rewrites class files and therefore links ASM. (2)
    # tools\ContractCheck.java's fabric-resource-loader-v1 section reads the shipped mixin class
    # files to detect the forbidden "@Unique instance field initialiser" shape, which is a fact about
    # the artefact and cannot be seen from a source tree. It is the same narrow list step 2a compiles
    # ClassTweakerOverlay with, so neither tool's build depends on the other. Nothing else under
    # tools\ may use it, and no module can: $toolsExtra is not part of $classpath.
    $lines.Add(((Get-ChildItem -LiteralPath $toolsDir -Recurse -File -Filter *.jar | ForEach-Object { $_.FullName }) + $toolsExtra + $classpath) -join ';')
    $lines.Add('-d')
    $lines.Add($toolsClasses)
    foreach ($s in $toolSources) { $lines.Add($s.FullName) }
    Write-ArgFile $argFile $lines

    $code = Invoke-Javac $argFile
    if ($code -ne 0) { throw "javac failed for the harness (exit $code)" }

    # And the entry point must actually exist now. Clearing the directory above means a missing
    # ContractCheck.class can no longer be masked by a stale one, so this is a real assertion.
    $harnessMain = Join-Path $toolsClasses 'dev\forbric\fabricapi\nativecheck\ContractCheck.class'
    if (-not (Test-Path -LiteralPath $harnessMain)) {
        throw "The harness compiled but produced no ContractCheck.class at $harnessMain; there would be nothing to run."
    }

    <#
        THE MODULE JARS ARE DELIBERATELY *NOT* ON THIS CLASS PATH, and that is a correction, not an
        omission.

        ContractCheck compares each module against its upstream jar by loading both through
        URLClassLoaders whose parent is ContractCheck's own loader. Java class loading is
        PARENT-FIRST: if the module jars are on this -cp, then `Class.forName(upstreamClassName,
        false, upstreamLoader)` finds OUR class in the parent and never reads the upstream jar at
        all - the upstream side of every comparison is our own code, and a check that compares us
        with ourselves passes no matter what we do.

        That was the state until the resource-conditions batch, and it was caught by the new
        dual-loader behaviour table: driving `ResourceConditionsImpl.onInitialize()` through the
        "upstream" loader threw "Duplicate resource condition registered with id fabric:true",
        because both sides were the same class and the same registry. See
        probe/evidence/NATIVE-FABRIC-API-MODULES-RESOURCE-CONDITIONS-2026-10-06.md.

        The module jars are still passed, but only as `--modules`, so ContractCheck builds its own
        loaders over them - which is the only way the upstream side can be upstream. The platform
        jars stay, because the harness's own code resolves Minecraft and NeoForge types.
    #>
    $harnessCp = @($toolsClasses)
    $harnessCp += $classpath
    $harnessCp += $harnessOnly

    <#
        The upstream module jars the contract check verifies against, as a `;`-separated list of
        DIRECTORIES so that a module can be verified against an upstream jar that had to be
        extracted somewhere other than probe/analysis/fapi-jars.

        Two directories, and the reason is ownership rather than tidiness: probe/analysis belongs to
        the analysis workstream and is read-only for this one, so the jars this project extracts
        from the deployed bundle itself live under platform/fabric-api-native/upstream. The first
        directory keeps the three modules that were already recorded there working unchanged.
    #>
    $upstreamDir = (Join-Path $repo 'probe\analysis\fapi-jars') + ';' + (Join-Path $root 'upstream')
    if (-not (Test-Path (Join-Path $repo 'probe\analysis\fapi-jars'))) {
        throw "Missing the upstream module jars at probe\analysis\fapi-jars; the contract check cannot run without the artefact it verifies against."
    }
    if (-not (Test-Path (Join-Path $root 'upstream'))) {
        throw "Missing $root\upstream, which holds the upstream module jars this project extracted from the deployed bundle."
    }

    # Only the API modules go to the contract check. The test mod deliberately is NOT checked:
    # its job is to be an ordinary mod, and giving it a contract of its own would make it part of
    # what it is supposed to test.
    $distJarFiles = @(Get-ChildItem -LiteralPath $distDir -File -Filter *.jar |
        Where-Object { $_.Name -ne 'forbric-native-check-testmod.jar' })
    $distJars = ($distJarFiles | ForEach-Object { $_.FullName }) -join ';'

    <#
        The class-tweaker overlays, as `module-id=path` pairs. They are NOT put on the harness class
        path for the same reason the module jars are not: class loading is parent-first, and the
        deployed patched Minecraft jar is already there. ContractCheck receives them separately and
        builds a child-first loader over them for the OURS side only, so a module's transformed
        Minecraft still wins for the classes its tweaker rewrites while the upstream side keeps
        seeing the deployed, untransformed one.

        A module that declares classTweakerCompile but whose overlay is missing MUST fail here.
        Without the overlay the module is loaded in a class space it was never compiled for, and
        fabric-recipe-api-v1 demonstrates the consequence (measured 2026-10-23):
        `IncompatibleClassChangeError: class ...CustomIngredientImpl cannot inherit from final class
        ...Ingredient`. Failing by name is the only outcome that cannot be mistaken for a pass.
    #>
    $overlaySpecs = New-Object System.Collections.Generic.List[string]
    foreach ($jar in $distJarFiles) {
        $moduleId = $jar.BaseName
        # A stale jar can outlive its module directory (a module moved back to staging keeps its old
        # jar in bin\dist). It has no module.json, so it cannot declare classTweakerCompile and there
        # is no declaration to enforce here; failing the build on it would make a leftover artefact
        # look like a loader defect. ContractCheck still sees the jar and fails on its own if it is
        # inconsistent with the ledger.
        if (-not (Test-Path -LiteralPath (Join-Path $root "modules\$moduleId\module.json"))) {
            continue
        }
        if (Get-ModuleClassTweakerOverlay $moduleId) {
            $overlayJar = Join-Path $binDir "$moduleId\compile-overlay.jar"
            if (-not (Test-Path -LiteralPath $overlayJar)) {
                throw "Module $moduleId declares classTweakerCompile, but $overlayJar is missing. ContractCheck would load this module against the DEPLOYED Minecraft instead of the class space it was compiled against, and a class that inherits a widened type would fail with IncompatibleClassChangeError. Rebuild: step 2a derives this overlay from the module's own .classtweaker on every build."
            }
            $overlaySpecs.Add("$moduleId=$overlayJar")
        }
    }

    # Same reason as Invoke-Javac: this JVM writes its own diagnostics to stderr (SLF4J does, for one,
    # whenever a service provider cannot be instantiated), and under 'Stop' PowerShell turns any such
    # line into a terminating NativeCommandError before the exit code is read - which reported the
    # contract check as "exit code: 1" while ContractCheck had actually not been allowed to finish.
    # The verdict is the exit code, and that is still enforced on the next line.
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'

    try {
        & $java '-Dstdout.encoding=UTF-8' '-Dfile.encoding=UTF-8' -cp ($harnessCp -join ';') `
            dev.forbric.fabricapi.nativecheck.ContractCheck `
            '--ledger' (Join-Path $root 'api-surface.txt') `
            '--upstream' $upstreamDir `
            '--platform' ($classpath -join ';') `
            '--modules' $distJars `
            '--overlays' ($overlaySpecs -join ';') 2>&1 | ForEach-Object { Write-Host $_ }
    } finally {
        $ErrorActionPreference = $previous
    }

    $code = $LASTEXITCODE
    if ($code -ne 0) { throw "ContractCheck failed (exit $code)" }
}

# ------------------------------------------------------------------ done

Write-Section 'done'
Write-Host ("dist: {0}" -f $distDir)
Get-ChildItem -LiteralPath $distDir -File | ForEach-Object { Write-Host ("  {0}" -f $_.Name) }

