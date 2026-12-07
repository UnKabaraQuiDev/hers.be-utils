package lu.kbra.webcal_cmp.files;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Publish a complete local download without requiring rename or link support. */
final class FileCopies {

	private FileCopies() {
	}

	/** Never overwrite an existing destination; remove our incomplete output on failure. */
	static void copyNew(final Path source, final Path destination) throws IOException {
		boolean created = false;
		try (InputStream input = Files.newInputStream(source)) {
			final long copied;
			try (OutputStream output = Files.newOutputStream(destination, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
				created = true;
				copied = input.transferTo(output);
			}
			if (Files.size(destination) != copied) {
				throw new IOException("Incomplete copy at " + destination);
			}
		} catch (final IOException | RuntimeException e) {
			if (created) {
				try {
					Files.deleteIfExists(destination);
				} catch (final IOException cleanup) {
					e.addSuppressed(cleanup);
				}
			}
			throw e;
		}
	}
}
