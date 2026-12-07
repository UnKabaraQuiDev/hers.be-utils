package lu.kbra.webcal_cmp.files;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import lu.kbra.webcal_cmp.data.DownloadReport;
import lu.kbra.webcal_cmp.data.FileSource;
import lu.kbra.webcal_cmp.db.data.FileData;
import lu.kbra.webcal_cmp.db.table.FileTable;
import lu.kbra.webcal_cmp.service.PushNotificationService;

import lombok.extern.slf4j.Slf4j;

/** Shared, versioned file storage and PATHS.csv frontend mapping. No network scraping here. */
@Slf4j
@Service
@Profile("files")
public class FileStoreService {

	private record Mapping(Path source, Path destination) {
	}

	private final FileTable myHersTable;
	private final FileTable moodleTable;
	private final PushNotificationService notifications;
	private final Path root;
	private final Path front;
	private final Path myHersBack;
	private final Path moodleBack;
	private final DownloadMode mode;
	private final int retries;
	private final Path tempDir;
	private final int retryDelaySeconds;

	public FileStoreService(
			@Qualifier("myhersFileTable") final FileTable myHersTable,
			@Qualifier("moodleFileTable") final FileTable moodleTable,
			final PushNotificationService notifications,
			@Value("${dwn.root-dir}") final String rootDir,
			@Value("${dwn.link-dir}") final String frontDir,
			@Value("${dwn.myhers.target-dir}") final String myHersDir,
			@Value("${dwn.moodle.target-dir}") final String moodleDir,
			@Value("${dwn.mode:copy}") final String mode,
			@Value("${dwn.temp-dir:${java.io.tmpdir}}") final String tempDir,
			@Value("${dwn.retries:3}") final int retries,
			@Value("${dwn.directory-retry-delay-seconds:5}") final int retryDelaySeconds) {
		this.mode = DownloadMode.parse(mode);
		if (rootDir.isBlank() || frontDir.isBlank() || myHersDir.isBlank() || moodleDir.isBlank()) {
			throw new IllegalArgumentException("OneDrive root, front and both backing directories must be configured");
		}
		this.root = Path.of(rootDir).toAbsolutePath().normalize();
		this.front = Path.of(frontDir).toAbsolutePath().normalize();
		this.myHersBack = Path.of(myHersDir).toAbsolutePath().normalize();
		this.moodleBack = Path.of(moodleDir).toAbsolutePath().normalize();
		if (!this.front.startsWith(this.root) || !this.myHersBack.startsWith(this.root) || !this.moodleBack.startsWith(this.root)
				|| this.myHersBack.equals(this.moodleBack) || this.front.startsWith(this.myHersBack)
				|| this.front.startsWith(this.moodleBack) || this.myHersBack.startsWith(this.moodleBack)
				|| this.moodleBack.startsWith(this.myHersBack)) {
			throw new IllegalArgumentException("Backing folders and front must be distinct children of the OneDrive root");
		}
		this.myHersTable = myHersTable;
		this.moodleTable = moodleTable;
		this.notifications = notifications;
		this.retries = Math.max(1, retries);
		this.tempDir = Path.of(tempDir).toAbsolutePath().normalize();
		if (this.tempDir.startsWith(this.root)) {
			throw new IllegalArgumentException("dwn.temp-dir must be outside the OneDrive root");
		}
		this.retryDelaySeconds = Math.max(1, retryDelaySeconds);
		FileStoreService.log.info("File storage: root={}, front={}, myHers={}, moodle={}, mode={}, temp={}, strategy={}, revision={}",
				this.root, this.front, this.myHersBack, this.moodleBack, this.mode, this.tempDir,
				this.mode == DownloadMode.COPY ? "direct-copy-no-rename" : "native-link",
				System.getenv().getOrDefault("APP_GIT_REVISION", "unknown"));
	}

	public Path root() {
		return this.root;
	}

	public synchronized void prepareScan(final FileSource source) throws IOException, InterruptedException {
		this.awaitAvailable(source);
		this.removeMissingEntries(source, this.table(source).entries());
	}

	private void awaitAvailable(final FileSource source) throws IOException, InterruptedException {
		IOException last = null;
		for (int i = 1; i <= this.retries; i++) {
			try {
				this.verifyAvailable();
				return;
			} catch (final IOException e) {
				last = e;
				FileStoreService.log.warn("OneDrive unavailable ({}, attempt {}/{}): {}", source, i, this.retries, e.getMessage());
				if (i < this.retries) {
					TimeUnit.SECONDS.sleep(this.retryDelaySeconds);
				}
			}
		}
		this.notifications.sendFilesUnavailable(source.name(), this.root.toString(), this.retries, last);
		throw new IOException("OneDrive unavailable after " + this.retries + " checks; scan skipped", last);
	}

	/**
	 * PATHS.csv doubles as an explicit mount sentinel, so an empty accidental bind directory is
	 * rejected.
	 */
	private void verifyAvailable() throws IOException {
		final Path mappings = this.front.resolve("PATHS.csv");
		if (!Files.isDirectory(this.root) || !Files.isReadable(this.root) || !Files.isWritable(this.root)
				|| !Files.isRegularFile(mappings, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(mappings)) {
			throw new IOException("OneDrive root or its PATHS.csv marker is missing/unreadable: " + this.root + " (" + mappings + ") ["
					+ Files.isDirectory(this.root) + ", " + Files.isReadable(this.root) + ", " + Files.isWritable(this.root) + ", "
					+ Files.isRegularFile(mappings, LinkOption.NOFOLLOW_LINKS) + ", " + Files.isReadable(mappings) + "]");
		}
		// Force an actual read, not just an existence check.
		Files.readAllLines(mappings, StandardCharsets.UTF_8);
	}

	public synchronized void storeDownload(
			final FileSource source,
			final String remoteId,
			final String courseCode,
			final String subdirectory,
			final String originalName,
			final Path temp,
			final DownloadReport report)
			throws IOException,
				InterruptedException {
		this.verifyAvailable();
		if (temp.toRealPath().startsWith(this.root.toRealPath())) {
			throw new IOException("Download staging file must be outside the OneDrive root: " + temp);
		}
		final Path back = this.back(source);
		final String filename = FileStoreService.safePart(originalName, "download");
		final String cleanCourse = FileNameNormalizer.normalize(courseCode);
		final String cleanName = FileNameNormalizer.normalize(originalName);
		Path base = back.resolve(FileStoreService.safePart(courseCode, "course"));
		if (subdirectory != null && !subdirectory.isBlank()) {
			for (final String segment : subdirectory.split("/")) {
				if (!segment.isBlank()) {
					base = base.resolve(FileStoreService.safePart(segment, "section"));
				}
			}
		}
		base = base.resolve(filename).normalize();
		if (!base.startsWith(back)) {
			throw new IOException("Unsafe backing file path");
		}
		final List<FileData> history = this.removeMissingEntries(source, this.table(source).byRemoteId(remoteId));
		final FileData latest = history.stream().max(Comparator.comparingInt(FileData::getVersion)).orElse(null);
		final String remoteHash = FileStoreService.sha256(temp);
		if (latest != null && Objects.equals(remoteHash, latest.getSha256())) {
			// The hash is unchanged, but previous releases may have stored a
			// mojibake name. Rename this version and its frontend file without creating
			// a fake new download/version. Never rename locally modified files.
			this.renameUnchangedFile(source, latest, filename, cleanCourse, cleanName, remoteHash, report);
			this.ensureFrontendFile(source, latest, null, report);
			return; // Preserve local modifications to old OneDrive versions.
		}
		final List<FileData> reserved = new ArrayList<>(history);
		reserved.addAll(this.courseHistory(source, courseCode));
		final Path destination = FileStoreService.availablePath(back, base, reserved);
		this.writeWithRetries(temp, destination);
		final String relativePath = back.relativize(destination).toString();
		final int version = latest == null ? 1 : latest.getVersion() + 1;
		final FileData entry = this.create(source, remoteId, version, cleanCourse, cleanName, relativePath, remoteHash);
		try {
			this.table(source).insert(entry);
		} catch (final RuntimeException e) {
			try {
				Files.deleteIfExists(destination);
			} catch (final IOException cleanup) {
				e.addSuppressed(cleanup);
			}
			throw e;
		}
		this.ensureFrontendFile(source, entry, temp, report);
		report.success(cleanCourse,
				cleanName,
				latest == null ? "new" : "updated",
				this.root.relativize(destination).toString(),
				remoteHash);
	}

	/**
	 * Repairs the latest backed file on a rescan when the server content is unchanged. Historical
	 * versions and locally changed files are left alone. A database update failure rolls the move back
	 * or removes the new copy, and collisions never overwrite.
	 */
	private void renameUnchangedFile(
			final FileSource source,
			final FileData entry,
			final String filename,
			final String course,
			final String name,
			final String hash,
			final DownloadReport report)
			throws IOException {
		final Path back = this.back(source);
		final Path previous = this.existingPath(source, entry);
		if (!Files.isRegularFile(previous, LinkOption.NOFOLLOW_LINKS) || !hash.equals(FileStoreService.sha256(previous))) {
			return;
		}
		// Keep the historical folder structure, but normalize every segment.
		// Only rename a file after verifying it still has the downloaded bytes.
		Path parent = back;
		final Path oldRelative = back.relativize(previous);
		for (int i = 0; i < oldRelative.getNameCount() - 1; i++) {
			parent = parent.resolve(FileStoreService.safePart(oldRelative.getName(i).toString(), "section"));
		}
		final Path desired = parent.resolve(filename).normalize();
		if (!desired.startsWith(back) || desired.equals(back)) {
			throw new IOException("Unsafe normalized backing file path: " + desired);
		}
		final boolean sameVersionPath = previous.equals(desired) || FileStoreService.isCollisionPath(desired, previous);
		if (sameVersionPath && Objects.equals(entry.getOriginalName(), name) && Objects.equals(entry.getCourseCode(), course)) {
			return;
		}

		final String previousRelative = entry.getRelativePath();
		final String previousName = entry.getOriginalName();
		final String previousCourse = entry.getCourseCode();
		final String previousLink = entry.getLinkRelativePath();
		Path destination = previous;
		boolean moved = false;
		if (!sameVersionPath) {
			this.safeCreateDirectories(desired.getParent());
			// Never overwrite another resource's bytes or a historical version.
			final List<FileData> reserved = new ArrayList<>(this.courseHistory(source, previousCourse));
			reserved.removeIf(row -> Objects.equals(row.getRemoteId(), entry.getRemoteId()) && row.getVersion() == entry.getVersion());
			destination = FileStoreService.availablePath(back, desired, reserved);
			// Copy mode must not depend on a rename operation on OneDrive.
			// Keep the original until the database points to the new copy.
			if (this.mode == DownloadMode.COPY) {
				FileCopies.copyNew(previous, destination);
			} else {
				Files.move(previous, destination);
			}
			moved = true;
		}
		entry.setRelativePath(back.relativize(destination).toString());
		entry.setOriginalName(name);
		entry.setCourseCode(course);
		try {
			this.update(source, entry);
		} catch (final RuntimeException e) {
			entry.setRelativePath(previousRelative);
			entry.setOriginalName(previousName);
			entry.setCourseCode(previousCourse);
			if (moved) {
				try {
					if (this.mode == DownloadMode.COPY) {
						Files.deleteIfExists(destination);
					} else {
						Files.move(destination, previous);
					}
				} catch (final IOException rollback) {
					e.addSuppressed(rollback);
				}
			}
			throw e;
		}
		if (moved && this.mode == DownloadMode.COPY) {
			try {
				Files.deleteIfExists(previous);
			} catch (final IOException e) {
				FileStoreService.log.warn("Could not remove old backing file {} after copy: {}", previous, e.getMessage());
			}
		}
		if (moved && previousLink != null && !previousLink.isBlank()) {
			final Path oldLink = this.root.resolve(previousLink).normalize();
			try {
				if (this.isFrontendPath(oldLink) && (DownloadMode.isSymbolicLinkTo(oldLink, previous)
						|| this.isManagedFrontend(oldLink, destination, entry, true))) {
					Files.deleteIfExists(oldLink);
				}
			} catch (final IOException e) {
				FileStoreService.log.warn("Could not remove old frontend name {} after rename: {}", oldLink, e.getMessage());
			}
		}
		if (moved) {
			FileStoreService.log.info("Renamed unchanged {} backing resource {} to {}", source, previousRelative, entry.getRelativePath());
			report.success(course, name, "renamed", this.root.relativize(destination).toString(), hash);
		}
	}

	public void storeUrl(
			final FileSource source,
			final String remoteId,
			final String courseCode,
			final String subdirectory,
			final String name,
			final String url,
			final DownloadReport report)
			throws IOException,
				InterruptedException {
		if (!url.startsWith("https://") && !url.startsWith("http://")) {
			throw new IOException("Unsupported external URL scheme");
		}
		final Path temp = Files.createTempFile(Files.createDirectories(this.tempDir), "moodle-url-", ".url");
		try {
			Files.writeString(temp, "[InternetShortcut]\nURL=" + url.replace("\n", "").replace("\r", "") + "\n", StandardCharsets.UTF_8);
			this.storeDownload(source, remoteId, courseCode, subdirectory, FileStoreService.safePart(name, "link") + ".url", temp, report);
		} finally {
			Files.deleteIfExists(temp);
		}
	}

	private FileTable table(final FileSource source) {
		return source == FileSource.MY_HERS ? this.myHersTable : this.moodleTable;
	}

	private List<FileData> removeMissingEntries(final FileSource source, final List<FileData> entries) throws IOException {
		final List<FileData> present = new ArrayList<>();
		final List<FileData> missing = new ArrayList<>();
		for (final FileData entry : entries) {
			final Path backed = this.existingPath(source, entry);
			try {
				if (Files.readAttributes(backed, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isRegularFile()) {
					present.add(entry);
					continue;
				}
			} catch (final NoSuchFileException ignored) {
				// Propagate other I/O errors so an inaccessible file is not treated as missing.
			}
			missing.add(entry);
		}
		if (!missing.isEmpty()) {
			this.verifyAvailable();
		}
		for (final FileData entry : missing) {
			final String relativeLink = entry.getLinkRelativePath();
			if (relativeLink != null && !relativeLink.isBlank()) {
				final Path link = this.root.resolve(relativeLink).normalize();
				if (this.isFrontendPath(link) && Files.exists(link, LinkOption.NOFOLLOW_LINKS)
						&& link.getParent().toRealPath().equals(link.getParent())
						&& this.isManagedFrontend(link, this.existingPath(source, entry), entry, true)) {
					Files.deleteIfExists(link);
				}
			}
			this.table(source).delete(entry);
			FileStoreService.log.info("Removed {} database entry for missing backing file {}", source, entry.getRelativePath());
		}
		return present;
	}

	private List<FileData> courseHistory(final FileSource source, final String code) {
		return this.table(source).byCourseCode(code);
	}

	private Path back(final FileSource source) {
		return source == FileSource.MY_HERS ? this.myHersBack : this.moodleBack;
	}

	private FileData create(
			final FileSource source,
			final String id,
			final int version,
			final String code,
			final String originalName,
			final String path,
			final String hash) {
		final String now = Instant.now().toString();
		return source == FileSource.MY_HERS ? new FileData(id, version, code, originalName, path, hash, now, null)
				: new FileData(id, version, code, originalName, path, hash, now, null);
	}

	private void update(final FileSource source, final FileData entry) {
		this.table(source).update(entry);
	}

	private Path existingPath(final FileSource source, final FileData entry) throws IOException {
		final Path back = this.back(source);
		final Path result = back.resolve(entry.getRelativePath()).normalize();
		if (!result.startsWith(back) || result.equals(back)) {
			throw new IOException("Backing path escapes source root: " + entry.getRelativePath());
		}
		return result;
	}

	private boolean isFrontendPath(final Path path) {
		return path.startsWith(this.front) && !path.equals(this.front) && !path.equals(this.front.resolve("PATHS.csv"))
				&& !path.startsWith(this.myHersBack) && !path.startsWith(this.moodleBack);
	}

	/** Only replace or remove links to our backing file or tracked, unmodified copies. */
	private boolean isManagedFrontend(final Path path, final Path backed, final FileData entry, final boolean tracked) throws IOException {
		return DownloadMode.isSymbolicLinkTo(path, backed) || DownloadMode.isHardLinkTo(path, backed)
				|| (tracked && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
						&& Objects.equals(entry.getSha256(), FileStoreService.sha256(path)));
	}

	private void ensureFrontendFile(final FileSource source, final FileData entry, final Path localDownload, final DownloadReport report) {
		try {
			final Path backed = this.existingPath(source, entry);
			if (!Files.isRegularFile(backed, LinkOption.NOFOLLOW_LINKS)) {
				return;
			}
			final Path destination = this.mappingDestination(this.back(source), backed);
			final Path current = entry.getLinkRelativePath() == null || entry.getLinkRelativePath().isBlank() ? null
					: this.root.resolve(entry.getLinkRelativePath()).normalize();
			if (current != null && !this.isFrontendPath(current)) {
				throw new IOException("Invalid historical frontend path: " + current);
			}
			if (destination == null) {
				if (current != null && this.isManagedFrontend(current, backed, entry, true)) {
					Files.deleteIfExists(current);
					entry.setLinkRelativePath(null);
					this.update(source, entry);
				}
				return;
			}
			if (!this.isFrontendPath(destination)) {
				throw new IOException("Invalid frontend destination: " + destination);
			}
			this.safeCreateDirectories(destination.getParent());

			Path link = destination;
			if (Files.exists(link, LinkOption.NOFOLLOW_LINKS)
					&& !this.mode.matches(link, backed, link.equals(current))
					&& !this.isManagedFrontend(link, backed, entry, link.equals(current))) {
				// Reuse a previously assigned collision suffix on subsequent scans.
				if (current != null && FileStoreService.isCollisionPath(destination, current)
						&& (!Files.exists(current, LinkOption.NOFOLLOW_LINKS) || this.mode.matches(current, backed, true)
								|| this.isManagedFrontend(current, backed, entry, true))) {
					link = current;
				} else {
					link = FileStoreService.nextFreeLink(destination);
				}
			}
			final boolean existed = Files.exists(link, LinkOption.NOFOLLOW_LINKS);
			final boolean created = !this.mode.matches(link, backed, link.equals(current));
			if (created) {
				// New/restored downloads have identical bytes in local staging. Avoid reading
				// a just-created OneDrive file while its background upload is still running.
				this.mode.create(link, backed, localDownload == null ? backed : localDownload, existed);
			}
			final String relative = this.root.relativize(link).toString();
			if (!Objects.equals(relative, entry.getLinkRelativePath())) {
				final String previous = entry.getLinkRelativePath();
				entry.setLinkRelativePath(relative);
				try {
					this.update(source, entry);
				} catch (final RuntimeException e) {
					entry.setLinkRelativePath(previous);
					if (created && !existed) {
						try {
							Files.deleteIfExists(link);
						} catch (final IOException cleanup) {
							e.addSuppressed(cleanup);
						}
					}
					throw e;
				}
				if (current != null && !current.equals(link) && this.isManagedFrontend(current, backed, entry, true)) {
					Files.deleteIfExists(current);
				}
			}
		} catch (final IOException | RuntimeException e) {
			report.failure(entry.getCourseCode(), entry.getOriginalName() + " (" + this.mode.name().toLowerCase(Locale.ROOT) + ")", e);
			FileStoreService.log.warn("Could not expose {} using {}: {}", entry.getRelativePath(), this.mode, e.toString());
		}
	}

	Path mappingDestination(final Path sourceRoot, final Path backed) throws IOException {
		final Path source = sourceRoot.relativize(backed);

		final Path candidate = Path.of(source.toString().replace('\\', '/'));

		for (final String line : Files.readAllLines(this.front.resolve("PATHS.csv"), StandardCharsets.UTF_8)) {

			final String trimmed = line.strip();
			if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("source,destination")) {
				continue;
			}

			final String[] pair = FileStoreService.parseMapping(trimmed);
			if (pair == null) {
				FileStoreService.log.warn("Skipping invalid PATHS.csv mapping: {}", trimmed);
				continue;
			}

			try {
				final String patternString = pair[0].replace('\\', '/');

				if (patternString.matches(".*[\\\\.^$|?*+()\\[\\]{}].*")) {
					final Pattern pattern = Pattern.compile(patternString);

					final Matcher matcher = pattern.matcher(candidate.toString());

					if (matcher.matches()) {
						final String replacement = matcher.replaceFirst(pair[1]);
						final Path target = this.front.resolve(FileNameNormalizer.normalize(replacement)).normalize();

						if (!target.startsWith(this.front) || target.equals(this.front)) {
							throw new IOException("PATHS.csv destination outside frontend");
						}

						return target;
					}
				} else {
					final Path prefix = this.parseRelative(patternString);

					if (candidate.startsWith(prefix)) {
						final Path remainder = prefix.relativize(candidate);
						final Path target = this.front.resolve(FileNameNormalizer.normalize(pair[1])).resolve(remainder).normalize();

						if (!target.startsWith(this.front) || target.equals(this.front)) {
							throw new IOException("PATHS.csv destination outside frontend");
						}

						return target;
					}
				}
			} catch (final PatternSyntaxException e) {
				FileStoreService.log.warn("Invalid regex in PATHS.csv mapping: {}", trimmed, e);
			}
		}

		final Path target = this.front.resolve(source).normalize();

		if (!target.startsWith(this.front) || target.equals(this.front)) {
			throw new IOException("PATHS.csv destination outside frontend");
		}

		return target;
	}

	private Path parseRelative(final String value) throws IOException {
		String cleaned = value.strip();
		if (cleaned.startsWith("\"") && cleaned.endsWith("\"") && cleaned.length() >= 2) {
			cleaned = cleaned.substring(1, cleaned.length() - 1).replace("\"\"", "\"");
		}
		cleaned = cleaned.replace('\\', '/');
		if (cleaned.isBlank() || cleaned.startsWith("/") || cleaned.matches("(?i)^[a-z]:.*")) {
			throw new IOException("PATHS.csv requires nonempty paths relative to OneDrive root/frontend: " + value);
		}
		final Path path = Path.of(cleaned).normalize();
		if (path.isAbsolute() || path.startsWith("..") || ".".equals(path.toString())) {
			throw new IOException("PATHS.csv path traversal: " + value);
		}
		return path;
	}

	static String[] parseMapping(final String line) {
		if (line.contains(" -> ")) {
			return line.split("\\s+->\\s+", 2);
		}
		// Support quoted CSV fields, including escaped quotes and commas.
		final List<String> columns = new ArrayList<>();
		final StringBuilder part = new StringBuilder();
		boolean quote = false;
		for (int i = 0; i < line.length(); i++) {
			final char c = line.charAt(i);
			if (c == '"') {
				if (quote && i + 1 < line.length() && line.charAt(i + 1) == '"') {
					part.append('"');
					i++;
				} else {
					quote = !quote;
				}
			} else if (c == ',' && !quote) {
				columns.add(part.toString().strip());
				part.setLength(0);
			} else {
				part.append(c);
			}
		}
		columns.add(part.toString().strip());
		return quote || columns.size() != 2 ? null : columns.toArray(String[]::new);
	}

	/** Create only real directories beneath the known OneDrive mount (never traverse symlinks). */
	private void safeCreateDirectories(final Path directory) throws IOException {
		final Path target = directory.toAbsolutePath().normalize();
		if (!target.startsWith(this.root) || !Files.isDirectory(this.root, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("Directory outside available OneDrive root: " + directory);
		}
		final Path realRoot = this.root.toRealPath();
		Path cursor = this.root;
		for (final Path name : this.root.relativize(target)) {
			cursor = cursor.resolve(name);
			if (Files.isSymbolicLink(cursor)) {
				throw new IOException("Refusing OneDrive directory symlink: " + cursor);
			}
			if (!Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
				Files.createDirectory(cursor);
			}
			if (!Files.isDirectory(cursor, LinkOption.NOFOLLOW_LINKS) || !cursor.toRealPath().startsWith(realRoot)) {
				throw new IOException("Invalid OneDrive directory: " + cursor);
			}
		}
	}

	private void writeWithRetries(final Path temp, final Path destination) throws IOException, InterruptedException {
		IOException last = null;
		for (int i = 1; i <= this.retries; i++) {
			try {
				this.safeCreateDirectories(destination.getParent());
				// The HTTP download is already complete in the local temp directory.
				// Write the final name directly: FUSE may reject even non-atomic moves.
				FileCopies.copyNew(temp, destination);
				return;
			} catch (final IOException e) {
				last = e;
				FileStoreService.log.warn("Cannot save {} (attempt {}/{}): {}", destination, i, this.retries, e.toString());
			}
			if (i < this.retries) {
				TimeUnit.SECONDS.sleep(Math.min(i * 3, 15));
			}
		}
		throw last == null ? new IOException("Failed to persist download") : last;
	}

	static Path availablePath(final Path root, final Path base, final List<? extends FileData> history) {
		final Set<String> paths = history.stream().map(FileData::getRelativePath).collect(Collectors.toSet());
		final String basename = base.getFileName().toString();
		final int dot = basename.lastIndexOf('.');
		final String stem = dot > 0 ? basename.substring(0, dot) : basename;
		final String ext = dot > 0 ? basename.substring(dot) : "";
		Path current = base;
		int i = 1;
		while (Files.exists(current, LinkOption.NOFOLLOW_LINKS) || paths.contains(root.relativize(current).toString())) {
			current = base.resolveSibling(stem + "-" + i++ + ext);
		}
		return current;
	}

	static boolean isCollisionPath(final Path requested, final Path candidate) {
		if (!requested.getParent().equals(candidate.getParent())) {
			return false;
		}
		final String name = requested.getFileName().toString();
		final int dot = name.lastIndexOf('.');
		final String stem = dot > 0 ? name.substring(0, dot) : name;
		final String ext = dot > 0 ? name.substring(dot) : "";
		return candidate.getFileName().toString().matches(Pattern.quote(stem) + "-[1-9][0-9]*" + Pattern.quote(ext));
	}

	static Path nextFreeLink(final Path requested) {
		final String name = requested.getFileName().toString();
		final int dot = name.lastIndexOf('.');
		final String stem = dot > 0 ? name.substring(0, dot) : name;
		final String ext = dot > 0 ? name.substring(dot) : "";
		int i = 1;
		Path candidate;
		do {
			candidate = requested.resolveSibling(stem + "-" + i++ + ext);
		} while (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS));
		return candidate;
	}

	public static String safePart(final String raw, final String fallback) {
		if (raw == null) {
			return fallback;
		}
		final String name = FileNameNormalizer.normalize(raw)
				.replaceAll("[\\p{Cntrl}\\\\/:*?\"<>|]", "_")
				.replaceAll("^\\.+", "_")
				.replaceAll("[. ]+$", "")
				.strip();
		return name.isBlank() || name.matches("[._-]+") ? fallback
				: name.length() > 200 ? name.substring(0, 200)
				: name;
	}

	static String sha256(final Path path) throws IOException {
		final MessageDigest digest;
		try {
			digest = MessageDigest.getInstance("SHA-256");
		} catch (final NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 unavailable", e);
		}
		try (InputStream in = Files.newInputStream(path)) {
			final byte[] block = new byte[65536];
			for (int n; (n = in.read(block)) >= 0;) {
				digest.update(block, 0, n);
			}
		}
		return HexFormat.of().formatHex(digest.digest());
	}
}
