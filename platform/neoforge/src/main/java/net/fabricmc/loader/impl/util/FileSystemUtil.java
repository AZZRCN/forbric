package net.fabricmc.loader.impl.util;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystemAlreadyExistsException;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.zip.ZipError;

/**
 * Forbric's port of Fabric Loader's {@code FileSystemUtil}.
 *
 * <p>This is a plain NIO zip-filesystem helper. It carries <b>no loader state</b>: it opens or
 * reuses a ZIP {@link FileSystem} and hands out a closeable delegate.
 *
 * <h2>Upstream signatures mirrored exactly</h2>
 *
 * <ul>
 *   <li>{@code getJarFileSystem(Path, boolean) : FileSystemUtil$FileSystemDelegate}</li>
 *   <li>{@code getJarFileSystem(URI, boolean) : FileSystemUtil$FileSystemDelegate}</li>
 *   <li>{@code FileSystemDelegate.get() : FileSystem}</li>
 *   <li>{@code FileSystemDelegate.close() : void}</li>
 *   <li>{@code FileSystemDelegate(FileSystem, boolean)}</li>
 * </ul>
 *
 * <h2>Semantics implemented</h2>
 *
 * <p>Upstream resolves the {@code jar:} URI with {@link FileSystems#getFileSystem(URI)} first and
 * only calls {@link FileSystems#newFileSystem(URI, Map)} when no filesystem is registered. The
 * {@code create} flag is the ZIP provider's "create a new archive if the file does not exist"
 * option; for an archive that already exists, both values open it.
 *
 * <p>Upstream then wraps the filesystem in a delegate whose {@code owner} flag records whether
 * <i>that call</i> created the filesystem: only the owner's {@code close()} closes it. Forbric
 * keeps that rule (a filesystem found through {@code getFileSystem} is never closed by this
 * class) but adds what the brief asks for: within one process the filesystem is <b>cached per
 * jar URI</b> and shared by every caller, and a filesystem this class opened stays open until the
 * <b>last</b> delegate for it is closed. Upstream's {@code owner} flag is exactly a one-caller
 * reference count; this is the same rule generalised, so a second caller that reuses an open
 * filesystem cannot have it closed underneath it by the first caller's {@code close()}.
 *
 * <p>Delegates are idempotent: a second {@code close()} on the same delegate does nothing, where
 * upstream would attempt to close the filesystem twice (and throw on the second attempt if it
 * owned it).
 *
 * <p>Not implemented, deliberately: there is no {@code getJarFileSystem(Path, boolean, boolean)}
 * overload or any other Fabric-only helper here. Nothing in the corpus references them.
 */
public final class FileSystemUtil {

	public static class FileSystemDelegate implements AutoCloseable {
		private final FileSystem fileSystem;
		private final boolean owner;
		/** Non-null when this delegate came from the shared cache and must release its reference. */
		private final URI cacheKey;
		private boolean closed;

		/**
		 * Mirrors upstream's public constructor: an externally supplied filesystem, closed on
		 * {@link #close()} only when {@code owner} is true.
		 */
		public FileSystemDelegate(FileSystem fileSystem, boolean owner) {
			this.fileSystem = Objects.requireNonNull(fileSystem, "fileSystem");
			this.owner = owner;
			this.cacheKey = null;
		}

		private FileSystemDelegate(FileSystem fileSystem, URI cacheKey) {
			this.fileSystem = fileSystem;
			this.owner = false;
			this.cacheKey = cacheKey;
		}

		public FileSystem get() {
			return fileSystem;
		}

		@Override
		public void close() throws IOException {
			if (closed) {
				return;
			}

			closed = true;

			if (cacheKey != null) {
				release(cacheKey, fileSystem);
			} else if (owner) {
				fileSystem.close();
			}
		}
	}

	private static final Map<String, String> JFS_ARGS_CREATE = Collections.singletonMap("create", "true");
	private static final Map<String, String> JFS_ARGS_EMPTY = Collections.emptyMap();

	/** Open filesystems this class owns or is sharing, keyed by their {@code jar:} URI. */
	private static final Map<URI, Holder> OPEN = new HashMap<>();

	private static final class Holder {
		final FileSystem fileSystem;
		/** Whether this class created the filesystem (and therefore closes it on the last release). */
		final boolean owned;
		int references;

		Holder(FileSystem fileSystem, boolean owned) {
			this.fileSystem = fileSystem;
			this.owned = owned;
			this.references = 1;
		}
	}

	private FileSystemUtil() {
	}

	public static FileSystemDelegate getJarFileSystem(Path path, boolean create) throws IOException {
		return getJarFileSystem(path.toUri(), create);
	}

	public static FileSystemDelegate getJarFileSystem(URI uri, boolean create) throws IOException {
		URI jarUri = jarUri(uri);

		synchronized (OPEN) {
			Holder holder = OPEN.get(jarUri);

			// "isOpen" matters because a filesystem can be closed by someone outside this cache
			// (the JDK, another loader). A stale holder must be dropped rather than handed out.
			if (holder != null && holder.fileSystem.isOpen()) {
				holder.references++;
				return new FileSystemDelegate(holder.fileSystem, jarUri);
			}

			if (holder != null) {
				OPEN.remove(jarUri);
			}

			boolean owned = false;
			FileSystem fileSystem;

			try {
				fileSystem = FileSystems.getFileSystem(jarUri);
			} catch (FileSystemNotFoundException notFound) {
				try {
					fileSystem = FileSystems.newFileSystem(jarUri, create ? JFS_ARGS_CREATE : JFS_ARGS_EMPTY);
					owned = true;
				} catch (FileSystemAlreadyExistsException alreadyExists) {
					fileSystem = FileSystems.getFileSystem(jarUri);
				} catch (IOException | ZipError error) {
					throw new IOException("Error accessing " + uri + ": " + error, error);
				}
			}

			OPEN.put(jarUri, new Holder(fileSystem, owned));
			return new FileSystemDelegate(fileSystem, jarUri);
		}
	}

	private static URI jarUri(URI uri) throws IOException {
		try {
			return new URI("jar:" + uri.getScheme(), uri.getHost(), uri.getPath(), uri.getFragment());
		} catch (URISyntaxException error) {
			throw new IOException(error);
		}
	}

	/**
	 * Drops one reference; closes the filesystem only when the last reference is gone and this
	 * class opened it.
	 */
	private static void release(URI jarUri, FileSystem fileSystem) throws IOException {
		synchronized (OPEN) {
			Holder holder = OPEN.get(jarUri);

			if (holder == null || holder.fileSystem != fileSystem) {
				return;
			}

			if (--holder.references > 0) {
				return;
			}

			OPEN.remove(jarUri);

			if (holder.owned) {
				fileSystem.close();
			}
		}
	}
}
