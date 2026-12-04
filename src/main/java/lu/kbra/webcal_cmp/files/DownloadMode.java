package lu.kbra.webcal_cmp.files;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

/** How a backed download is exposed at its mapped frontend path. */
public enum DownloadMode {
	SYMLINK, HARDLINK, COPY;

	static DownloadMode parse(final String value) {
		try {
			return valueOf(value.strip().toUpperCase(Locale.ROOT));
		} catch (final IllegalArgumentException e) {
			throw new IllegalArgumentException("Invalid dwn.mode: " + value + " (expected symlink, hardlink or copy)", e);
		}
	}

	static boolean isHardLinkTo(final Path path, final Path target) throws IOException {
		return !path.equals(target) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
				&& Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) && Files.isSameFile(path, target);
	}

	static boolean isSymbolicLinkTo(final Path path, final Path target) throws IOException {
		return Files.isSymbolicLink(path) && path.getParent().resolve(Files.readSymbolicLink(path)).normalize().equals(target);
	}

	boolean matches(final Path path, final Path target, final boolean tracked) throws IOException {
		return switch (this) {
		case SYMLINK -> isSymbolicLinkTo(path, target);
		case HARDLINK -> isHardLinkTo(path, target);
		case COPY -> tracked && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && !path.equals(target)
				&& !isHardLinkTo(path, target);
		};
	}

	/** Copy directly on FUSE; only native link modes use a staged rename. */
	void create(final Path path, final Path target, final Path copySource, final boolean replace) throws IOException {
		if (this == COPY) {
			// The caller has already checked that an existing frontend is managed.
			if (replace) {
				Files.delete(path);
			}
			FileCopies.copyNew(copySource, path);
			return;
		}
		final Path staging = Files.createTempFile(path.getParent(), ".partial-", ".tmp");
		try {
			switch (this) {
			case SYMLINK -> {
				Files.delete(staging);
				Files.createSymbolicLink(staging, path.getParent().relativize(target));
			}
			case HARDLINK -> {
				Files.delete(staging);
				Files.createLink(staging, target);
			}
			case COPY -> throw new IllegalStateException("Copy mode does not stage on the destination filesystem");
			}
			if (replace) {
				Files.move(staging, path, StandardCopyOption.REPLACE_EXISTING);
			} else {
				Files.move(staging, path);
			}
		} finally {
			Files.deleteIfExists(staging);
		}
	}
}
