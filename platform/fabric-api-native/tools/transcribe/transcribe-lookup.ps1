# Transcribe the decompiled upstream fabric-api-lookup-api-v1 sources into the native module,
# applying ONLY the adaptations forced by Forbric not patching Minecraft.
# ASCII-only. .NET IO with explicit UTF-8; no PowerShell string round-trips.
$ErrorActionPreference = 'Stop'

$srcRoot = 'E:\forbric\platform\fabric-api-native\bin\tmp\lookup-src'
$dstRoot = 'E:\forbric\platform\fabric-api-native\modules\fabric-api-lookup-api-v1\src\main\java'
$utf8 = New-Object System.Text.UTF8Encoding($false)

if (Test-Path $dstRoot) { Remove-Item -LiteralPath $dstRoot -Recurse -Force }
New-Item -ItemType Directory -Force -Path $dstRoot | Out-Null

$files = @(Get-ChildItem -LiteralPath $srcRoot -Recurse -File -Filter *.java |
    Where-Object { $_.FullName -notmatch '\\mixin\\' -and $_.Name -ne 'package-info.java' })

$written = 0
$report = New-Object System.Collections.Generic.List[string]

foreach ($f in $files) {
    $rel = $f.FullName.Substring($srcRoot.Length + 1)
    $t = [System.IO.File]::ReadAllText($f.FullName, [System.Text.Encoding]::UTF8)
    $t = $t.Replace("`r`n", "`n")
    $before = $t

    $t = [regex]::Replace($t, '(?m)^import org\.jspecify\.annotations\.[^;]+;\r?\n', '')
    $t = [regex]::Replace($t, '(?m)^import org\.jetbrains\.annotations\.[^;]+;\r?\n', '')
    $t = [regex]::Replace($t, '(?m)^@NonExtendable\r?\n', '')
    $t = $t.Replace('@NonExtendable ', '')
    $t = [regex]::Replace($t, '@Nullable\s*', '')

    switch -Regex ($rel) {

        'impl\\lookup\\block\\BlockApiLookupImpl\.java$' {
            # BlockEntityType.validBlocks is private, but NeoForge PATCHES a public accessor onto the
            # class: `public Set<Block> getValidBlocks() { return Collections.unmodifiableSet(this.validBlocks); }`
            # (deployed patched source net/minecraft/world/level/block/entity/BlockEntityType.java:50-52).
            # That is exactly what upstream's @Accessor reads, so the mixin is unnecessary and the
            # reproduction is exact.
            if (-not $t.Contains('((BlockEntityTypeAccessor)blockEntityType).getBlocks()')) { throw 'BlockApiLookupImpl.java: the accessor call did not match' }
            $t = $t.Replace('((BlockEntityTypeAccessor)blockEntityType).getBlocks()', 'blockEntityType.getValidBlocks()')
            $t = [regex]::Replace($t, '(?m)^import net\.fabricmc\.fabric\.mixin\.lookup\.BlockEntityTypeAccessor;\r?\n', '')
        }

        'impl\\lookup\\block\\BlockApiCacheImpl\.java$' {
            # Upstream registers each cache with the level through a ServerLevelCache mixin and
            # invalidates it from ServerBlockEntityEvents.BLOCK_ENTITY_LOAD/UNLOAD. NeoForge posts no
            # per-block-entity load or unload event (measured: the whole event tree contains no such
            # event), and fabric-lifecycle-events-v1 REFUSES all four ServerBlockEntityEvents by name.
            # There is therefore nothing to register with and nothing that could call invalidate().
            # The fix is not an approximation: getBlockEntity() re-reads the level on every access and
            # refreshes the memoised instance, so the cache can never return a block entity the level
            # no longer has. See the comment written into the file.
            $old = '      ((ServerLevelCache)level).fabric_registerCache(pos, this);'
            $new = (@(
                '      // Upstream registers this cache with the level through a ServerLevelCache mixin, so that',
                '      // the level''s block-entity load/unload events can invalidate it. NeoForge posts no',
                '      // per-block-entity load or unload event, and fabric-lifecycle-events-v1 refuses all four',
                '      // ServerBlockEntityEvents by name, so there is nothing to register with and nothing that',
                '      // could call invalidate(). getBlockEntity() below therefore re-reads the level itself,',
                '      // which is what makes this cache correct without those events. Only the memoisation of',
                '      // the resolved provider survives; the block-entity fetch does not.'
            ) -join "`n")
            if (-not $t.Contains($old)) { throw 'BlockApiCacheImpl.java: the cache registration did not match' }
            $t = $t.Replace($old, $new)
            $t = [regex]::Replace($t, '(?m)^import net\.fabricmc\.fabric\.impl\.lookup\.block\.ServerLevelCache;\r?\n', '')

            $oldBe = (@(
                '   public BlockEntity getBlockEntity() {',
                '      if (!this.blockEntityCacheValid) {',
                '         this.cachedBlockEntity = this.level.getBlockEntity(this.pos);',
                '         this.blockEntityCacheValid = true;',
                '      }',
                '',
                '      return this.cachedBlockEntity;',
                '   }'
            ) -join "`n")
            $newBe = (@(
                '   public BlockEntity getBlockEntity() {',
                '      // Read the level EVERY time, then refresh the memoised instance when it changed.',
                '      // Upstream reads the level only when its blockEntityCacheValid flag is clear, and clears',
                '      // that flag from ServerBlockEntityEvents.BLOCK_ENTITY_LOAD/UNLOAD. Those four events are',
                '      // refused by name in fabric-lifecycle-events-v1 because NeoForge posts no per-block-entity',
                '      // load or unload event, so this cache must not trust a flag nothing can clear. The cost is',
                '      // one level lookup per access; the benefit is that a stale block entity - which upstream',
                '      // cannot return and this implementation must not either - is impossible by construction.',
                '      BlockEntity current = this.level.getBlockEntity(this.pos);',
                '',
                '      if (this.blockEntityCacheValid && current != this.cachedBlockEntity) {',
                '         // The level now holds a different block entity at this position: drop everything the',
                '         // old one produced, exactly as invalidate() would have.',
                '         this.lastState = null;',
                '         this.cachedProvider = null;',
                '      }',
                '',
                '      this.cachedBlockEntity = current;',
                '      this.blockEntityCacheValid = true;',
                '      return current;',
                '   }'
            ) -join "`n")
            if (-not $t.Contains($oldBe)) { throw 'BlockApiCacheImpl.java: getBlockEntity() did not match' }
            $t = $t.Replace($oldBe, $newBe)

            $oldStatic = (@(
                '   static {',
                '      ServerBlockEntityEvents.BLOCK_ENTITY_LOAD',
                '         .register((Load)(blockEntity, level) -> ((ServerLevelCache)level).fabric_invalidateCache(blockEntity.getBlockPos()));',
                '      ServerBlockEntityEvents.BLOCK_ENTITY_UNLOAD',
                '         .register((Unload)(blockEntity, level) -> ((ServerLevelCache)level).fabric_invalidateCache(blockEntity.getBlockPos()));',
                '   }'
            ) -join "`n")
            $newStatic = (@(
                '   // Upstream has a static initialiser here that registers the two ServerBlockEntityEvents',
                '   // invalidators. It is deliberately absent: registering either of those events THROWS in',
                '   // fabric-lifecycle-events-v1 (they are refused by name because NeoForge has no',
                '   // block-entity load or unload event), so reproducing the block would make merely touching',
                '   // this class a hard failure. The invalidation it performed is replaced by the re-reading',
                '   // getBlockEntity() above, which is strictly stronger: it cannot return a stale entity.'
            ) -join "`n")
            if (-not $t.Contains($oldStatic)) { throw 'BlockApiCacheImpl.java: the static invalidation block did not match' }
            $t = $t.Replace($oldStatic, $newStatic)
            $t = [regex]::Replace($t, '(?m)^import net\.fabricmc\.fabric\.api\.event\.lifecycle\.v1\.ServerBlockEntityEvents;\r?\n', '')
            $t = [regex]::Replace($t, '(?m)^import net\.fabricmc\.fabric\.api\.event\.lifecycle\.v1\.ServerBlockEntityEvents\.(Load|Unload);\r?\n', '')
        }

        'impl\\lookup\\block\\ServerLevelCache\.java$' {
            # Kept because upstream publishes it in impl and a mod may reference it, but no host object
            # can implement it here. Recorded as a published-but-never-mixed-in divergence.
            $t = [regex]::Replace($t, '(?m)^public interface ServerLevelCache \{',
                '// NOTE (Forbric): upstream''s ServerLevelMixin makes net.minecraft.server.level.ServerLevel implement' + "`n" +
                '// this interface. Forbric does not patch Minecraft, so NO host object implements it: an' + "`n" +
                '// instanceof test is false and a cast throws ClassCastException - loudly and early, the same' + "`n" +
                '// treatment EntityLoadData gets in fabric-lifecycle-events-v1 and' + "`n" +
                '// FabricServerConfigurationPacketListenerImpl in fabric-networking-api-v1. It is kept because' + "`n" +
                '// upstream publishes it in net.fabricmc.fabric.impl.lookup.block and a mod may reference the' + "`n" +
                '// type; it is not kept as a working seam.' + "`n" +
                'public interface ServerLevelCache {')
        }
    }

    $dst = Join-Path $dstRoot $rel
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $dst) | Out-Null
    [System.IO.File]::WriteAllText($dst, $t, $utf8)
    $written++
    if ($before -ne $t) { $report.Add($rel) }
}

Write-Host "transcribed $written files"
Write-Host "adapted $($report.Count) files:"
$report | Sort-Object | ForEach-Object { Write-Host "  $_" }

$hw = 'E:\forbric\platform\fabric-api-native\bin\tmp\lookup-handwritten'
$hwCount = 0
if (Test-Path $hw) {
    foreach ($f in @(Get-ChildItem -LiteralPath $hw -Recurse -File)) {
        $rel = $f.FullName.Substring($hw.Length + 1)
        $dst = Join-Path $dstRoot $rel
        New-Item -ItemType Directory -Force -Path (Split-Path -Parent $dst) | Out-Null
        [System.IO.File]::WriteAllText($dst, [System.IO.File]::ReadAllText($f.FullName, [System.Text.Encoding]::UTF8), $utf8)
        $hwCount++
    }
}
Write-Host "hand-written files copied: $hwCount"
