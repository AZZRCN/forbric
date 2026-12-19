package net.fabricmc.fabric.impl.loot;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Records, once per JVM, the two strings the loot source-map guard compares.
 *
 * <h2>Why this exists</h2>
 * {@code SimpleJsonResourceReloadListenerMixin} only fills {@code LootUtil.SOURCES} when
 * {@code FileToIdConverter.prefix()} equals {@code LootDataType.TABLE.registryKey().identifier().getPath()}.
 * If those two ever disagree - for instance if the registry path were {@code loot_table} while the
 * directory prefix were {@code loot_tables} - the map stays empty, every table is classified as
 * {@code DATA_PACK}, and <b>nothing fails</b>: {@code LootTableEvents.MODIFY} still fires, just with a
 * wrong {@code LootTableSource}. That is the silent class of failure this project does not accept, so the
 * pair is printed once and can be read out of the run log.
 *
 * <p>This is observation only. It stores two strings and prints one line the first time the vanilla
 * listener scans a directory; it does not influence the guard, the source map, or the event.
 */
public final class LootPrefixProbe {

	private static final AtomicBoolean REPORTED = new AtomicBoolean();
	private static volatile String converterPrefix;
	private static volatile String registryPath;

	private LootPrefixProbe() {
	}

	public static void record(String prefix, String lootRegistryPath) {
		converterPrefix = prefix;
		registryPath = lootRegistryPath;

		if (REPORTED.compareAndSet(false, true)) {
			System.out.println("[Forbric] LOOT-PREFIX-PROBE converterPrefix=" + prefix + " registryPath="
					+ lootRegistryPath + " equal=" + prefix.equals(lootRegistryPath)
					+ " (equal=false means LootTableSource is silently always DATA_PACK)");
		}
	}

	public static String converterPrefix() {
		return converterPrefix;
	}

	public static String registryPath() {
		return registryPath;
	}
}
