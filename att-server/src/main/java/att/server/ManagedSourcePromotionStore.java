package att.server;

import att.server.api.source.SourceSnapshotLimits;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.DirectoryStream;
import java.nio.file.FileStore;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Uncalled Phase 3 store boundary for atomically promoting an approved capture.
 * This component has no JobStore, queue, Worker, or production wiring.
 */
final class ManagedSourcePromotionStore {
    static final String MANIFEST_VERSION = "att-managed-source-promotion/v1";
    private static final String JOB_ID_PATTERN = "J[A-F0-9]{16}";
    private static final String HANDLE_PATTERN = "M[a-f0-9]{32}";
    private static final Set<PosixFilePermission> PRIVATE_DIRECTORY = EnumSet.of(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);
    private static final Set<PosixFilePermission> PRIVATE_FILE = EnumSet.of(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
    private static final ConcurrentHashMap<Path, ReentrantLock> JVM_LOCKS = new ConcurrentHashMap<>();

    enum State { PREPARING, PENDING_DB, OWNED, QUARANTINED }

    record FinalizedCandidate(String jobId, String handle, String sourceDigest) { }

    record ManifestSnapshot(String jobId, String handle, String sourceDigest, State state,
                            String packageId, String packageRegistryRevision,
                            long packageRegistryGeneration, String globalConfigPath,
                            String environment, String serverVersion, String serverCommit,
                            String workerSchemaRegistryDigest, Instant expiresAt, String principal,
                            String executionFingerprint, String definitionDigest,
                            List<String> packageLogicalPaths, List<String> configLogicalPaths,
                            boolean managedTreePresent) {
        ManifestSnapshot {
            packageLogicalPaths = List.copyOf(packageLogicalPaths);
            configLogicalPaths = List.copyOf(configLogicalPaths);
        }
    }

    enum ManifestIssueKind { UNSAFE_ENTRY, INVALID_HANDLE, UNREADABLE_OR_INVALID }

    record ManifestIssue(String entryName, ManifestIssueKind kind) { }

    /**
     * Best-effort per-entry view for recovery tooling. Only validated manifests appear in
     * {@code manifests}; issues retain their on-disk entries and must never be treated as
     * absent, admissible, or safe to delete. Failure to enumerate the metadata directory
     * itself still fails the whole operation.
     */
    record ManifestEnumeration(List<ManifestSnapshot> manifests, List<ManifestIssue> issues) {
        ManifestEnumeration {
            manifests = List.copyOf(manifests);
            issues = List.copyOf(issues);
        }
    }

    private final Path root;
    private final Path stagingDirectory;
    private final Path managedDirectory;
    private final Path metadataDirectory;
    private final Path lockPath;
    private final ReentrantLock jvmLock;

    ManagedSourcePromotionStore(Path requestedRoot) throws IOException {
        Objects.requireNonNull(requestedRoot, "managed-source store root");
        Path requested = requestedRoot.toAbsolutePath().normalize();
        Path suppliedParent = requested.getParent();
        if (suppliedParent == null || Files.isSymbolicLink(suppliedParent)
                || !Files.isDirectory(suppliedParent, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Managed-source store parent is unavailable or unsafe");
        Path parent = suppliedParent.toRealPath();
        Path rootPath = parent.resolve(requested.getFileName());
        if (Files.exists(rootPath, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(rootPath) || !Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Managed-source store root is unsafe");
            verifyPrivateDirectory(rootPath);
        } else {
            try { Files.createDirectory(rootPath, privateDirectoryAttribute()); }
            catch (java.nio.file.FileAlreadyExistsException raced) {
                if (Files.isSymbolicLink(rootPath) || !Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS))
                    throw raced;
                verifyPrivateDirectory(rootPath);
            }
        }
        root = rootPath.toRealPath();
        stagingDirectory = root.resolve("staging");
        managedDirectory = root.resolve("managed");
        metadataDirectory = root.resolve("metadata");
        lockPath = root.resolve(".promotion.lock");
        createPrivateDirectory(stagingDirectory);
        createPrivateDirectory(managedDirectory);
        createPrivateDirectory(metadataDirectory);
        forceDirectoryStrict(root);
        forceDirectoryStrict(parent);
        jvmLock = JVM_LOCKS.computeIfAbsent(root, ignored -> new ReentrantLock());
    }

    /** Only the private store's staging directory is accepted by the promotion operation. */
    Path stagingParent() { return stagingDirectory; }

    /**
     * Durably promotes one already verified capture using one same-filesystem atomic rename.
     * The manifest becomes PENDING_DB before this method returns; it never claims DB ownership.
     */
    FinalizedCandidate promote(String jobId, JobSourceClosureStore.StagedSourceTrees staged,
                               LiveSourceIdentity.ValidatedExecutionIdentity approval,
                               ResolvedLiveSourceContext context, Clock clock) throws IOException {
        requireJobId(jobId);
        Objects.requireNonNull(staged, "staged source");
        Objects.requireNonNull(approval, "validated approval");
        Objects.requireNonNull(context, "trusted live context");
        Objects.requireNonNull(clock, "trusted clock");

        return withLock(() -> promoteLocked(jobId, staged, approval, context, clock));
    }

    private FinalizedCandidate promoteLocked(String jobId, JobSourceClosureStore.StagedSourceTrees staged,
                                             LiveSourceIdentity.ValidatedExecutionIdentity approval,
                                             ResolvedLiveSourceContext context, Clock clock) throws IOException {
        if (!staged.durableCapture)
            throw new IOException("Only a durably staged approved capture can be promoted");
        requireDigest(approval.sourceDigest());
        Path candidate = requirePrivateStagingChild(staged.directory);
        if (!candidate.equals(staged.directory.toAbsolutePath().normalize())
                || !Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Staged source is not an available private candidate");

        LiveSourceIdentity.verifyContextBinding(approval, context);
        LiveSourceIdentity.requireNotExpired(approval, clock.instant());
        LiveSourceIdentity.verifyCaptured(approval, staged.packageRoot, staged.configRoot, clock.instant());
        forceStagedDirectories(candidate);

        FileStore stagedFileStore = Files.getFileStore(candidate);
        FileStore managedFileStore = Files.getFileStore(managedDirectory);
        if (!stagedFileStore.equals(managedFileStore))
            throw new IOException("Atomic source promotion requires one verified filesystem");

        String handle;
        Path destination;
        do {
            handle = "M" + UUID.randomUUID().toString().replace("-", "");
            destination = managedDirectory.resolve(handle);
        } while (Files.exists(destination, LinkOption.NOFOLLOW_LINKS));

        ManifestSnapshot preparing = snapshot(jobId, handle, approval, State.PREPARING, false);
        writeManifest(preparing);
        boolean moved = false;
        try {
            Files.move(candidate, destination, StandardCopyOption.ATOMIC_MOVE);
            moved = true;
            forceDirectoryStrict(stagingDirectory);
            forceDirectoryStrict(managedDirectory);

            LiveSourceIdentity.verifyContextBinding(approval, context);
            LiveSourceIdentity.verifyCaptured(approval, destination.resolve("package"),
                    destination.resolve("config"), clock.instant());
            LiveSourceIdentity.requireNotExpired(approval, clock.instant());
            forceDirectoryStrict(destination);

            ManifestSnapshot pending = copyState(preparing, State.PENDING_DB, true);
            writeManifest(pending);
            return new FinalizedCandidate(jobId, handle, approval.sourceDigest());
        } catch (IOException | RuntimeException failure) {
            if (moved || Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                try { writeManifest(copyState(preparing, State.QUARANTINED, true)); }
                catch (IOException quarantineFailure) { failure.addSuppressed(quarantineFailure); }
            } else {
                try { Files.deleteIfExists(manifestPath(handle)); forceDirectoryStrict(metadataDirectory); }
                catch (IOException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            }
            if (failure instanceof IOException io) throw io;
            throw new IOException("Unable to promote the approved managed source", failure);
        }
    }

    /** Marks an ambiguous PENDING_DB candidate for conservative retention; never deletes its tree. */
    void quarantine(FinalizedCandidate candidate) throws IOException {
        Objects.requireNonNull(candidate, "candidate");
        withLock(() -> {
            ManifestSnapshot current = readManifestUnlocked(candidate.handle());
            requireCandidateMatches(candidate, current);
            if (current.state() != State.PENDING_DB && current.state() != State.PREPARING)
                throw new IOException("Only an unowned managed source can be quarantined here");
            writeManifest(copyState(current, State.QUARANTINED,
                    Files.isDirectory(managedDirectory.resolve(candidate.handle()), LinkOption.NOFOLLOW_LINKS)));
            return null;
        });
    }

    ManifestSnapshot inspect(String handle) throws IOException {
        requireHandle(handle);
        return withLock(() -> readManifestUnlocked(handle));
    }

    ManifestEnumeration listManifests() throws IOException {
        return withLock(() -> {
            List<Path> files = new ArrayList<>();
            List<ManifestIssue> issues = new ArrayList<>();
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(metadataDirectory, "*.json")) {
                for (Path entry : entries) {
                    String filename = entry.getFileName().toString();
                    try {
                        if (Files.isSymbolicLink(entry)
                                || !Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                            issues.add(new ManifestIssue(filename, ManifestIssueKind.UNSAFE_ENTRY));
                            continue;
                        }
                        files.add(entry);
                    } catch (SecurityException inaccessible) {
                        issues.add(new ManifestIssue(filename, ManifestIssueKind.UNSAFE_ENTRY));
                    }
                }
            }
            files.sort(Comparator.comparing(path -> path.getFileName().toString()));
            List<ManifestSnapshot> snapshots = new ArrayList<>(files.size());
            for (Path file : files) {
                String filename = file.getFileName().toString();
                String handle = filename.substring(0, filename.length() - ".json".length());
                try {
                    requireHandle(handle);
                } catch (IOException invalidHandle) {
                    issues.add(new ManifestIssue(filename, ManifestIssueKind.INVALID_HANDLE));
                    continue;
                }
                try {
                    snapshots.add(readManifestUnlocked(handle));
                } catch (IOException | SecurityException unreadable) {
                    issues.add(new ManifestIssue(filename, ManifestIssueKind.UNREADABLE_OR_INVALID));
                }
            }
            return new ManifestEnumeration(snapshots, issues);
        });
    }

    private ManifestSnapshot readManifestUnlocked(String handle) throws IOException {
        Path path = manifestPath(handle);
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                || Files.size(path) > SourceSnapshotLimits.MAX_METADATA_BYTES)
            throw new IOException("Managed-source promotion metadata is unavailable");
        verifyPrivateFile(path);
        JsonNode node = ServerRuntime.JSON.readTree(Files.readAllBytes(path));
        if (node == null || !MANIFEST_VERSION.equals(requiredText(node, "schemaVersion"))
                || !handle.equals(requiredText(node, "handle")))
            throw new IOException("Managed-source promotion metadata version or key is invalid");
        String jobId = requiredText(node, "jobId");
        requireJobId(jobId);
        String sourceDigest = requiredText(node, "sourceDigest");
        requireDigest(sourceDigest);
        State state;
        try { state = State.valueOf(requiredText(node, "state")); }
        catch (IllegalArgumentException invalid) { throw new IOException("Managed-source promotion state is invalid", invalid); }
        long generation = requiredLong(node, "packageRegistryGeneration");
        Instant expiresAt;
        try { expiresAt = Instant.parse(requiredText(node, "expiresAt")); }
        catch (DateTimeParseException invalid) { throw new IOException("Managed-source approval expiry is invalid", invalid); }
        List<String> packagePaths = readPaths(node, "packageLogicalPaths");
        List<String> configPaths = readPaths(node, "configLogicalPaths");
        Path finalTree = managedDirectory.resolve(handle);
        boolean treePresent = Files.exists(finalTree, LinkOption.NOFOLLOW_LINKS);
        if (treePresent && (Files.isSymbolicLink(finalTree)
                || !Files.isDirectory(finalTree, LinkOption.NOFOLLOW_LINKS)))
            throw new IOException("Managed-source candidate path is unsafe");
        return new ManifestSnapshot(jobId, handle, sourceDigest, state,
                requiredText(node, "packageId"), requiredText(node, "packageRegistryRevision"), generation,
                requiredText(node, "globalConfigPath"), requiredText(node, "environment"),
                requiredText(node, "serverVersion"), optionalText(node, "serverCommit"),
                optionalText(node, "workerSchemaRegistryDigest"), expiresAt,
                requiredText(node, "principal"), requiredText(node, "executionFingerprint"),
                requiredText(node, "definitionDigest"), packagePaths, configPaths, treePresent);
    }

    private void writeManifest(ManifestSnapshot manifest) throws IOException {
        ObjectNode node = ServerRuntime.JSON.createObjectNode();
        node.put("schemaVersion", MANIFEST_VERSION);
        node.put("handle", manifest.handle());
        node.put("jobId", manifest.jobId());
        node.put("sourceDigest", manifest.sourceDigest());
        node.put("state", manifest.state().name());
        node.put("packageId", manifest.packageId());
        node.put("packageRegistryRevision", manifest.packageRegistryRevision());
        node.put("packageRegistryGeneration", manifest.packageRegistryGeneration());
        node.put("globalConfigPath", manifest.globalConfigPath());
        node.put("environment", manifest.environment());
        node.put("serverVersion", manifest.serverVersion());
        node.put("serverCommit", manifest.serverCommit());
        node.put("workerSchemaRegistryDigest", manifest.workerSchemaRegistryDigest());
        node.put("expiresAt", manifest.expiresAt().toString());
        node.put("principal", manifest.principal());
        node.put("executionFingerprint", manifest.executionFingerprint());
        node.put("definitionDigest", manifest.definitionDigest());
        ArrayNode packagePaths = node.putArray("packageLogicalPaths");
        manifest.packageLogicalPaths().forEach(packagePaths::add);
        ArrayNode configPaths = node.putArray("configLogicalPaths");
        manifest.configLogicalPaths().forEach(configPaths::add);
        byte[] bytes = ServerRuntime.JSON.writeValueAsBytes(node);
        if (bytes.length > SourceSnapshotLimits.MAX_METADATA_BYTES)
            throw new IOException("Managed-source promotion metadata exceeds its size limit");

        Path target = manifestPath(manifest.handle());
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) verifyPrivateFile(target);
        Path temporary = metadataDirectory.resolve(manifest.handle() + ".tmp-"
                + UUID.randomUUID().toString().replace("-", ""));
        try {
            Files.createFile(temporary, privateFileAttribute());
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            verifyPrivateFile(temporary);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            forceDirectoryStrict(metadataDirectory);
        } catch (IOException failure) {
            try { Files.deleteIfExists(temporary); }
            catch (IOException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            throw failure;
        }
    }

    private Path requirePrivateStagingChild(Path supplied) throws IOException {
        if (supplied == null || Files.isSymbolicLink(supplied))
            throw new IOException("Staged source is not under the managed private staging root");
        Path candidate = supplied.toAbsolutePath().normalize();
        if (!stagingDirectory.equals(candidate.getParent()) || !candidate.startsWith(stagingDirectory)
                || !candidate.toRealPath().equals(candidate))
            throw new IOException("Staged source is not under the managed private staging root");
        verifyPrivateDirectory(candidate);
        return candidate;
    }

    private Path manifestPath(String handle) throws IOException {
        requireHandle(handle);
        return metadataDirectory.resolve(handle + ".json");
    }

    private <T> T withLock(IoOperation<T> operation) throws IOException {
        jvmLock.lock();
        try {
            ensureLockFile();
            try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.READ,
                    StandardOpenOption.WRITE); FileLock ignored = channel.lock()) {
                return operation.run();
            }
        } finally { jvmLock.unlock(); }
    }

    private void ensureLockFile() throws IOException {
        boolean created = false;
        if (!Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS)) {
            try { Files.createFile(lockPath, privateFileAttribute()); created = true; }
            catch (java.nio.file.FileAlreadyExistsException raced) { /* another process created it */ }
        }
        verifyPrivateFile(lockPath);
        if (created) forceDirectoryStrict(root);
    }

    private ManifestSnapshot snapshot(String jobId, String handle,
                                      LiveSourceIdentity.ValidatedExecutionIdentity approval,
                                      State state, boolean treePresent) {
        return new ManifestSnapshot(jobId, handle, approval.sourceDigest(), state, approval.packageId(),
                approval.packageRegistryRevision(), approval.packageRegistryGeneration(),
                approval.globalConfigPath(), approval.environment(), approval.serverVersion(),
                approval.serverCommit() == null ? "" : approval.serverCommit(),
                approval.workerSchemaRegistryDigest() == null ? "" : approval.workerSchemaRegistryDigest(),
                approval.expiresAt(), approval.principal(),
                approval.executionFingerprint(), approval.definitionDigest(), approval.packageLogicalPaths(),
                approval.configLogicalPaths(), treePresent);
    }

    private static ManifestSnapshot copyState(ManifestSnapshot source, State state, boolean treePresent) {
        return new ManifestSnapshot(source.jobId(), source.handle(), source.sourceDigest(), state,
                source.packageId(), source.packageRegistryRevision(), source.packageRegistryGeneration(),
                source.globalConfigPath(), source.environment(), source.serverVersion(), source.serverCommit(),
                source.workerSchemaRegistryDigest(), source.expiresAt(), source.principal(),
                source.executionFingerprint(), source.definitionDigest(), source.packageLogicalPaths(),
                source.configLogicalPaths(), treePresent);
    }

    private static List<String> readPaths(JsonNode node, String name) throws IOException {
        JsonNode pathsNode = node.get(name);
        if (pathsNode == null || !pathsNode.isArray()) throw new IOException("Managed-source logical paths are invalid");
        List<String> paths = new ArrayList<>();
        for (JsonNode path : pathsNode) {
            if (!path.isTextual()) throw new IOException("Managed-source logical paths are invalid");
            paths.add(path.asText());
        }
        try { return LiveSourceIdentity.validateLogicalPaths(paths, false); }
        catch (RuntimeException invalid) { throw new IOException("Managed-source logical paths are invalid", invalid); }
    }

    private static String requiredText(JsonNode node, String field) throws IOException {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank())
            throw new IOException("Managed-source metadata field is invalid: " + field);
        return value.asText();
    }

    private static String optionalText(JsonNode node, String field) throws IOException {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual())
            throw new IOException("Managed-source metadata field is invalid: " + field);
        return value.asText();
    }

    private static long requiredLong(JsonNode node, String field) throws IOException {
        JsonNode value = node.get(field);
        if (value == null || !value.canConvertToLong() || value.asLong() < 0)
            throw new IOException("Managed-source metadata field is invalid: " + field);
        return value.asLong();
    }

    private static void requireCandidateMatches(FinalizedCandidate candidate, ManifestSnapshot manifest)
            throws IOException {
        requireJobId(candidate.jobId());
        requireHandle(candidate.handle());
        requireDigest(candidate.sourceDigest());
        if (!candidate.jobId().equals(manifest.jobId()) || !candidate.handle().equals(manifest.handle())
                || !MessageDigest.isEqual(candidate.sourceDigest().getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                manifest.sourceDigest().getBytes(java.nio.charset.StandardCharsets.US_ASCII)))
            throw new IOException("Managed-source handle does not match its Job ownership binding");
    }

    private static void validateAndForceStagedDirectories(Path tree) throws IOException {
        if (Files.isSymbolicLink(tree) || !Files.isDirectory(tree, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Staged source tree is unsafe");
        Files.walkFileTree(tree, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs)
                    throws IOException {
                if (attrs.isSymbolicLink() || !attrs.isDirectory())
                    throw new IOException("Staged source directory is unsafe");
                verifyPrivateDirectory(directory);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (attrs.isSymbolicLink() || !attrs.isRegularFile() || Files.isSymbolicLink(file))
                    throw new IOException("Staged source file is unsafe");
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path directory, IOException error) throws IOException {
                if (error != null) throw error;
                forceDirectoryStrict(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    static void forceStagedDirectories(Path tree) throws IOException {
        validateAndForceStagedDirectories(tree);
    }

    static void forceDirectoryStrict(Path directory) throws IOException {
        if (directory == null || Files.isSymbolicLink(directory)
                || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Managed-source directory could not be synchronized");
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) { channel.force(true); }
    }

    private static void createPrivateDirectory(Path path) throws IOException {
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Managed-source store directory is unsafe");
            verifyPrivateDirectory(path);
        } else {
            try { Files.createDirectory(path, privateDirectoryAttribute()); }
            catch (java.nio.file.FileAlreadyExistsException raced) {
                if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) throw raced;
                verifyPrivateDirectory(path);
            }
        }
    }

    private static void verifyPrivateDirectory(Path path) throws IOException {
        try {
            if (!Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS).equals(PRIVATE_DIRECTORY))
                throw new IOException("Managed-source directory permissions are not private");
        } catch (UnsupportedOperationException unsupported) {
            throw new IOException("Private managed-source directory permissions are unavailable", unsupported);
        }
    }

    private static void verifyPrivateFile(Path path) throws IOException {
        if (path == null || Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Managed-source metadata file is unsafe");
        try {
            if (!Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS).equals(PRIVATE_FILE))
                throw new IOException("Managed-source file permissions are not private");
        } catch (UnsupportedOperationException unsupported) {
            throw new IOException("Private managed-source file permissions are unavailable", unsupported);
        }
    }

    private static FileAttribute<Set<PosixFilePermission>> privateDirectoryAttribute() {
        return PosixFilePermissions.asFileAttribute(PRIVATE_DIRECTORY);
    }

    private static FileAttribute<Set<PosixFilePermission>> privateFileAttribute() {
        return PosixFilePermissions.asFileAttribute(PRIVATE_FILE);
    }

    private static void requireJobId(String jobId) throws IOException {
        if (jobId == null || !jobId.matches(JOB_ID_PATTERN)) throw new IOException("Invalid managed-source Job id");
    }

    private static void requireHandle(String handle) throws IOException {
        if (handle == null || !handle.matches(HANDLE_PATTERN)) throw new IOException("Invalid managed-source handle");
    }

    private static void requireDigest(String digest) throws IOException {
        if (digest == null || !digest.matches("[a-f0-9]{64}"))
            throw new IOException("Invalid approved source digest");
    }

    @FunctionalInterface private interface IoOperation<T> { T run() throws IOException; }
}
