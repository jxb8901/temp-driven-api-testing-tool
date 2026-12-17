package att.server;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * One-shot inventory, identity calculation, and capture for a Job-owned source tree.
 * Callers must supply roots already selected by trusted registration and authorization policy.
 * Capture writes only beneath an existing Job directory; this class does not authorize roots,
 * persist separate ownership state, or dispatch work.
 */
final class JobSourceInventory {
    static final String DIGEST_CONTRACT = "att-job-source-inventory/v2";
    static final String EXECUTION_METADATA_CONTRACT = "posix-execute-mask-v1";
    static final int MAX_FILES = 20_000;
    static final int MAX_DIRECTORIES = 40_002;
    static final int MAX_DEPTH = 63;
    static final int MAX_SEGMENT_BYTES = 255;
    static final int MAX_PATH_BYTES = 1_024;
    static final long MAX_FILE_BYTES = 64L << 20;
    static final long MAX_TOTAL_BYTES = 512L << 20;

    enum Type { DIRECTORY, FILE }

    /** A trusted root and exact runtime subtrees that policy has excluded from capture. */
    record Root(String namespace, Path path, List<Path> excludedSubtrees) {
        Root {
            if (namespace == null || !namespace.matches("[a-z][a-z0-9-]{0,31}"))
                throw new IllegalArgumentException("Source namespace is invalid");
            Objects.requireNonNull(path, "source root");
            excludedSubtrees = List.copyOf(excludedSubtrees == null ? List.of() : excludedSubtrees);
        }
    }

    /** Host-independent entry metadata. File contents are represented only in the digest. */
    record Entry(String namespace, String logicalPath, Type type, long size, String executionMetadata) { }

    record Manifest(List<Entry> entries, String digest, long totalBytes, int fileCount, int directoryCount) {
        Manifest { entries = List.copyOf(entries); }
    }

    private record CanonicalRoot(String namespace, Path path, Set<Path> excludedSubtrees) { }
    private record SourceEntry(String namespace, String logicalPath, Type type, Path file,
                               BasicFileAttributes attributes, String executionMetadata) { }
    private record InventorySnapshot(List<CanonicalRoot> roots, List<SourceEntry> entries,
                                     long totalBytes, int fileCount, int directoryCount) {
        InventorySnapshot { roots = List.copyOf(roots); entries = List.copyOf(entries); }
    }
    /**
     * A returned Capture always means the source tree was atomically published. If
     * cleanupPending is true, retry only the capture-lock cleanup; do not recapture.
     */
    record Capture(Path sourceRoot, Manifest manifest, boolean cleanupPending) { }

    @FunctionalInterface
    interface CaptureLockCleaner {
        void delete(Path lock) throws IOException;
    }

    private JobSourceInventory() { }

    static Manifest inspect(Collection<Root> requestedRoots) throws IOException {
        InventorySnapshot snapshot = scanRoots(requestedRoots);
        List<CanonicalRoot> roots = snapshot.roots();
        List<SourceEntry> sourceEntries = new ArrayList<>(snapshot.entries());
        sourceEntries.sort(Comparator.comparing(SourceEntry::namespace).thenComparing(SourceEntry::logicalPath));
        MessageDigest digest = sha256();
        writeText(digest, DIGEST_CONTRACT);
        writeRootNamespaces(digest, roots);
        List<Entry> entries = new ArrayList<>(sourceEntries.size());
        long verifiedBytes = 0;
        int verifiedFiles = 0;
        int verifiedDirectories = roots.size();
        byte[] buffer = new byte[16 * 1024];

        for (SourceEntry entry : sourceEntries) {
            writeText(digest, entry.namespace());
            writeText(digest, entry.logicalPath());
            digest.update((byte) (entry.type() == Type.DIRECTORY ? 'D' : 'F'));
            if (entry.type() == Type.DIRECTORY) {
                entries.add(new Entry(entry.namespace(), entry.logicalPath(), entry.type(), 0L, "not-applicable"));
                verifiedDirectories++;
                continue;
            }

            BasicFileAttributes before = Files.readAttributes(entry.file(), BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (before.isSymbolicLink() || before.isOther() || !before.isRegularFile()
                    || !sameFileObservation(entry.attributes(), before))
                throw new IOException("A source file changed while the inventory was being prepared");
            String mode = executionMetadata(entry.file());
            if (!mode.equals(entry.executionMetadata()))
                throw new IOException("Executable metadata changed while the inventory was being prepared");

            digest.update(ByteBuffer.allocate(Long.BYTES).putLong(before.size()).array());
            writeText(digest, mode);
            long readBytes = 0;
            try (InputStream input = Files.newInputStream(entry.file(), LinkOption.NOFOLLOW_LINKS)) {
                for (int read; (read = input.read(buffer)) != -1;) {
                    readBytes += read;
                    if (readBytes > MAX_FILE_BYTES || verifiedBytes + readBytes > MAX_TOTAL_BYTES)
                        throw new IOException("Source inventory exceeds its byte limit");
                    digest.update(buffer, 0, read);
                }
            }
            BasicFileAttributes after = Files.readAttributes(entry.file(), BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (readBytes != before.size() || after.isSymbolicLink() || after.isOther() || !after.isRegularFile()
                    || !sameFileObservation(before, after) || !mode.equals(executionMetadata(entry.file())))
                throw new IOException("A source file changed while its content was being read");
            digest.update((byte) 0xff);
            verifiedBytes += readBytes;
            verifiedFiles++;
            entries.add(new Entry(entry.namespace(), entry.logicalPath(), entry.type(), readBytes, mode));
        }

        if (verifiedFiles != snapshot.fileCount() || verifiedDirectories != snapshot.directoryCount()
                || verifiedBytes != snapshot.totalBytes())
            throw new IOException("Source inventory changed while its identity was being calculated");
        verifyInventoryStable(roots, sourceEntries);
        return new Manifest(entries, java.util.HexFormat.of().formatHex(digest.digest()), verifiedBytes,
                verifiedFiles, verifiedDirectories);
    }

    /**
     * Captures the supplied authorized roots under one existing Job directory. The Job lifecycle
     * owns the resulting source tree; this method does not create a durable owner record.
     */
    static Capture capture(Collection<Root> requestedRoots, String approvedDigest, Path jobDirectory)
            throws IOException {
        return capture(requestedRoots, approvedDigest, jobDirectory, Files::deleteIfExists);
    }

    static Capture capture(Collection<Root> requestedRoots, String approvedDigest, Path jobDirectory,
                           CaptureLockCleaner lockCleaner) throws IOException {
        if (approvedDigest == null || !approvedDigest.matches("[a-f0-9]{64}"))
            throw new IOException("The approved source identity is invalid");
        Objects.requireNonNull(lockCleaner, "capture lock cleaner");
        InventorySnapshot snapshot = scanRoots(requestedRoots);
        Path jobPath = jobDirectory.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(jobPath)) throw new IOException("Job directory cannot be a symbolic link");
        if (!Files.isDirectory(jobPath, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Job directory must exist before source capture");
        jobPath = jobPath.toRealPath();
        for (CanonicalRoot root : snapshot.roots()) {
            if (jobPath.startsWith(root.path()) || root.path().startsWith(jobPath))
                throw new IOException("Job source storage must be separate from registered source roots");
        }

        Path target = jobPath.resolve("source");
        Path captureLock = jobPath.resolve(".source-capture.lock");
        Files.createFile(captureLock);
        Path staging = null;
        Throwable failure = null;
        boolean published = false;
        boolean cleanupPending = false;
        Manifest capturedManifest = null;
        try {
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Job source tree already exists");
            staging = createPrivateTemporaryDirectory(jobPath);
            for (CanonicalRoot root : snapshot.roots()) createPrivateDirectory(staging.resolve(root.namespace()));

            MessageDigest digest = sha256();
            writeText(digest, DIGEST_CONTRACT);
            writeRootNamespaces(digest, snapshot.roots());
            byte[] buffer = new byte[16 * 1024];
            long copiedBytes = 0;
            for (SourceEntry entry : snapshot.entries()) {
                writeText(digest, entry.namespace());
                writeText(digest, entry.logicalPath());
                digest.update((byte) (entry.type() == Type.DIRECTORY ? 'D' : 'F'));
                Path namespaceRoot = staging.resolve(entry.namespace());
                Path destination = namespaceRoot.resolve(entry.logicalPath()).normalize();
                if (!destination.startsWith(namespaceRoot))
                    throw new IOException("A logical source path escaped its Job namespace");
                if (entry.type() == Type.DIRECTORY) {
                    createPrivateDirectory(destination);
                    continue;
                }

                BasicFileAttributes before = Files.readAttributes(entry.file(), BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                String mode = executionMetadata(entry.file());
                if (before.isSymbolicLink() || before.isOther() || !before.isRegularFile()
                        || !sameFileObservation(entry.attributes(), before)
                        || !mode.equals(entry.executionMetadata()))
                    throw new IOException("A source file changed before Job capture");

                digest.update(ByteBuffer.allocate(Long.BYTES).putLong(before.size()).array());
                writeText(digest, mode);
                long fileBytes = 0;
                Path parent = destination.getParent();
                if (parent == null || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("A source file has no captured parent directory");
                try (InputStream input = Files.newInputStream(entry.file(), LinkOption.NOFOLLOW_LINKS);
                     var output = java.nio.channels.FileChannel.open(destination,
                             StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    for (int read; (read = input.read(buffer)) != -1;) {
                        fileBytes += read;
                        copiedBytes += read;
                        if (fileBytes > MAX_FILE_BYTES || copiedBytes > MAX_TOTAL_BYTES)
                            throw new IOException("Job source capture exceeds its byte limit");
                        java.nio.ByteBuffer bytes = java.nio.ByteBuffer.wrap(buffer, 0, read);
                        while (bytes.hasRemaining()) output.write(bytes);
                        digest.update(buffer, 0, read);
                    }
                    output.force(true);
                }
                BasicFileAttributes after = Files.readAttributes(entry.file(), BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                if (fileBytes != before.size() || after.isSymbolicLink() || after.isOther() || !after.isRegularFile()
                        || !sameFileObservation(before, after) || !mode.equals(executionMetadata(entry.file())))
                    throw new IOException("A source file changed during Job capture");
                applyCapturedFilePermissions(destination, mode);
                if (!mode.equals(executionMetadata(destination)))
                    throw new IOException("Captured executable metadata does not match the approved source");
                digest.update((byte) 0xff);
            }

            String capturedDigest = java.util.HexFormat.of().formatHex(digest.digest());
            if (!MessageDigest.isEqual(java.util.HexFormat.of().parseHex(approvedDigest),
                    java.util.HexFormat.of().parseHex(capturedDigest)))
                throw new IOException("Job source capture does not match the approved source identity");
            verifyInventoryStable(snapshot.roots(), new ArrayList<>(snapshot.entries()));
            Path stagedPath = staging;
            List<Root> stagedRoots = snapshot.roots().stream()
                    .map(root -> new Root(root.namespace(), stagedPath.resolve(root.namespace()), List.of())).toList();
            Manifest stagedManifest = inspect(stagedRoots);
            if (!MessageDigest.isEqual(java.util.HexFormat.of().parseHex(approvedDigest),
                    java.util.HexFormat.of().parseHex(stagedManifest.digest())))
                throw new IOException("Staged Job source tree failed identity verification");
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Job source tree was created during capture");
            Files.move(stagedPath, target, StandardCopyOption.ATOMIC_MOVE);
            staging = null;
            published = true;
            capturedManifest = stagedManifest;
        } catch (IOException | RuntimeException caught) {
            failure = caught;
            throw caught;
        } finally {
            IOException cleanupFailure = null;
            if (staging != null) {
                try { deleteTree(staging); }
                catch (IOException caught) {
                    cleanupFailure = caught;
                }
            }
            try { lockCleaner.delete(captureLock); }
            catch (IOException caught) {
                if (cleanupFailure == null) cleanupFailure = caught;
                else cleanupFailure.addSuppressed(caught);
            }
            if (cleanupFailure != null) {
                if (failure != null) failure.addSuppressed(cleanupFailure);
                else if (published) cleanupPending = true;
                else throw cleanupFailure;
            }
        }
        return new Capture(target, capturedManifest, cleanupPending);
    }

    /**
     * Retries deletion of a stale capture lock only after a published source directory exists.
     * Returns true if the lock remains. An absent source tree is left untouched because a lock
     * without publication may still belong to an in-flight capture.
     */
    static boolean retryPublishedCaptureLockCleanup(Path jobDirectory) throws IOException {
        Path jobPath = jobDirectory.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(jobPath) || !Files.isDirectory(jobPath, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Job directory must be a regular directory for capture-lock cleanup");
        jobPath = jobPath.toRealPath();
        Path source = jobPath.resolve("source");
        if (!Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Capture-lock cleanup requires a published Job source tree");
        Path captureLock = jobPath.resolve(".source-capture.lock");
        Files.deleteIfExists(captureLock);
        return Files.exists(captureLock, LinkOption.NOFOLLOW_LINKS);
    }

    private static InventorySnapshot scanRoots(Collection<Root> requestedRoots) throws IOException {
        Objects.requireNonNull(requestedRoots, "source roots");
        if (requestedRoots.isEmpty()) throw new IOException("At least one authorized source root is required");

        List<CanonicalRoot> roots = canonicalRoots(requestedRoots);
        List<SourceEntry> sourceEntries = new ArrayList<>();
        Set<String> canonicalNames = new HashSet<>();
        int[] files = {0};
        int[] directories = {roots.size()};
        long[] totalBytes = {0L};

        for (CanonicalRoot root : roots) {
            BasicFileAttributes rootAttributes = Files.readAttributes(root.path(), BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (!rootAttributes.isDirectory() || rootAttributes.isSymbolicLink() || rootAttributes.isOther())
                throw new IOException("Authorized source root is not a regular directory");

            Files.walkFileTree(root.path(), new SimpleFileVisitor<>() {
                @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes)
                        throws IOException {
                    if (attributes.isSymbolicLink() || attributes.isOther())
                        throw new IOException("Source inventory contains an unsupported directory entry");
                    if (directory.equals(root.path())) return FileVisitResult.CONTINUE;
                    if (isVersionControlDirectory(directory)) return FileVisitResult.SKIP_SUBTREE;
                    if (isExcluded(directory, root.excludedSubtrees())) return FileVisitResult.SKIP_SUBTREE;
                    addDirectory(root, directory, attributes, sourceEntries, canonicalNames, directories);
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
                        throws IOException {
                    if (attributes.isSymbolicLink() || attributes.isOther() || !attributes.isRegularFile())
                        throw new IOException("Source inventory contains a symbolic link or special file");
                    if (isExcluded(file, root.excludedSubtrees()))
                        throw new IOException("An excluded source root is not a directory");
                    addFile(root, file, attributes, sourceEntries, canonicalNames, files, totalBytes);
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
                    throw new IOException("Source inventory could not read a registered-root entry", failure);
                }
            });
        }
        sourceEntries.sort(Comparator.comparing(SourceEntry::namespace).thenComparing(SourceEntry::logicalPath));
        return new InventorySnapshot(roots, sourceEntries, totalBytes[0], files[0], directories[0]);
    }

    private static void verifyInventoryStable(List<CanonicalRoot> roots, List<SourceEntry> expected)
            throws IOException {
        List<SourceEntry> actual = new ArrayList<>();
        Set<String> names = new HashSet<>();
        int[] files = {0};
        int[] directories = {roots.size()};
        for (CanonicalRoot root : roots) {
            Files.walkFileTree(root.path(), new SimpleFileVisitor<>() {
                @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes)
                        throws IOException {
                    if (attributes.isSymbolicLink() || attributes.isOther())
                        throw new IOException("Source inventory changed to an unsupported directory entry");
                    if (directory.equals(root.path())) return FileVisitResult.CONTINUE;
                    if (isVersionControlDirectory(directory) || isExcluded(directory, root.excludedSubtrees()))
                        return FileVisitResult.SKIP_SUBTREE;
                    String logical = logicalPath(root.path(), directory);
                    registerName(root.namespace(), logical, names);
                    if (++directories[0] > MAX_DIRECTORIES)
                        throw new IOException("Source inventory exceeds its directory limit");
                    actual.add(new SourceEntry(root.namespace(), logical, Type.DIRECTORY, directory,
                            attributes, "not-applicable"));
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
                        throws IOException {
                    if (attributes.isSymbolicLink() || attributes.isOther() || !attributes.isRegularFile())
                        throw new IOException("Source inventory changed to an unsupported file entry");
                    if (isExcluded(file, root.excludedSubtrees()))
                        throw new IOException("An excluded source root changed to a file");
                    String logical = logicalPath(root.path(), file);
                    registerName(root.namespace(), logical, names);
                    if (++files[0] > MAX_FILES || attributes.size() < 0 || attributes.size() > MAX_FILE_BYTES)
                        throw new IOException("Source inventory exceeds its file or size limit");
                    actual.add(new SourceEntry(root.namespace(), logical, Type.FILE, file, attributes,
                            executionMetadata(file)));
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
                    throw new IOException("Source inventory could not recheck a registered-root entry", failure);
                }
            });
        }
        Comparator<SourceEntry> order = Comparator.comparing(SourceEntry::namespace)
                .thenComparing(SourceEntry::logicalPath);
        expected.sort(order);
        actual.sort(order);
        if (actual.size() != expected.size())
            throw new IOException("Source inventory entries changed while its identity was being calculated");
        for (int i = 0; i < expected.size(); i++) {
            SourceEntry before = expected.get(i);
            SourceEntry after = actual.get(i);
            if (!before.namespace().equals(after.namespace()) || !before.logicalPath().equals(after.logicalPath())
                    || before.type() != after.type()
                    || before.type() == Type.FILE && (!sameFileObservation(before.attributes(), after.attributes())
                    || !before.executionMetadata().equals(after.executionMetadata())))
                throw new IOException("Source inventory entries changed while its identity was being calculated");
        }
    }

    private static List<CanonicalRoot> canonicalRoots(Collection<Root> requested) throws IOException {
        List<CanonicalRoot> result = new ArrayList<>();
        Set<String> namespaces = new TreeSet<>();
        for (Root root : requested) {
            Objects.requireNonNull(root, "source root");
            if (!namespaces.add(root.namespace())) throw new IOException("Source namespace is duplicated");
            Path path = root.path().toAbsolutePath().normalize();
            if (Files.isSymbolicLink(path)) throw new IOException("Authorized source root cannot be a symbolic link");
            Path realPath = path.toRealPath();
            Set<Path> excluded = new HashSet<>();
            for (Path candidate : root.excludedSubtrees()) {
                Path normalized = candidate.isAbsolute() ? candidate.normalize() : realPath.resolve(candidate).normalize();
                if (candidate.isAbsolute() && normalized.startsWith(path) && !path.equals(realPath))
                    normalized = realPath.resolve(path.relativize(normalized)).normalize();
                if (!normalized.startsWith(realPath) || normalized.equals(realPath))
                    throw new IOException("An excluded source root is outside the registered root");
                if (Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
                    BasicFileAttributes attributes = Files.readAttributes(normalized, BasicFileAttributes.class,
                            LinkOption.NOFOLLOW_LINKS);
                    if (attributes.isSymbolicLink() || !attributes.isDirectory() || attributes.isOther())
                        throw new IOException("An excluded source root is not a safe directory");
                }
                excluded.add(normalized);
            }
            result.add(new CanonicalRoot(root.namespace(), realPath, Set.copyOf(excluded)));
        }
        result.sort(Comparator.comparing(CanonicalRoot::namespace));
        return result;
    }

    private static Path createPrivateTemporaryDirectory(Path parent) throws IOException {
        Set<PosixFilePermission> privatePermissions = EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);
        Path directory;
        try {
            directory = Files.createTempDirectory(parent, ".source-stage-",
                    PosixFilePermissions.asFileAttribute(privatePermissions));
        } catch (UnsupportedOperationException unsupported) {
            directory = Files.createTempDirectory(parent, ".source-stage-");
        }
        setPrivateDirectoryPermissions(directory);
        return directory;
    }

    private static void createPrivateDirectory(Path directory) throws IOException {
        Files.createDirectory(directory);
        setPrivateDirectoryPermissions(directory);
    }

    private static void setPrivateDirectoryPermissions(Path directory) throws IOException {
        try {
            Files.setPosixFilePermissions(directory, EnumSet.of(PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE));
        } catch (UnsupportedOperationException unsupported) {
            // Non-POSIX platforms use the data directory's inherited service-account ACL.
        }
    }

    private static void applyCapturedFilePermissions(Path file, String executionMetadata) throws IOException {
        PosixFileAttributeView view = Files.getFileAttributeView(file, PosixFileAttributeView.class,
                LinkOption.NOFOLLOW_LINKS);
        if ("unavailable".equals(executionMetadata)) {
            if (view != null)
                throw new IOException("The destination exposes executable metadata unavailable at the source");
            return;
        }
        if (view == null || !executionMetadata.startsWith(EXECUTION_METADATA_CONTRACT + ":"))
            throw new IOException("Captured executable metadata cannot be represented on this filesystem");
        int mask;
        try { mask = Integer.parseInt(executionMetadata.substring(EXECUTION_METADATA_CONTRACT.length() + 1)); }
        catch (NumberFormatException invalid) { throw new IOException("Captured executable metadata is invalid", invalid); }
        if (mask < 0 || mask > 7) throw new IOException("Captured executable metadata is invalid");
        Set<PosixFilePermission> permissions = EnumSet.of(PosixFilePermission.OWNER_READ);
        if ((mask & 1) != 0) permissions.add(PosixFilePermission.OWNER_EXECUTE);
        if ((mask & 2) != 0) permissions.add(PosixFilePermission.GROUP_EXECUTE);
        if ((mask & 4) != 0) permissions.add(PosixFilePermission.OTHERS_EXECUTE);
        Files.setPosixFilePermissions(file, permissions);
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
                if (failure != null) throw failure;
                Files.deleteIfExists(directory);
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
                throw failure;
            }
        });
    }

    private static void addDirectory(CanonicalRoot root, Path directory, BasicFileAttributes attributes,
                                     List<SourceEntry> entries, Set<String> names, int[] directoryCount)
            throws IOException {
        if (!attributes.isDirectory()) throw new IOException("Source inventory contains an invalid directory");
        String logical = logicalPath(root.path(), directory);
        registerName(root.namespace(), logical, names);
        if (++directoryCount[0] > MAX_DIRECTORIES)
            throw new IOException("Source inventory exceeds its directory limit");
        entries.add(new SourceEntry(root.namespace(), logical, Type.DIRECTORY, directory, attributes, "not-applicable"));
    }

    private static void addFile(CanonicalRoot root, Path file, BasicFileAttributes attributes,
                                List<SourceEntry> entries, Set<String> names, int[] fileCount, long[] totalBytes)
            throws IOException {
        if (!attributes.isRegularFile()) throw new IOException("Source inventory contains an invalid file");
        String logical = logicalPath(root.path(), file);
        registerName(root.namespace(), logical, names);
        if (++fileCount[0] > MAX_FILES) throw new IOException("Source inventory exceeds its file limit");
        if (attributes.size() < 0 || attributes.size() > MAX_FILE_BYTES)
            throw new IOException("A source file exceeds its size limit");
        try { totalBytes[0] = Math.addExact(totalBytes[0], attributes.size()); }
        catch (ArithmeticException overflow) { throw new IOException("Source inventory size is unavailable", overflow); }
        if (totalBytes[0] > MAX_TOTAL_BYTES) throw new IOException("Source inventory exceeds its byte limit");
        entries.add(new SourceEntry(root.namespace(), logical, Type.FILE, file, attributes, executionMetadata(file)));
    }

    private static String logicalPath(Path root, Path path) throws IOException {
        Path relative = root.relativize(path);
        if (relative.getNameCount() < 1 || relative.getNameCount() > MAX_DEPTH)
            throw new IOException("Source inventory exceeds its path-depth limit");
        List<String> segments = new ArrayList<>(relative.getNameCount());
        for (Path part : relative) {
            String raw = part.toString();
            String segment = Normalizer.normalize(raw, Normalizer.Form.NFC);
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")
                    || segment.indexOf('/') >= 0 || segment.indexOf('\\') >= 0 || segment.indexOf(':') >= 0
                    || segment.chars().anyMatch(Character::isISOControl) || segment.endsWith(".") || segment.endsWith(" ")
                    || isWindowsReservedName(segment))
                throw new IOException("Source inventory contains an unsupported path segment");
            if (segment.getBytes(StandardCharsets.UTF_8).length > MAX_SEGMENT_BYTES)
                throw new IOException("Source inventory exceeds its path-segment limit");
            segments.add(segment);
        }
        String logical = String.join("/", segments);
        if (logical.getBytes(StandardCharsets.UTF_8).length > MAX_PATH_BYTES)
            throw new IOException("Source inventory exceeds its logical-path limit");
        return logical;
    }

    private static void registerName(String namespace, String logical, Set<String> names) throws IOException {
        String collisionKey = normalizedCollisionKey(namespace, logical);
        if (!names.add(collisionKey)) throw new IOException("Source inventory contains a normalized path collision");
    }

    static String normalizedCollisionKey(String namespace, String logical) {
        String nfc = Normalizer.normalize(logical, Normalizer.Form.NFC);
        String folded = Normalizer.normalize(nfc.toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT), Normalizer.Form.NFC);
        return namespace + "/" + folded;
    }

    private static String executionMetadata(Path file) throws IOException {
        PosixFileAttributeView view = Files.getFileAttributeView(file, PosixFileAttributeView.class,
                LinkOption.NOFOLLOW_LINKS);
        if (view == null) return "unavailable";
        Set<PosixFilePermission> permissions = view.readAttributes().permissions();
        int mask = 0;
        if (permissions.contains(PosixFilePermission.OWNER_EXECUTE)) mask |= 1;
        if (permissions.contains(PosixFilePermission.GROUP_EXECUTE)) mask |= 2;
        if (permissions.contains(PosixFilePermission.OTHERS_EXECUTE)) mask |= 4;
        return EXECUTION_METADATA_CONTRACT + ":" + mask;
    }

    private static boolean isVersionControlDirectory(Path path) {
        Path name = path.getFileName();
        if (name == null) return false;
        return name.toString().equals(".git") || name.toString().equals(".hg") || name.toString().equals(".svn");
    }

    private static boolean isExcluded(Path path, Set<Path> exclusions) {
        for (Path excluded : exclusions) if (path.equals(excluded) || path.startsWith(excluded)) return true;
        return false;
    }

    static boolean isWindowsReservedName(String segment) {
        if (segment.chars().anyMatch(c -> c == '<' || c == '>' || c == '"' || c == '|' || c == '?' || c == '*'))
            return true;
        String base = segment;
        int extension = base.indexOf('.');
        if (extension >= 0) base = base.substring(0, extension);
        String upper = base.toUpperCase(Locale.ROOT);
        if (Set.of("CON", "PRN", "AUX", "NUL").contains(upper)) return true;
        if (upper.length() == 4 && (upper.startsWith("COM") || upper.startsWith("LPT"))) {
            char suffix = upper.charAt(3);
            return suffix >= '1' && suffix <= '9'
                    || suffix == '\u00b9' || suffix == '\u00b2' || suffix == '\u00b3';
        }
        return false;
    }

    private static boolean sameFileObservation(BasicFileAttributes first, BasicFileAttributes second) {
        return first.size() == second.size() && first.lastModifiedTime().equals(second.lastModifiedTime())
                && (first.fileKey() == null || second.fileKey() == null || first.fileKey().equals(second.fileKey()));
    }

    private static void writeText(MessageDigest digest, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        digest.update(bytes);
    }

    private static void writeRootNamespaces(MessageDigest digest, List<CanonicalRoot> roots) {
        digest.update((byte) 'R');
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(roots.size()).array());
        for (CanonicalRoot root : roots) writeText(digest, root.namespace());
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 is unavailable", impossible); }
    }
}
