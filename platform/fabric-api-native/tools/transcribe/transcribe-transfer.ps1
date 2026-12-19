# Transcribe the decompiled upstream fabric-transfer-api-v1 sources into the native module,
# applying ONLY the adaptations that are forced by Forbric not patching Minecraft.
# ASCII-only. Uses .NET IO with an explicit UTF-8 encoding, never PowerShell string round-trips.
$ErrorActionPreference = 'Stop'

$srcRoot = 'E:\forbric\platform\fabric-api-native\bin\tmp\xfer-src'
$dstRoot = 'E:\forbric\platform\fabric-api-native\modules\fabric-transfer-api-v1\src\main\java'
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
    # Normalise to LF so the literal blocks below are exact regardless of how this script was saved.
    $t = $t.Replace("`r`n", "`n")
    $before = $t

    # ---- 1. annotations that are compile-time only and not part of the compared contract ----
    $t = [regex]::Replace($t, '(?m)^import org\.jspecify\.annotations\.[^;]+;\r?\n', '')
    $t = [regex]::Replace($t, '(?m)^import org\.jetbrains\.annotations\.[^;]+;\r?\n', '')
    $t = [regex]::Replace($t, '(?m)^@NonExtendable\r?\n', '')
    $t = $t.Replace('@NonExtendable ', '')
    $t = [regex]::Replace($t, '@Nullable\s*', '')
    $t = [regex]::Replace($t, '@OverrideOnly\s*', '')
    $t = [regex]::Replace($t, '@UnmodifiableView\s*', '')

    # ---- 2. the mixin package does not exist here; every remaining reference is adapted below ----
    $t = [regex]::Replace($t, '(?m)^import net\.fabricmc\.fabric\.mixin\.transfer\.[^;]+;\r?\n', '')

    switch -Regex ($rel) {

        'api\\transfer\\v1\\fluid\\FluidStorage\.java$' {
            # BucketItem.content is a public final field and BucketItem.getContent() a public method
            # in deployed 26.2, so upstream's @Accessor mixin is unnecessary. Measured with javap.
            $t = $t.Replace('Fluid bucketFluid = ((BucketItemAccessor)bucketItem).fabric_getContent();',
                            'Fluid bucketFluid = bucketItem.getContent();')
        }

        'api\\transfer\\v1\\item\\ItemStorage\.java$' {
            # CompoundContainer.container1/container2 are private in deployed 26.2 and NeoForge does not
            # un-private them. MEASURED: neither ChestBlockEntity nor CompoundContainer implements
            # WorldlyContainer, so ContainerStorage.of(half, direction) is the unsided wrapper for both
            # halves and upstream's CombinedSlottedStorage is exactly a concatenation in container1,
            # container2 order -- which is exactly the order CompoundContainer.getItem(slot) uses.
            # Wrapping the CompoundContainer itself is therefore slot-for-slot identical.
            $old = (@(
                '               containerToWrap = ChestBlock.getContainer(chestBlock, state, level, pos, true);',
                '               if (containerToWrap instanceof CompoundContainerAccessor accessor) {',
                '                  SlottedStorage<ItemVariant> first = ContainerStorage.of(accessor.fabric_getContainer1(), direction);',
                '                  SlottedStorage<ItemVariant> second = ContainerStorage.of(accessor.fabric_getContainer2(), direction);',
                '                  return new CombinedSlottedStorage<>(List.of(first, second));',
                '               }'
            ) -join "`n")
            $new = (@(
                '               // Upstream splits a double chest through an @Accessor mixin into container1/container2 and',
                '               // returns a CombinedSlottedStorage of the two. CompoundContainer''s fields are private in',
                '               // deployed 26.2, but the split is not observable: neither ChestBlockEntity nor',
                '               // CompoundContainer implements WorldlyContainer (measured), so ContainerStorage.of(half,',
                '               // direction) takes the unsided branch for both halves, and CompoundContainer.getItem(slot)',
                '               // already concatenates container1 then container2 -- the same order CombinedSlottedStorage',
                '               // would produce. This wrapper is therefore slot-for-slot identical to upstream''s.',
                '               containerToWrap = ChestBlock.getContainer(chestBlock, state, level, pos, true);'
            ) -join "`n")
            if (-not $t.Contains($old)) { throw "ItemStorage.java: the chest block did not match; refusing to guess" }
            $t = $t.Replace($old, $new)
        }

        'impl\\transfer\\VariantCodecs\.java$' {
            # ItemStack.validateComponents(DataComponentMap) is private static. ItemStack.validateStrict
            # is public and calls exactly that on the stack's own component map, adding only a stack-count
            # check. toStack(1) has count 1, and getMaxStackSize() >= 1 always, so the count check cannot
            # fire: validateStrict(variant.toStack(1)) is exactly upstream's expression.
            $t = $t.Replace(
                'return ItemStackAccessor.validateComponents(PatchedDataComponentMap.fromPatch(variant.getItem().components(), variant.getComponentsPatch()))',
                'return ItemStack.validateStrict(variant.toStack(1))')
            if (-not $t.Contains('ItemStack.validateStrict')) { throw 'VariantCodecs.java: the validateComponents call did not match' }
            $t = [regex]::Replace($t, '(?m)^import net\.minecraft\.core\.component\.PatchedDataComponentMap;\r?\n', '')
            $t = $t.Replace('import net.minecraft.core.component.DataComponentPatch;',
                            "import net.minecraft.core.component.DataComponentPatch;`r`nimport net.minecraft.world.item.ItemStack;")
        }

        'impl\\transfer\\fluid\\EmptyBucketStorage\.java$' {
            $t = $t.Replace(
                'if (fullBucket instanceof BucketItemAccessor accessor && resource.isOf(accessor.fabric_getContent()) && maxAmount >= 81000L) {',
                'if (fullBucket instanceof BucketItem bucketItem && resource.isOf(bucketItem.getContent()) && maxAmount >= 81000L) {')
            if (-not $t.Contains('instanceof BucketItem bucketItem')) { throw 'EmptyBucketStorage.java: the bucket check did not match' }
            $t = $t.Replace('import net.minecraft.world.item.Item;',
                            "import net.minecraft.world.item.BucketItem;`r`nimport net.minecraft.world.item.Item;")
        }

        'impl\\transfer\\item\\ItemVariantImpl\.java$' {
            # Upstream's ItemMixin caches one componentless variant per Item. That is an allocation
            # optimisation only: equals/hashCode below are value-based, and isOf(Object) compares the
            # Item by identity either way. Without the mixin we simply construct.
            $t = $t.Replace('return !components.isEmpty() && item != Items.AIR ? new ItemVariantImpl(item, components) : ((ItemVariantCache)item).fabric_getCachedItemVariant();',
                            'return new ItemVariantImpl(item, components);')
            if (-not $t.Contains('return new ItemVariantImpl(item, components);')) { throw 'ItemVariantImpl.java: the of() expression did not match' }
        }

        'impl\\transfer\\fluid\\FluidVariantImpl\.java$' {
            $old = (@(
                '      return !components.isEmpty() && fluid != Fluids.EMPTY',
                '         ? new FluidVariantImpl(fluid, components)',
                '         : ((FluidVariantCache)fluid).fabric_getCachedFluidVariant();'
            ) -join "`n")
            if (-not $t.Contains($old)) { throw 'FluidVariantImpl.java: the of() expression did not match' }
            $t = $t.Replace($old, '      return new FluidVariantImpl(fluid, components);')
        }

        'api\\transfer\\v1\\storage\\Storage\.java$' {
            # Upstream's real source carries the unchecked cast the decompiler dropped; `Storage.class`
            # is Class<Storage> and cannot convert to Class<Storage<T>> without it.
            $old = (@(
                '   static <T> Class<Storage<T>> asClass() {',
                '      return Storage.class;',
                '   }'
            ) -join "`n")
            $new = (@(
                '   @SuppressWarnings("unchecked")',
                '   static <T> Class<Storage<T>> asClass() {',
                '      return (Class<Storage<T>>) (Class<?>) Storage.class;',
                '   }'
            ) -join "`n")
            if (-not $t.Contains($old)) { throw 'Storage.java: asClass() did not match' }
            $t = $t.Replace($old, $new)
        }

        'impl\\transfer\\TransferApiImpl\.java$' {
            # DataComponentPatch.entrySet() gives DataComponentType<?>/Optional<?> as two INDEPENDENT
            # captures, which DataComponentPatch.Builder.set(DataComponentType<T>, T) cannot unify.
            # Upstream's real source erases one of them; the decompiler lost that. Raw-typing the key
            # is what the JDK's own capture would have done.
            $old = '            builder.set(entry.getKey(), entry.getValue().get());'
            $new = '            builder.set((DataComponentType) entry.getKey(), entry.getValue().get());'
            if (-not $t.Contains($old)) { throw 'TransferApiImpl.java: writeChangesTo set() did not match' }
            $t = $t.Replace($old, $new)
        }

        'api\\transfer\\v1\\fluid\\FluidVariantAttributes\.java$' {
            # The fill-sound divergence is reported the first time a MOD registers a handler. Our own
            # two registrations happen in this class's static initialiser, before NativeBootstrap arms
            # the reporter, so they cannot produce a false report.
            $old = (@(
                '   public static void register(Fluid fluid, FluidVariantAttributeHandler handler) {',
                '      if (HANDLERS.putIfAbsent(fluid, handler) != null) {',
                '         throw new IllegalArgumentException("Duplicate handler registration for fluid " + fluid);',
                '      }',
                '   }'
            ) -join "`n")
            $new = (@(
                '   public static void register(Fluid fluid, FluidVariantAttributeHandler handler) {',
                '      if (HANDLERS.putIfAbsent(fluid, handler) != null) {',
                '         throw new IllegalArgumentException("Duplicate handler registration for fluid " + fluid);',
                '      }',
                '',
                '      // Upstream injects this handler''s fill sound into Fluid.getPickupSound with a mixin.',
                '      // There is no public hook at that point here, so a handler registered by a mod affects',
                '      // getFillSound(...) below and NOT the sound a bucket makes. Reported once, by name.',
                '      TransferDivergences.fluidAttributeHandlerRegistered(fluid);',
                '   }'
            ) -join "`n")
            if (-not $t.Contains($old)) { throw 'FluidVariantAttributes.java: register() did not match' }
            $t = $t.Replace($old, $new)
            $t = $t.Replace('import net.fabricmc.fabric.impl.transfer.TransferApiImpl;',
                            "import net.fabricmc.fabric.impl.transfer.TransferApiImpl;`nimport net.fabricmc.fabric.impl.transfer.TransferDivergences;")
        }

        'impl\\transfer\\item\\ContainerStorageImpl\.java$' {
            # Reported the first time a container class upstream mixed into is wrapped: that is the
            # moment the missing SpecialLogicContainer interface becomes observable.
            $old = (@(
                '   public static ContainerStorage of(Container inventory, Direction direction) {',
                '      ContainerStorageImpl storage = WRAPPERS.computeIfAbsent('
            ) -join "`n")
            $new = (@(
                '   public static ContainerStorage of(Container inventory, Direction direction) {',
                '      TransferDivergences.containerWrapped(inventory);',
                '      ContainerStorageImpl storage = WRAPPERS.computeIfAbsent('
            ) -join "`n")
            if (-not $t.Contains($old)) { throw 'ContainerStorageImpl.java: of() did not match' }
            $t = $t.Replace($old, $new)
            $t = $t.Replace('import net.fabricmc.fabric.impl.transfer.DebugMessages;',
                            "import net.fabricmc.fabric.impl.transfer.DebugMessages;`nimport net.fabricmc.fabric.impl.transfer.TransferDivergences;")
        }

        'impl\\transfer\\item\\BundleContentsStorage\.java$' {
            # BundleContents.getWeight(ItemInstance) is private static. It is re-derived, exactly, in
            # BundleWeight from the deployed source of net.minecraft.world.item.component.BundleContents.
            $t = $t.Replace('BundleContentsAccessor.getWeight(this.getStack())', 'BundleWeight.getWeight(this.getStack())')
            if (-not $t.Contains('BundleWeight.getWeight')) { throw 'BundleContentsStorage.java: the weight call did not match' }
        }

        'impl\\transfer\\item\\ItemContainerContentsStorage\.java$' {
            # ItemContainerContents.items is private; getSlots()/getStackInSlot(int) are public and are
            # exactly items.size() / createStackFromSlot(index) == items.get(index).map(create).orElse(EMPTY).
            $old = (@(
                '         List<Optional<ItemStackTemplate>> stacks = ItemContainerContentsStorage.this.containerAccessor().fabric_getItems();',
                '         return stacks.size() <= this.slot ? ItemStack.EMPTY : stacks.get(this.slot).<ItemStack>map(ItemStackTemplate::create).orElse(ItemStack.EMPTY);'
            ) -join "`n")
            $new = (@(
                '         // ItemContainerContents.items is private; getSlots()/getStackInSlot(int) are public and are',
                '         // exactly items.size() and items.get(index).map(ItemStackTemplate::create).orElse(EMPTY).',
                '         ItemContainerContents contents = ItemContainerContentsStorage.this.container();',
                '         return contents.getSlots() <= this.slot ? ItemStack.EMPTY : contents.getStackInSlot(this.slot);'
            ) -join "`n")
            if (-not $t.Contains($old)) { throw 'ItemContainerContentsStorage.java: getStack() did not match' }
            $t = $t.Replace($old, $new)
            $t = [regex]::Replace($t, '(?ms)   ItemContainerContentsAccessor containerAccessor\(\) \{.*?\n   \}\n', '')
            if ($t.Contains('containerAccessor')) { throw 'ItemContainerContentsStorage.java: containerAccessor() survived' }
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

# Hand-written files (the ones no decompiler produced) are staged separately so that re-running this
# script cannot destroy them.
$hw = 'E:\forbric\platform\fabric-api-native\bin\tmp\xfer-handwritten'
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
