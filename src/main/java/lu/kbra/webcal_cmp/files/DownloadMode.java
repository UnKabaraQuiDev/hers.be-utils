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

	/** Stage the file in the same directory so a failed copy cannot leave a partial frontend file. */
	void create(final Path path, final Path target, final boolean replace) throws IOException {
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
			case COPY -> Files.copy(target, staging, StandardCopyOption.REPLACE_EXISTING);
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
