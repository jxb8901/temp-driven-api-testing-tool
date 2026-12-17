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
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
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
 * Per-Job source store for atomically promoting an approved capture and acknowledging
 * durable ownership after an exact H2 readback. ServerRuntime calls this store for its
 * default-off, package-allowlisted managed Case RUN path; ownership verification here
 * remains separate from queue admission, Worker isolation, and process cleanup.
 */
final class ManagedSourcePromotionStore {
    static final String MANIFEST_VERSION = "att-managed-source-promotion/v3";
    private static final String LEGACY_MANIFEST_VERSION = "att-managed-source-promotion/v1";
    private static final String PREVIOUS_MANIFEST_VERSION = "att-managed-source-promotion/v2";
    static final String FILE_PLANS_NAME = "file-plans.bin";
    /** Mirrors the staging bound in JobSourceClosureStore for approved compiled plans. */
    static final long MAX_FILE_PLANS_BYTES = 128L * 1024L * 1024L;
    /** Recorded absence of compiled plans; distinct from a legacy unknown identity. */
    static final long FILE_PLANS_ABSENT = -1L;
    /** Legacy manifest/binding predates plan identity; managed use must fail closed. */
    static final long FILE_PLANS_UNKNOWN = -2L;
    private static final String JOB_ID_PATTERN = "J[A-F0-9]{16}";
    private static final String HANDLE_PATTERN = "M[a-f0-9]{32}";
    private static final String DIGEST_PATTERN = "[a-f0-9]{64}";
    private static final Set<PosixFilePermission> PRIVATE_DIRECTORY = EnumSet.of(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);
    private static final Set<PosixFilePermission> PRIVATE_FILE = EnumSet.of(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
    private static final ConcurrentHashMap<Path, ReentrantLock> JVM_LOCKS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Path, ReentrantLock> CAPACITY_JVM_LOCKS = new ConcurrentHashMap<>();

    /** Narrow deterministic fault point for testing an interrupted manifest deletion. */
    @FunctionalInterface
    interface ReleaseCleanupObserver {
        void beforeManifestDelete(Path manifestFile) throws IOException;
    }

    static final long DEFAULT_MAX_STORE_BYTES = 32L * 1024L * 1024L * 1024L;
    static final long DEFAULT_MAX_STORE_FILES = 250_000L;
    private static final String CAPACITY_ERROR_CODE = "ATT-SOURCE-STORE-CAPACITY";

    static final class ManagedSourceCapacityException extends IOException {
        final String code = CAPACITY_ERROR_CODE;
        ManagedSourceCapacityException(String message) { super(message); }
        ManagedSourceCapacityException(String message, Throwable cause) { super(message,cause); }
    }

    private record StoreUsage(long bytes,long files) { }

    static final class CaptureReservation implements AutoCloseable {
        private final ReentrantLock capacityJvmLock;
        private final FileChannel channel;
        private final FileLock fileLock;
        private final Thread owner;
        private boolean closed;
        private CaptureReservation(ReentrantLock capacityJvmLock,FileChannel channel,FileLock fileLock) {
            this.capacityJvmLock=capacityJvmLock;this.channel=channel;this.fileLock=fileLock;this.owner=Thread.currentThread();
        }
        @Override public void close() throws IOException {
            if(closed)return;
            if(Thread.currentThread()!=owner)
                throw new IllegalStateException("Managed-source capacity reservation must close on its owner thread");
            closed=true;
            IOException failure=null;
            try {if(fileLock.isValid())fileLock.release();}
            catch(IOException releaseFailure){failure=releaseFailure;}
            try {channel.close();}
            catch(IOException closeFailure){if(failure==null)failure=closeFailure;else failure.addSuppressed(closeFailure);}
            finally {capacityJvmLock.unlock();}
            if(failure!=null)throw failure;
        }
    }

    enum State { PREPARING, PENDING_DB, OWNED, RELEASING, RELEASED, QUARANTINED }

    /**
     * Promoted candidate. {@code filePlansSha256}/{@code filePlansSize} are the approved
     * compiled File-expression plan identity captured from the staged bytes at promotion;
     * a null digest with {@link #FILE_PLANS_ABSENT} records that no plans were approved.
     */
    record FinalizedCandidate(String jobId, String handle, String sourceDigest,
                              String filePlansSha256, long filePlansSize) {
        FinalizedCandidate {
            validateFilePlansIdentity(filePlansSha256, filePlansSize, false);
        }
    }

    /** Exact intent shared with H2; the intent digest is not a second source-content digest. */
    record OwnershipIntent(String jobId, String handle, String sourceDigest,
                           String admissionIntentDigest, String executionFingerprint,
                           String definitionDigest, String filePlansSha256, long filePlansSize) {
        OwnershipIntent {
            validateOwnershipIdentity(jobId, handle, sourceDigest, admissionIntentDigest,
                    executionFingerprint, definitionDigest);
            validateFilePlansIdentity(filePlansSha256, filePlansSize, false);
        }
    }

    /**
     * Returned only after exact durable H2 BOUND readback and a matching validated source
     * manifest/approval. Recompute the admission intent and definition from the persisted Job,
     * match its source binding to the manifest, and derive the execution fingerprint from that
     * independently validated approval evidence. Never copy expected fields from the intent.
     * If the cross-store links cannot be established, lookup must return UNKNOWN.
     */
    record DurableOwnershipProof(String jobId, String handle, String sourceDigest,
                                 String admissionIntentDigest, String executionFingerprint,
                                 String definitionDigest, String filePlansSha256, long filePlansSize) {
        DurableOwnershipProof {
            validateOwnershipIdentity(jobId, handle, sourceDigest, admissionIntentDigest,
                    executionFingerprint, definitionDigest);
            validateFilePlansIdentity(filePlansSha256, filePlansSize, true);
        }
    }

    enum DurableOwnershipState { BOUND, RELEASED, ABSENT_CONFIRMED, UNKNOWN, CONFLICT }

    record DurableOwnershipLookup(DurableOwnershipState state, DurableOwnershipProof proof) {
        DurableOwnershipLookup {
            Objects.requireNonNull(state, "durable ownership lookup state");
            if ((state == DurableOwnershipState.BOUND || state == DurableOwnershipState.RELEASED) != (proof != null))
                throw new IllegalArgumentException("Only exact durable BOUND or RELEASED state carries an ownership proof");
        }
    }

    interface DurableOwnershipPort {
        /**
         * Read the exact Job row. ABSENT_CONFIRMED is permitted only when the authoritative
         * H2 query confirms no Job row; legacy, conflicting, invalid, and failed reads are UNKNOWN.
         * A BOUND proof must recompute the admission intent and definition from the row, then
         * cross-check the source binding and independently validated execution fingerprint against
         * the durable manifest/approval. Implementations must not copy expected fields from this
         * argument without checking both durable records.
         */
        DurableOwnershipLookup lookup(OwnershipIntent intent) throws Exception;

        /** Called only after lookup returned ABSENT_CONFIRMED and approval is still fresh. */
        DurableOwnershipLookup commitIfAbsentAndReadBound(OwnershipIntent intent) throws Exception;
    }

    /** Final result only; it grants no queue or Worker dispatch capability. */
    record OwnershipAcknowledgement(OwnershipIntent intent) {
        OwnershipAcknowledgement { Objects.requireNonNull(intent, "acknowledged intent"); }
    }

    /** Unforgeable outside this store; consumed synchronously while its lock protects the manifest. */
    static final class VerifiedOwnedCapture {
        private final OwnershipIntent intent;

        private VerifiedOwnedCapture(OwnershipIntent intent) { this.intent = intent; }

        boolean matches(LiveSourceIdentity.ValidatedExecutionIdentity approval) {
            return approval != null && intent.sourceDigest().equals(approval.sourceDigest())
                    && intent.executionFingerprint().equals(approval.executionFingerprint())
                    && intent.definitionDigest().equals(approval.definitionDigest());
        }
    }

    record ManifestSnapshot(String jobId, String handle, String sourceDigest, State state,
                            String packageId, String packageRegistryRevision,
                            long packageRegistryGeneration, String globalConfigPath,
                            String environment, String serverVersion, String serverCommit,
                            String workerSchemaRegistryDigest, Instant expiresAt, String principal,
                            String executionFingerprint, String definitionDigest,
                            String admissionIntentDigest,
                            List<String> packageLogicalPaths, List<String> configLogicalPaths,
                            boolean managedTreePresent, String filePlansSha256, long filePlansSize,
                            boolean filePlansIdentityRecorded) {
        ManifestSnapshot {
            packageLogicalPaths = List.copyOf(packageLogicalPaths);
            configLogicalPaths = List.copyOf(configLogicalPaths);
            validateFilePlansIdentity(filePlansSha256, filePlansSize, !filePlansIdentityRecorded);
            if (!filePlansIdentityRecorded && (filePlansSha256 != null || filePlansSize != FILE_PLANS_UNKNOWN))
                throw new IllegalArgumentException("Unrecorded file-plan identity must remain unknown");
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
    private final Path capacityLockPath;
    private final ReentrantLock jvmLock;
    private final ReentrantLock capacityJvmLock;
    private final ReleaseCleanupObserver releaseCleanupObserver;
    private final long maximumStoreBytes;
    private final long maximumStoreFiles;
    /**
     * Handles whose promote-to-H2 admission is still live in this process. H2 opens the
     * data directory exclusively, so one Server process owns this store; a crash drops
     * the map and startup may reclaim the abandoned candidate.
     */
    private final ConcurrentHashMap<String, Boolean> inFlightAdmissions = new ConcurrentHashMap<>();

    /** Managed execution requires POSIX private modes and directory synchronization. */
    static boolean storageSupported(Path parent) {
        if (parent == null) return false;
        try {
            Path directory = parent.toAbsolutePath().normalize();
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return false;
            Files.getPosixFilePermissions(directory, LinkOption.NOFOLLOW_LINKS);
            forceDirectoryStrict(directory);
            return true;
        } catch (IOException | UnsupportedOperationException | SecurityException unsupported) {
            return false;
        }
    }

    ManagedSourcePromotionStore(Path requestedRoot) throws IOException {
        this(requestedRoot, ignored -> { }, DEFAULT_MAX_STORE_BYTES, DEFAULT_MAX_STORE_FILES);
    }

    ManagedSourcePromotionStore(Path requestedRoot, ReleaseCleanupObserver releaseCleanupObserver)
            throws IOException {
        this(requestedRoot,releaseCleanupObserver,DEFAULT_MAX_STORE_BYTES,DEFAULT_MAX_STORE_FILES);
    }

    ManagedSourcePromotionStore(Path requestedRoot, ReleaseCleanupObserver releaseCleanupObserver,
                                long maximumStoreBytes,long maximumStoreFiles) throws IOException {
        if(maximumStoreBytes<SourceSnapshotLimits.MAX_METADATA_BYTES
                ||maximumStoreFiles<1)
            throw new IllegalArgumentException("Managed-source aggregate limits are too small");
        this.maximumStoreBytes=maximumStoreBytes;
        this.maximumStoreFiles=maximumStoreFiles;
        Objects.requireNonNull(requestedRoot, "managed-source store root");
        this.releaseCleanupObserver=Objects.requireNonNull(releaseCleanupObserver,"release cleanup observer");
        Path requested = requestedRoot.toAbsolutePath().normalize();
        Path suppliedParent = requested.getParent();
        if (suppliedParent == null || Files.isSymbolicLink(suppliedParent)
                || !Files.isDirectory(suppliedParent, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Managed-source store parent is unavailable or unsafe");
        Path parent = suppliedParent.toRealPath();
        Path rootPath = parent.resolve(requested.getFileName());
        UserPrincipal serviceOwner = currentServiceOwner(parent);
        initializeStoreDirectory(rootPath, serviceOwner);
        root = rootPath.toRealPath();
        if (!root.equals(rootPath)) throw new IOException("Managed-source store root is not canonical");
        stagingDirectory = root.resolve("staging");
        managedDirectory = root.resolve("managed");
        metadataDirectory = root.resolve("metadata");
        lockPath = root.resolve(".promotion.lock");
        capacityLockPath = root.resolve(".capture-capacity.lock");
        initializeStoreDirectory(stagingDirectory, serviceOwner);
        initializeStoreDirectory(managedDirectory, serviceOwner);
        initializeStoreDirectory(metadataDirectory, serviceOwner);
        forceDirectoryStrict(root);
        forceDirectoryStrict(parent);
        jvmLock = JVM_LOCKS.computeIfAbsent(root, ignored -> new ReentrantLock());
        capacityJvmLock = CAPACITY_JVM_LOCKS.computeIfAbsent(root, ignored -> new ReentrantLock());
    }

    /**
     * Serializes aggregate-capacity admission across this process and other Server processes
     * using the same store. The caller holds the reservation through staging and atomic promotion;
     * existing owned, quarantined, and orphaned files are measured before new bytes are copied.
     */
    CaptureReservation reserveCapture(long expectedBytes,long expectedFiles) throws IOException {
        if(expectedBytes<0||expectedFiles<0)
            throw new IllegalArgumentException("Managed-source capture estimate is invalid");
        capacityJvmLock.lock();
        FileChannel channel=null;
        FileLock fileLock=null;
        try {
            ensureCapacityLockFile();
            channel=FileChannel.open(capacityLockPath,StandardOpenOption.READ,StandardOpenOption.WRITE);
            fileLock=channel.lock();
            StoreUsage usage=measureStoreUsage();
            long reserveBytes;
            long reserveFiles;
            try {
                reserveBytes=Math.addExact(expectedBytes,SourceSnapshotLimits.MAX_METADATA_BYTES);
                reserveFiles=Math.addExact(expectedFiles,1L);
            } catch(ArithmeticException overflow) {
                throw new ManagedSourceCapacityException("Managed-source capture exceeds the configured aggregate capacity",overflow);
            }
            if(reserveBytes>maximumStoreBytes||reserveFiles>maximumStoreFiles
                    ||usage.bytes()>maximumStoreBytes-reserveBytes
                    ||usage.files()>maximumStoreFiles-reserveFiles)
                throw new ManagedSourceCapacityException("Managed source storage is at capacity; no Job was admitted. "
                        +"Let active Jobs finish or have an administrator reconcile retained candidates, then retry.");
            return new CaptureReservation(capacityJvmLock,channel,fileLock);
        } catch(IOException|RuntimeException failure) {
            if(fileLock!=null)try{fileLock.release();}catch(IOException releaseFailure){failure.addSuppressed(releaseFailure);}
            if(channel!=null)try{channel.close();}catch(IOException closeFailure){failure.addSuppressed(closeFailure);}
            capacityJvmLock.unlock();
            throw failure;
        }
    }

    private void ensureCapacityLockFile() throws IOException {
        if(!Files.exists(capacityLockPath,LinkOption.NOFOLLOW_LINKS)) {
            try {Files.createFile(capacityLockPath,privateFileAttribute());}
            catch(java.nio.file.FileAlreadyExistsException raced) {verifyPrivateFile(capacityLockPath);}
            forceDirectoryStrict(root);
        } else verifyPrivateFile(capacityLockPath);
    }

    private StoreUsage measureStoreUsage() throws IOException {
        long[] usage={0L,0L};
        try {
            for(Path directory:List.of(stagingDirectory,managedDirectory,metadataDirectory)) {
                if(Files.isSymbolicLink(directory)||!Files.isDirectory(directory,LinkOption.NOFOLLOW_LINKS))
                    throw new ManagedSourceCapacityException("Managed-source storage could not be safely measured");
                verifyPrivateDirectory(directory);
                Files.walkFileTree(directory,new SimpleFileVisitor<>() {
                    @Override public FileVisitResult preVisitDirectory(Path path,BasicFileAttributes attrs)
                            throws IOException {
                        if(attrs.isSymbolicLink()||!attrs.isDirectory()||Files.isSymbolicLink(path))
                            throw new ManagedSourceCapacityException("Managed-source storage contains an unsafe directory");
                        return FileVisitResult.CONTINUE;
                    }
                    @Override public FileVisitResult visitFile(Path path,BasicFileAttributes attrs) throws IOException {
                        if(attrs.isSymbolicLink()||!attrs.isRegularFile()||Files.isSymbolicLink(path))
                            throw new ManagedSourceCapacityException("Managed-source storage contains an unsafe entry");
                        try {
                            usage[0]=Math.addExact(usage[0],attrs.size());
                            usage[1]=Math.addExact(usage[1],1L);
                        } catch(ArithmeticException overflow) {
                            throw new ManagedSourceCapacityException("Managed-source usage cannot be measured safely",overflow);
                        }
                        return FileVisitResult.CONTINUE;
                    }
                });
            }
        } catch(ManagedSourceCapacityException bounded) { throw bounded; }
        catch(IOException|SecurityException unavailable) {
            throw new ManagedSourceCapacityException(
                    "Managed-source capacity could not be verified; no Job was admitted.",unavailable);
        }
        return new StoreUsage(usage[0],usage[1]);
    }

    private void ensurePromotionCapacity() throws IOException {
        StoreUsage usage=measureStoreUsage();
        if(usage.bytes()>maximumStoreBytes-SourceSnapshotLimits.MAX_METADATA_BYTES
                ||usage.files()>=maximumStoreFiles)
            throw new ManagedSourceCapacityException("Managed source storage is at capacity; no Job was admitted. "
                    +"Let active Jobs finish or have an administrator reconcile retained candidates, then retry.");
    }

    /** Only the private store's staging directory is accepted by the promotion operation. */
    Path stagingParent() { return stagingDirectory; }

    /** Canonical managed-store root used by later trusted Worker resolution. */
    Path storeRoot() { return root; }

    /**
     * Returns the canonical owned tree for one handle after the manifest is {@code OWNED}.
     * This path is store-derived; callers must still prove H2 ownership and captured integrity
     * before treating it as Worker authority.
     */
    Path ownedManagedTree(String handle) throws IOException {
        requireHandle(handle);
        return withLock(() -> {
            ManifestSnapshot manifest = readManifestUnlocked(handle);
            if (manifest.state() != State.OWNED)
                throw new IOException("Managed source is not durably owned");
            Path tree = managedDirectory.resolve(handle);
            if (Files.isSymbolicLink(tree) || !Files.isDirectory(tree, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Owned managed-source tree is unavailable");
            return tree.toRealPath();
        });
    }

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

    /**
     * Promotes a capture and holds an in-flight admission fence on the new handle until
     * {@link #endAdmission(FinalizedCandidate)}. Periodic and capacity-triggered cleanup
     * must not treat a missing H2 row as abandonment while this fence is held.
     */
    FinalizedCandidate promoteForAdmission(String jobId, JobSourceClosureStore.StagedSourceTrees staged,
                                           LiveSourceIdentity.ValidatedExecutionIdentity approval,
                                           ResolvedLiveSourceContext context, Clock clock) throws IOException {
        requireJobId(jobId);
        Objects.requireNonNull(staged, "staged source");
        Objects.requireNonNull(approval, "validated approval");
        Objects.requireNonNull(context, "trusted live context");
        Objects.requireNonNull(clock, "trusted clock");

        return withLock(() -> {
            FinalizedCandidate candidate = promoteLocked(jobId, staged, approval, context, clock);
            if (inFlightAdmissions.putIfAbsent(candidate.handle(), Boolean.TRUE) != null)
                throw new IOException("Managed-source admission fence is already held");
            return candidate;
        });
    }

    /** Releases the in-flight admission fence after H2 commit or an explicit abort. */
    void endAdmission(FinalizedCandidate candidate) {
        if (candidate == null || candidate.handle() == null) return;
        inFlightAdmissions.remove(candidate.handle());
    }

    private boolean admissionInFlight(String handle) {
        return handle != null && inFlightAdmissions.containsKey(handle);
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
        FilePlansIdentity filePlans = captureFilePlansIdentity(candidate);
        ensurePromotionCapacity();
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

        ManifestSnapshot preparing = snapshot(jobId, handle, approval, State.PREPARING, false, filePlans);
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
            requireFilePlansIdentity(destination, filePlans.sha256(), filePlans.size());
            LiveSourceIdentity.requireNotExpired(approval, clock.instant());
            forceDirectoryStrict(destination);

            ManifestSnapshot pending = copyState(preparing, State.PENDING_DB, true);
            writeManifest(pending);
            return new FinalizedCandidate(jobId, handle, approval.sourceDigest(),
                    filePlans.sha256(), filePlans.size());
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

    /**
     * Acknowledges ownership only after the exact H2 row is durably BOUND and the matching
     * OWNED manifest has been atomically written and read back. The H2 port runs under the
     * same JVM/OS store lock and must not call back into this store. An I/O failure leaves the
     * candidate retained as PENDING_DB or OWNED; callers must not dispatch on an exception.
     */
    OwnershipAcknowledgement acknowledgeOwnership(FinalizedCandidate candidate,
            LiveSourceIdentity.ValidatedExecutionIdentity approval, ResolvedLiveSourceContext context,
            String admissionIntentDigest, Clock clock, DurableOwnershipPort h2) throws IOException {
        Objects.requireNonNull(candidate, "candidate");
        Objects.requireNonNull(approval, "validated approval");
        Objects.requireNonNull(context, "trusted live context");
        Objects.requireNonNull(clock, "trusted clock");
        Objects.requireNonNull(h2, "durable H2 ownership port");
        OwnershipIntent intent = new OwnershipIntent(candidate.jobId(), candidate.handle(),
                candidate.sourceDigest(), admissionIntentDigest, approval.executionFingerprint(),
                approval.definitionDigest(), candidate.filePlansSha256(), candidate.filePlansSize());
        return withLock(() -> {
            ManifestSnapshot current = readManifestUnlocked(intent.handle());
            requireCandidateMatches(candidate, current);
            requireManifestMatchesApproval(current, approval);
            if (!current.filePlansIdentityRecorded())
                throw new IOException("Managed-source file-plan identity was not durably recorded");
            if (current.state() == State.PENDING_DB) {
                DurableOwnershipLookup lookup = invokeOwnershipPort(
                        () -> h2.lookup(intent), "Existing Job ownership could not be read safely");
                if (lookup == null) throw new IOException("H2 ownership lookup returned no result");
                if (lookup.state() == DurableOwnershipState.BOUND) {
                    requireDurableProof(intent, lookup.proof());
                    verifyCapturedTree(current, intent, approval);
                    DurableOwnershipLookup recovered = invokeOwnershipPort(
                            () -> h2.commitIfAbsentAndReadBound(intent),
                            "Durable Job ownership could not be confirmed");
                    requireBoundLookup(intent, recovered);
                } else if (lookup.state() == DurableOwnershipState.ABSENT_CONFIRMED) {
                    requireManagedTree(current, intent);
                    LiveSourceIdentity.verifyContextBinding(approval, context);
                    LiveSourceIdentity.verifyCaptured(approval,
                            managedDirectory.resolve(intent.handle()).resolve("package"),
                            managedDirectory.resolve(intent.handle()).resolve("config"), clock.instant());
                    requireFilePlansIdentity(managedDirectory.resolve(intent.handle()),
                            intent.filePlansSha256(), intent.filePlansSize());
                    LiveSourceIdentity.requireNotExpired(approval, clock.instant());
                    DurableOwnershipLookup committed = invokeOwnershipPort(
                            () -> h2.commitIfAbsentAndReadBound(intent),
                            "Durable Job ownership could not be confirmed");
                    if (committed != null && committed.state() == DurableOwnershipState.CONFLICT) {
                        writeManifest(copyState(current, State.QUARANTINED, current.managedTreePresent()));
                        throw new IOException("H2 ownership conflicts with this source intent");
                    }
                    if (committed == null || committed.state() != DurableOwnershipState.BOUND)
                        throw new IOException("H2 admission did not return exact durable BOUND ownership");
                    requireDurableProof(intent, committed.proof());
                    verifyCapturedTree(current, intent, approval);
                } else if (lookup.state() == DurableOwnershipState.CONFLICT) {
                    writeManifest(copyState(current, State.QUARANTINED, current.managedTreePresent()));
                    throw new IOException("H2 ownership conflicts with this source intent");
                } else {
                    throw new IOException("H2 ownership is unknown or conflicts with this source intent");
                }
                writeManifest(copyOwned(current, intent));
            } else if (current.state() == State.OWNED) {
                if (!intent.admissionIntentDigest().equals(current.admissionIntentDigest()))
                    throw new IOException("Managed-source manifest is bound to a different admission intent");
                DurableOwnershipLookup lookup = invokeOwnershipPort(
                        () -> h2.lookup(intent), "Existing Job ownership could not be read back");
                requireBoundLookup(intent, lookup);
                DurableOwnershipLookup recovered = invokeOwnershipPort(
                        () -> h2.commitIfAbsentAndReadBound(intent),
                        "Existing Job ownership could not be reconfirmed");
                requireBoundLookup(intent, recovered);
                verifyCapturedTree(current, intent, approval);
            } else {
                throw new IOException("Only an exact pending or already owned source can be acknowledged");
            }

            ManifestSnapshot acknowledged = readManifestUnlocked(intent.handle());
            requireCandidateMatches(candidate, acknowledged);
            requireManifestMatchesApproval(acknowledged, approval);
            if (acknowledged.state() != State.OWNED
                    || !intent.admissionIntentDigest().equals(acknowledged.admissionIntentDigest()))
                throw new IOException("Managed-source OWNED acknowledgement was not durably confirmed");
            return new OwnershipAcknowledgement(intent);
        });
    }

    /**
     * Runs post-acceptance integrity verification only after an exact H2 BOUND readback and
     * matching OWNED manifest are both proven under the store lock. This never reapplies draft
     * expiry, changes ownership, or authorizes dispatch.
     */
    void verifyOwnedCapture(FinalizedCandidate candidate,
            LiveSourceIdentity.ValidatedExecutionIdentity approval, String admissionIntentDigest,
            DurableOwnershipPort h2) throws IOException {
        Objects.requireNonNull(candidate, "candidate");
        Objects.requireNonNull(approval, "validated approval");
        Objects.requireNonNull(h2, "durable H2 ownership port");
        OwnershipIntent intent = new OwnershipIntent(candidate.jobId(), candidate.handle(),
                candidate.sourceDigest(), admissionIntentDigest, approval.executionFingerprint(),
                approval.definitionDigest(), candidate.filePlansSha256(), candidate.filePlansSize());
        // The H2 adapter may need to read the source manifest to compare the durable Job row
        // with the approved execution identity. Do not call it under this store's OS file lock:
        // opening the same lock from a second channel can fail with OverlappingFileLockException.
        ManifestSnapshot observed = withLock(() -> {
            ManifestSnapshot manifest = readManifestUnlocked(intent.handle());
            requireCandidateMatches(candidate, manifest);
            requireManifestMatchesApproval(manifest, approval);
            if (!manifest.filePlansIdentityRecorded())
                throw new IOException("Managed-source file-plan identity was not durably recorded");
            if (manifest.state() != State.OWNED
                    || !intent.admissionIntentDigest().equals(manifest.admissionIntentDigest()))
                throw new IOException("Managed-source ownership is not durably acknowledged");
            return manifest;
        });
        DurableOwnershipLookup lookup = invokeOwnershipPort(
                () -> h2.lookup(intent), "Owned Job source binding could not be confirmed");
        requireBoundLookup(intent, lookup);
        withLock(() -> {
            ManifestSnapshot manifest = readManifestUnlocked(intent.handle());
            if (!observed.equals(manifest))
                throw new IOException("Managed-source manifest changed during durable ownership confirmation");
            requireCandidateMatches(candidate, manifest);
            requireManifestMatchesApproval(manifest, approval);
            if (!manifest.filePlansIdentityRecorded()
                    || manifest.state() != State.OWNED
                    || !intent.admissionIntentDigest().equals(manifest.admissionIntentDigest()))
                throw new IOException("Managed-source ownership changed during durable confirmation");
            verifyCapturedTree(manifest, intent, approval);
            return null;
        });
    }

    /**
     * Startup reconstruction. Completes an exact PENDING_DB candidate to OWNED from the durable
     * manifest and H2 binding. It does not need the in-memory draft, does not reapply admission
     * expiry, and never authorizes dispatch, rerun, or deletion.
     */
    interface StartupOwnershipPort {
        DurableOwnershipLookup lookup(ManifestSnapshot manifest) throws Exception;

        /**
         * Writes the durable terminal release receipt for an OWNED candidate whose Job
         * row is already terminal with dispatched-worker evidence, when the previous
         * process died before releasing. Default: never initiate at startup.
         */
        default boolean initiateTerminalRelease(ManifestSnapshot manifest) throws Exception {
            return false;
        }

        /**
         * Cheap periodic-retry gate for an OWNED candidate: true only when the durable
         * Job row is already terminal, artifact finalization is complete, and no worker
         * may be alive, so a retry may hash/verify the tree and initiate release.
         * Active Jobs must return false; periodic retry never verifies a live tree.
         * Default: never a candidate.
         */
        default boolean terminalReleaseCandidate(ManifestSnapshot manifest) throws Exception {
            return false;
        }

        /** Called only after the matching managed tree and manifest are physically removed. */
        default void cleanupCompleted(ManifestSnapshot manifest) throws Exception { }
    }

    record StartupRecovery(String handle, String jobId, State state, String diagnostic) { }

    List<StartupRecovery> reconcileStartup(StartupOwnershipPort h2) throws IOException {
        Objects.requireNonNull(h2, "startup ownership port");
        ManifestEnumeration enumeration = listManifests();
        List<StartupRecovery> recovered = new ArrayList<>();
        for (ManifestIssue issue : enumeration.issues())
            recovered.add(new StartupRecovery(issue.entryName(), null, null,
                    "Unreadable managed-source metadata was retained"));
        for (ManifestSnapshot listed : enumeration.manifests()) {
            try {
                recovered.add(reconcileOne(listed.handle(), h2));
            } catch (IOException | RuntimeException failed) {
                recovered.add(new StartupRecovery(listed.handle(), listed.jobId(), listed.state(),
                        "Managed-source recovery failed for this entry and the candidate was retained"));
            }
        }
        return List.copyOf(recovered);
    }

    /**
     * Periodic in-process retry of retained managed-source cleanup, so a transient
     * failure (manifest deletion, artifact finalization completing after startup, a
     * stale Job interrupted after the startup reconcile) does not wait for the next
     * restart. Every attempt re-reads the manifest and H2 evidence through the same
     * reconcileOne path as startup: RELEASING/RELEASED candidates must still present
     * the exact durable release receipt, and OWNED candidates are attempted only
     * when the port proves the Job is terminal, finalized, and quiescent. Active Jobs
     * stay retained. Never-owned PREPARING, PENDING_DB, and QUARANTINED candidates
     * are removed only after H2 confirms absence and this process is not still
     * admitting that handle. Safe to call repeatedly: completed cleanup removes the
     * manifest, so later calls see nothing.
     */
    List<StartupRecovery> reconcileRetainedCleanup(StartupOwnershipPort h2,
            java.util.Set<String> activeJobIds) throws IOException {
        Objects.requireNonNull(h2, "startup ownership port");
        ManifestEnumeration enumeration = listManifests();
        List<StartupRecovery> recovered = new ArrayList<>();
        for (ManifestIssue issue : enumeration.issues())
            recovered.add(new StartupRecovery(issue.entryName(), null, null,
                    "Unreadable managed-source metadata was retained"));
        for (ManifestSnapshot listed : enumeration.manifests()) {
            boolean attempt = listed.state() == State.RELEASING
                    || listed.state() == State.RELEASED;
            if (!attempt && listed.state() == State.OWNED
                    && !activeJobIds.contains(listed.jobId())) {
                try { attempt = h2.terminalReleaseCandidate(listed); }
                catch (Exception unavailable) { attempt = false; }
            }
            if (!attempt && (listed.state() == State.PREPARING || listed.state() == State.PENDING_DB
                    || listed.state() == State.QUARANTINED)) {
                if (admissionInFlight(listed.handle())) {
                    recovered.add(new StartupRecovery(listed.handle(), listed.jobId(), listed.state(),
                            "Managed-source admission is still in progress; candidate retained"));
                    continue;
                }
                try {
                    DurableOwnershipLookup ownership = h2.lookup(listed);
                    attempt = ownership != null
                            && ownership.state() == DurableOwnershipState.ABSENT_CONFIRMED;
                } catch (Exception unavailable) { attempt = false; }
            }
            if (!attempt) {
                if (listed.state() == State.QUARANTINED)
                    recovered.add(new StartupRecovery(listed.handle(), listed.jobId(),
                            listed.state(),
                            "Quarantined managed-source candidate retained for operator reconciliation"));
                continue;
            }
            try {
                recovered.add(reconcileOne(listed.handle(), h2, true));
            } catch (IOException | RuntimeException failed) {
                recovered.add(new StartupRecovery(listed.handle(), listed.jobId(), listed.state(),
                        "Managed-source cleanup retry failed for this entry and the candidate was retained"));
            }
        }
        return List.copyOf(recovered);
    }

    private StartupRecovery reconcileOne(String handle, StartupOwnershipPort h2) throws IOException {
        return reconcileOne(handle, h2, false);
    }

    private StartupRecovery reconcileOne(String handle, StartupOwnershipPort h2,
            boolean periodicRetry) throws IOException {
        return withLock(() -> {
            ManifestSnapshot current = readManifestUnlocked(handle);
            DurableOwnershipLookup lookup;
            try { lookup = h2.lookup(current); }
            catch (Exception unavailable) {
                return new StartupRecovery(handle, current.jobId(), current.state(),
                        "H2 ownership could not be read; candidate retained");
            }
            if (lookup == null || lookup.state() == DurableOwnershipState.UNKNOWN)
                return new StartupRecovery(handle, current.jobId(), current.state(),
                        "H2 ownership is unknown; candidate retained");
            if (current.state() == State.PREPARING || current.state() == State.QUARANTINED) {
                if (admissionInFlight(handle))
                    return new StartupRecovery(handle, current.jobId(), current.state(),
                            "Managed-source admission is still in progress; candidate retained");
                if (lookup.state() == DurableOwnershipState.ABSENT_CONFIRMED) {
                    cleanupNeverOwnedCandidate(current);
                    return new StartupRecovery(handle, current.jobId(), current.state(),
                            "H2 confirmed no Job owner; never-admitted managed candidate was removed");
                }
                return new StartupRecovery(handle, current.jobId(), current.state(),
                        "Managed-source candidate retained because durable ownership is not proven absent");
            }
            if (lookup.state() == DurableOwnershipState.RELEASED) {
                if (current.state() != State.OWNED && current.state() != State.RELEASING
                        && current.state() != State.RELEASED) {
                    writeManifest(copyState(current, State.QUARANTINED, current.managedTreePresent()));
                    return new StartupRecovery(handle, current.jobId(), State.QUARANTINED,
                            "Released H2 receipt does not match an owned managed-source candidate");
                }
                try {
                    requireReleasedManifest(current, lookup);
                } catch (IOException invalidReceipt) {
                    writeManifest(copyState(current, State.QUARANTINED, current.managedTreePresent()));
                    return new StartupRecovery(handle, current.jobId(), State.QUARANTINED,
                            "Released H2 receipt conflicts with managed-source metadata");
                }
                ManifestSnapshot releasing = current;
                try {
                    if (current.state() != State.RELEASING) {
                        releasing = copyState(current, State.RELEASING, current.managedTreePresent());
                        writeManifest(releasing);
                    }
                    cleanupReleasedCandidate(releasing);
                    try { h2.cleanupCompleted(releasing); }
                    catch (Exception markerFailure) {
                        return new StartupRecovery(handle,current.jobId(),State.RELEASED,
                                "Source files were removed; durable history-cleanup marker awaits retry");
                    }
                    return new StartupRecovery(handle, current.jobId(), State.RELEASED,
                            "Authorized managed-source cleanup completed");
                } catch (IOException incompleteCleanup) {
                    return new StartupRecovery(handle, current.jobId(), releasing.state(),
                            "Authorized managed-source cleanup is incomplete; candidate retained for retry");
                }
            }
            if (lookup.state() == DurableOwnershipState.CONFLICT
                    || (current.state() == State.OWNED && lookup.state() == DurableOwnershipState.ABSENT_CONFIRMED)
                    || ((current.state() == State.RELEASING || current.state() == State.RELEASED)
                    && lookup.state() != DurableOwnershipState.UNKNOWN)) {
                if (periodicRetry && (current.state() == State.RELEASING
                        || current.state() == State.RELEASED))
                    return new StartupRecovery(handle, current.jobId(), current.state(),
                            "Authorized managed-source cleanup evidence conflicts; candidate retained for retry");
                writeManifest(copyState(current, State.QUARANTINED, current.managedTreePresent()));
                return new StartupRecovery(handle, current.jobId(), State.QUARANTINED,
                        "Managed-source ownership conflicts with the durable Job binding");
            }
            if (current.state() == State.PENDING_DB && lookup.state() == DurableOwnershipState.ABSENT_CONFIRMED) {
                if (admissionInFlight(handle))
                    return new StartupRecovery(handle, current.jobId(), State.PENDING_DB,
                            "Managed-source admission is still in progress; candidate retained");
                cleanupNeverOwnedCandidate(current);
                return new StartupRecovery(handle, current.jobId(), State.PENDING_DB,
                        "H2 confirmed no Job owner; never-admitted managed candidate was removed");
            }
            try {
                OwnershipIntent intent = intentFrom(current, lookup.proof());
                requireDurableProof(intent, lookup.proof());
                LiveSourceIdentity.ValidatedExecutionIdentity approval = approvalFrom(current);
                if (!sameDigest(LiveSourceIdentity.executionFingerprint(approval), current.executionFingerprint()))
                    throw new IOException("Managed-source fingerprint does not match the durable approval");
                verifyCapturedTree(current, intent, approval);
                if (current.state() == State.PENDING_DB) writeManifest(copyOwned(current, intent));
                else if (!sameDigest(current.admissionIntentDigest(), intent.admissionIntentDigest()))
                    throw new IOException("Owned manifest is bound to a different admission intent");
                boolean initiated = false;
                if (current.state() == State.OWNED) {
                    try { initiated = h2.initiateTerminalRelease(current); }
                    catch (Exception unavailable) {
                        return new StartupRecovery(handle, current.jobId(), State.OWNED,
                                "Terminal managed-source release could not be initiated; candidate retained for retry");
                    }
                }
                if (initiated) {
                    // Receipt is durable now; finish through the same RELEASING path a
                    // restart after an in-process release would take.
                    ManifestSnapshot releasing = copyState(current, State.RELEASING,
                            current.managedTreePresent());
                    writeManifest(releasing);
                    try {
                        cleanupReleasedCandidate(releasing);
                        try { h2.cleanupCompleted(releasing); }
                        catch (Exception markerFailure) {
                            return new StartupRecovery(handle,current.jobId(),State.RELEASED,
                                    "Source files were removed; durable history-cleanup marker awaits retry");
                        }
                        return new StartupRecovery(handle, current.jobId(), State.RELEASED,
                                "Terminal managed-source cleanup completed at startup");
                    } catch (IOException incompleteCleanup) {
                        return new StartupRecovery(handle, current.jobId(), State.RELEASING,
                                "Authorized managed-source cleanup is incomplete; candidate retained for retry");
                    }
                }
                return new StartupRecovery(handle, current.jobId(), State.OWNED,
                        "Managed-source ownership reconciled without dispatch");
            } catch (IOException invalid) {
                writeManifest(copyState(current, State.QUARANTINED, current.managedTreePresent()));
                return new StartupRecovery(handle, current.jobId(), State.QUARANTINED,
                        "Managed-source ownership could not be reconstructed");
            }
        });
    }

    /** Validate H2's durable release authorization without hashing a partially removed tree. */
    private static void requireReleasedManifest(ManifestSnapshot manifest, DurableOwnershipLookup lookup)
            throws IOException {
        if (lookup == null || lookup.state() != DurableOwnershipState.RELEASED
                || manifest.admissionIntentDigest() == null || !manifest.filePlansIdentityRecorded())
            throw new IOException("Durable managed-source release receipt is incomplete");
        OwnershipIntent intent = intentFrom(manifest, lookup.proof());
        requireDurableProof(intent, lookup.proof());
        if (!sameDigest(manifest.admissionIntentDigest(), intent.admissionIntentDigest()))
            throw new IOException("Released manifest is bound to a different admission intent");
        LiveSourceIdentity.ValidatedExecutionIdentity approval = approvalFrom(manifest);
        if (!sameDigest(LiveSourceIdentity.executionFingerprint(approval), manifest.executionFingerprint()))
            throw new IOException("Released manifest fingerprint does not match its approval");
    }

    /**
     * Idempotently finishes an H2-authorized deletion. The exact Job/binding/intent is checked
     * before this method; no content digest is required because partial deletion is expected.
     */
    /**
     * Removes a pre-admission candidate only after the authoritative H2 lookup confirmed
     * that no Job row owns its handle. The manifest remains until the tree is fully removed,
     * so an interrupted cleanup can be retried from the same proof on the next pass.
     */
    private void cleanupNeverOwnedCandidate(ManifestSnapshot manifest) throws IOException {
        if (manifest.state() != State.PREPARING && manifest.state() != State.PENDING_DB
                && manifest.state() != State.QUARANTINED)
            throw new IOException("Managed-source candidate is not in a never-admitted state");
        if (Files.isSymbolicLink(managedDirectory) || !managedDirectory.toRealPath().equals(managedDirectory)
                || Files.isSymbolicLink(metadataDirectory) || !metadataDirectory.toRealPath().equals(metadataDirectory))
            throw new IOException("Managed-source cleanup root changed or is unsafe");
        verifyPrivateDirectory(managedDirectory);
        verifyPrivateDirectory(metadataDirectory);
        Path tree = managedDirectory.resolve(manifest.handle()).normalize();
        if (!managedDirectory.equals(tree.getParent()))
            throw new IOException("Managed-source cleanup path is not a direct candidate child");
        if (Files.exists(tree, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(tree) || !Files.isDirectory(tree, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Never-owned managed-source candidate is unsafe");
            Files.walkFileTree(tree, new SimpleFileVisitor<>() {
                @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs)
                        throws IOException {
                    if (attrs.isSymbolicLink() || !attrs.isDirectory() || Files.isSymbolicLink(directory))
                        throw new IOException("Never-owned managed-source directory is unsafe");
                    verifyPrivateDirectory(directory);
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    if (attrs.isSymbolicLink() || !attrs.isRegularFile() || Files.isSymbolicLink(file))
                        throw new IOException("Never-owned managed-source file is unsafe");
                    // Captured source files preserve package modes (including readable
                    // and executable bits). The exact-private directory chain is the
                    // access boundary for this tree; only metadata files require 0600.
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult postVisitDirectory(Path directory, IOException failure)
                        throws IOException {
                    if (failure != null) throw failure;
                    forceDirectoryStrict(directory);
                    Files.delete(directory);
                    return FileVisitResult.CONTINUE;
                }
            });
        }
        forceDirectoryStrict(managedDirectory);
        Path manifestFile = manifestPath(manifest.handle());
        if (Files.exists(manifestFile, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(manifestFile)
                    || !Files.isRegularFile(manifestFile, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Never-owned managed-source metadata is unsafe");
            verifyPrivateFile(manifestFile);
            Files.delete(manifestFile);
        }
        forceDirectoryStrict(metadataDirectory);
    }

    private void cleanupReleasedCandidate(ManifestSnapshot manifest) throws IOException {
        if (manifest.state() != State.RELEASING && manifest.state() != State.RELEASED)
            throw new IOException("Managed-source cleanup has no durable release phase");
        if (Files.isSymbolicLink(managedDirectory) || !managedDirectory.toRealPath().equals(managedDirectory)
                || Files.isSymbolicLink(metadataDirectory) || !metadataDirectory.toRealPath().equals(metadataDirectory))
            throw new IOException("Managed-source cleanup root changed or is unsafe");
        verifyPrivateDirectory(managedDirectory);
        verifyPrivateDirectory(metadataDirectory);

        Path tree = managedDirectory.resolve(manifest.handle()).normalize();
        if (!managedDirectory.equals(tree.getParent()))
            throw new IOException("Managed-source cleanup path is not a direct owned child");
        boolean treeExists = Files.exists(tree, LinkOption.NOFOLLOW_LINKS);
        // An authorized cleanup may have deleted the full tree before a later
        // metadata deletion failed. Permit that partial-progress state only
        // while RELEASING; a new tree where none was recorded remains unsafe.
        if ((treeExists && !manifest.managedTreePresent())
                || (!treeExists && manifest.managedTreePresent()
                && manifest.state() != State.RELEASING))
            throw new IOException("Managed-source tree changed during authorized cleanup");
        if (treeExists) {
            if (Files.isSymbolicLink(tree) || !Files.isDirectory(tree, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Managed-source cleanup candidate is unsafe");
            Files.walkFileTree(tree, new SimpleFileVisitor<>() {
                @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs)
                        throws IOException {
                    if (attrs.isSymbolicLink() || !attrs.isDirectory() || Files.isSymbolicLink(directory))
                        throw new IOException("Managed-source cleanup directory is unsafe");
                    verifyPrivateDirectory(directory);
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                        throws IOException {
                    if (attrs.isSymbolicLink() || !attrs.isRegularFile() || Files.isSymbolicLink(file))
                        throw new IOException("Managed-source cleanup file is unsafe");
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult postVisitDirectory(Path directory, IOException failure)
                        throws IOException {
                    if (failure != null) throw failure;
                    forceDirectoryStrict(directory);
                    Files.delete(directory);
                    return FileVisitResult.CONTINUE;
                }
            });
        }
        forceDirectoryStrict(managedDirectory);

        Path manifestFile = manifestPath(manifest.handle());
        if (Files.exists(manifestFile, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(manifestFile)
                    || !Files.isRegularFile(manifestFile, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Managed-source cleanup metadata is unsafe");
            verifyPrivateFile(manifestFile);
            releaseCleanupObserver.beforeManifestDelete(manifestFile);
            Files.delete(manifestFile);
        }
        forceDirectoryStrict(metadataDirectory);
    }

    private static OwnershipIntent intentFrom(ManifestSnapshot manifest, DurableOwnershipProof proof)
            throws IOException {
        if (proof == null) throw new IOException("Durable ownership proof is missing");
        return new OwnershipIntent(manifest.jobId(), manifest.handle(), manifest.sourceDigest(),
                proof.admissionIntentDigest(), manifest.executionFingerprint(), manifest.definitionDigest(),
                manifest.filePlansSha256(), manifest.filePlansSize());
    }

    /** Durable identity an execute-time dispatch needs, reconstructed from the OWNED
     * manifest only. Callers must still re-verify through the resolver/fence; this
     * record grants nothing by itself. */
    record DispatchIdentity(LiveSourceIdentity.ValidatedExecutionIdentity approval,
                            String admissionIntentDigest, ManagedWorkerSourceHandoff handoff) { }

    DispatchIdentity dispatchIdentity(String handle) throws IOException {
        Objects.requireNonNull(handle, "managed-source handle");
        return withLock(() -> {
            ManifestSnapshot manifest = readManifestUnlocked(handle);
            if (manifest.state() != State.OWNED || !manifest.managedTreePresent()
                    || manifest.admissionIntentDigest() == null
                    || !manifest.filePlansIdentityRecorded())
                throw new IOException("Managed-source dispatch identity is unavailable");
            var approval = approvalFrom(manifest);
            if (!sameDigest(LiveSourceIdentity.executionFingerprint(approval),
                    manifest.executionFingerprint()))
                throw new IOException("Managed-source fingerprint does not match the durable approval");
            var handoff = new ManagedWorkerSourceHandoff(manifest.jobId(), manifest.handle(),
                    manifest.sourceDigest(), manifest.filePlansSha256(), manifest.filePlansSize());
            return new DispatchIdentity(approval, manifest.admissionIntentDigest(), handoff);
        });
    }

    static LiveSourceIdentity.ValidatedExecutionIdentity approvalFrom(ManifestSnapshot manifest) {
        return new LiveSourceIdentity.ValidatedExecutionIdentity(manifest.sourceDigest(),
                manifest.executionFingerprint(), manifest.definitionDigest(), manifest.packageId(),
                manifest.packageRegistryRevision(), manifest.packageRegistryGeneration(),
                manifest.globalConfigPath(), manifest.environment(), manifest.serverVersion(),
                blankToNull(manifest.serverCommit()), blankToNull(manifest.workerSchemaRegistryDigest()),
                manifest.packageLogicalPaths(), manifest.configLogicalPaths(), manifest.principal(),
                manifest.expiresAt());
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /** A durable release precedes removal. An interrupted removal stays fenced on restart.
     * Never infer process quiescence from a terminal row alone.
     */
    boolean releaseSuccessfulRun(JobStore jobs, Job job) throws IOException {
        return job != null && "PASS".equals(job.status) && releaseTerminalRun(jobs, job);
    }

    /**
     * Durable terminal release for every managed RUN outcome. The evidence reason is
     * derived from the Job's terminal state: a received Worker result (PASS/FAIL/INVALID),
     * a dispatched Worker that terminated without one (ERROR/CANCELLED, including launch
     * failure after spawn and running cancel), or a Job that was never dispatched
     * (queued cancel / pre-launch rejection, proven in-process by the absence of any
     * process, fence or worker identity). Unknown or conflicting evidence retains the
     * tree; deletion only ever follows the durable H2 receipt.
     */
    boolean releaseTerminalRun(JobStore jobs, Job job) throws IOException {
        if (jobs == null || job == null || job.id == null || !job.terminal()) return false;
        JobStore.TerminalReleaseEvidence evidence = terminalEvidence(job);
        if (evidence == null) return false;
        if (evidence.workerPid() != null
                && (job.processFence == null || !job.processFence.stopped())) return false;
        return withLock(() -> {
            synchronized (jobs) {
                try {
                    var ownership = jobs.sourceOwnership(job.id);
                    if (ownership.state() == JobSourceSnapshotOwnership.LookupState.RELEASED)
                        return resumeReleasedCleanup(jobs, job.id);
                    if (ownership.state() != JobSourceSnapshotOwnership.LookupState.BOUND) return false;
                    String handle = ownership.binding().source().handle();
                    ManifestSnapshot current = readManifestUnlocked(handle);
                    if (current.state() != State.OWNED || !job.id.equals(current.jobId())) return false;
                    var lookup = new ManagedSourceStartupOwnership(jobs).lookup(current);
                    if (lookup.state() != DurableOwnershipState.BOUND) return false;
                    OwnershipIntent intent = intentFrom(current, lookup.proof());
                    requireBoundLookup(intent, lookup);
                    if (!sameDigest(current.admissionIntentDigest(), intent.admissionIntentDigest())) return false;
                    var approval = approvalFrom(current);
                    if (!sameDigest(LiveSourceIdentity.executionFingerprint(approval), current.executionFingerprint()))
                        return false;
                    Path tree = managedDirectory.resolve(handle);
                    if (!tree.equals(tree.toRealPath()) || !metadataDirectory.equals(metadataDirectory.toRealPath()))
                        return false;
                    // A received result (and a never-mounted tree) must still match the
                    // approved bytes exactly. A terminated Worker may have been killed
                    // mid-write to its output, but the source mount is read-only; for
                    // that reason identity, terminal state and quiescence authorize
                    // deletion without re-hashing a possibly disturbed tree.
                    if (evidence.reason() != JobStore.TerminalReleaseReason.WORKER_TERMINATED) {
                        verifyCapturedTree(current, intent, approval);
                        try (var entries = Files.list(tree)) {
                            if (entries.count() != (current.filePlansSha256() == null ? 2 : 3)) return false;
                        }
                    }
                    String summary = jobs.sourceOwnershipRow(job.id).requestSummary();
                    if (!jobs.releaseTerminalRunSource(job, summary, evidence)) return false;
                    return resumeReleasedCleanup(jobs, job.id);
                } catch (Exception failure) {
                    throw new IOException("Managed terminal RUN release could not be completed", failure);
                }
            }
        });
    }

    private static JobStore.TerminalReleaseEvidence terminalEvidence(Job job) {
        JobStore.TerminalReleaseReason reason;
        if (job.workerPid != null) {
            reason = job.resultReceived
                    ? JobStore.TerminalReleaseReason.WORKER_RESULT
                    : JobStore.TerminalReleaseReason.WORKER_TERMINATED;
            // A result-bearing terminal status without a received result is not
            // result evidence; it can only release as a terminated Worker when the
            // status itself is ERROR/CANCELLED, which the matrix enforces.
            if (!job.resultReceived && ("PASS".equals(job.status) || "FAIL".equals(job.status)
                    || "INVALID".equals(job.status))) return null;
        } else {
            if (job.workerSpawnStartedNanos != 0 || job.process != null || job.processFence != null
                    || job.resultReceived) return null;
            reason = JobStore.TerminalReleaseReason.NEVER_DISPATCHED;
        }
        var evidence = new JobStore.TerminalReleaseEvidence(reason, job.status, job.exitCode,
                job.workerPid, job.workerStartTime);
        return JobStore.validTerminalEvidence(reason, job.status, job.exitCode,
                job.resultJson != null, job.workerPid, job.workerStartTime) ? evidence : null;
    }

    /** Completes or retries cleanup only from the exact H2 RELEASED receipt. */
    private boolean resumeReleasedCleanup(JobStore jobs, String jobId) throws Exception {
        if (jobs.sourceOwnership(jobId).state() != JobSourceSnapshotOwnership.LookupState.RELEASED)
            return false;
        JobStore.TerminalReleaseReceipt receipt = jobs.terminalRunReleaseReceipt(jobId);
        if (receipt == null || !jobId.equals(receipt.binding().jobId())) return false;
        if (jobs.workerMayBeAlive(jobId)
                || jobs.sourceResultFinalization(jobId) != JobSourceSnapshotOwnership.ResultFinalization.COMPLETE)
            return false;
        String handle = receipt.binding().source().handle();
        Path manifestFile = manifestPath(handle);
        Path tree = managedDirectory.resolve(handle).normalize();
        if (!managedDirectory.equals(tree.getParent())) return false;
        if (!Files.exists(manifestFile, LinkOption.NOFOLLOW_LINKS)) {
            if(Files.exists(tree,LinkOption.NOFOLLOW_LINKS))return false;
            return jobs.markManagedSourceCleanupComplete(jobId,receipt);
        }

        ManifestSnapshot current = readManifestUnlocked(handle);
        if (!jobId.equals(current.jobId())) return false;
        DurableOwnershipLookup lookup = new ManagedSourceStartupOwnership(jobs).lookup(current);
        if (lookup == null || lookup.state() != DurableOwnershipState.RELEASED) return false;
        requireReleasedManifest(current, lookup);
        ManifestSnapshot releasing = current;
        if (current.state() != State.RELEASING) {
            if (current.state() != State.OWNED && current.state() != State.RELEASED) return false;
            releasing = copyState(current, State.RELEASING, current.managedTreePresent());
            writeManifest(releasing);
        }
        cleanupReleasedCandidate(releasing);
        if(Files.exists(manifestFile,LinkOption.NOFOLLOW_LINKS)
                ||Files.exists(tree,LinkOption.NOFOLLOW_LINKS))return false;
        return jobs.markManagedSourceCleanupComplete(jobId,receipt);
    }

    /** Captured tree integrity for an OWNED manifest. This does not authorize a Worker. */
    boolean ownedTreeIntact(String handle) {
        try {
            return withLock(() -> {
                ManifestSnapshot manifest = readManifestUnlocked(handle);
                if (manifest.state() != State.OWNED || !manifest.managedTreePresent()
                        || manifest.admissionIntentDigest() == null
                        || !manifest.filePlansIdentityRecorded())
                    return false;
                LiveSourceIdentity.ValidatedExecutionIdentity approval = approvalFrom(manifest);
                OwnershipIntent intent = new OwnershipIntent(manifest.jobId(), manifest.handle(),
                        manifest.sourceDigest(), manifest.admissionIntentDigest(),
                        manifest.executionFingerprint(), manifest.definitionDigest(),
                        manifest.filePlansSha256(), manifest.filePlansSize());
                verifyCapturedTree(manifest, intent, approval);
                return true;
            });
        } catch (IOException | RuntimeException unavailable) {
            return false;
        }
    }

    /** True only when both private managed artifacts for one exact handle are physically absent. */
    boolean cleanupArtifactsAbsent(String handle) throws IOException {
        requireHandle(handle);
        return withLock(() -> {
            Path tree=managedDirectory.resolve(handle).normalize();
            Path manifest=manifestPath(handle).normalize();
            if(!managedDirectory.equals(tree.getParent())||!metadataDirectory.equals(manifest.getParent()))
                throw new IOException("Managed-source cleanup path is not a direct store child");
            return !Files.exists(tree,LinkOption.NOFOLLOW_LINKS)
                    &&!Files.exists(manifest,LinkOption.NOFOLLOW_LINKS);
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
        String schemaVersion = node == null ? null : requiredText(node, "schemaVersion");
        if (node == null || (!MANIFEST_VERSION.equals(schemaVersion)
                && !LEGACY_MANIFEST_VERSION.equals(schemaVersion)
                && !PREVIOUS_MANIFEST_VERSION.equals(schemaVersion))
                || !handle.equals(requiredText(node, "handle")))
            throw new IOException("Managed-source promotion metadata version or key is invalid");
        String jobId = requiredText(node, "jobId");
        requireJobId(jobId);
        String sourceDigest = requiredText(node, "sourceDigest");
        requireDigest(sourceDigest);
        State state;
        try { state = State.valueOf(requiredText(node, "state")); }
        catch (IllegalArgumentException invalid) { throw new IOException("Managed-source promotion state is invalid", invalid); }
        String admissionIntentDigest = LEGACY_MANIFEST_VERSION.equals(schemaVersion)
                ? null : optionalNullableText(node, "admissionIntentDigest");
        // v1/v2 manifests predate file-plan identity: unknown, never silently absent.
        boolean filePlansRecorded = MANIFEST_VERSION.equals(schemaVersion)
                && requiredBoolean(node, "filePlansIdentityRecorded");
        String filePlansSha256 = null;
        long filePlansSize = FILE_PLANS_UNKNOWN;
        if (filePlansRecorded) {
            filePlansSha256 = optionalNullableText(node, "filePlansSha256");
            filePlansSize = requiredLong(node, "filePlansSize", FILE_PLANS_ABSENT);
            try { validateFilePlansIdentity(filePlansSha256, filePlansSize, false); }
            catch (IllegalArgumentException invalid) {
                throw new IOException("Managed-source file-plan identity is invalid", invalid);
            }
        }
        if (admissionIntentDigest != null) requireDigest(admissionIntentDigest);
        if ((state == State.OWNED || state == State.RELEASING || state == State.RELEASED)
                && admissionIntentDigest == null)
            throw new IOException("Owned or releasing managed-source metadata has no admission intent binding");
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
                requiredText(node, "definitionDigest"), admissionIntentDigest,
                packagePaths, configPaths, treePresent, filePlansSha256, filePlansSize,
                filePlansRecorded);
    }

    private void writeManifest(ManifestSnapshot manifest) throws IOException {
        if ((manifest.state() == State.OWNED || manifest.state() == State.RELEASING
                || manifest.state() == State.RELEASED) && manifest.admissionIntentDigest() == null)
            throw new IOException("Owned or releasing managed-source metadata requires an admission intent binding");
        if (manifest.admissionIntentDigest() != null) requireDigest(manifest.admissionIntentDigest());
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
        if (manifest.admissionIntentDigest() == null) node.putNull("admissionIntentDigest");
        else node.put("admissionIntentDigest", manifest.admissionIntentDigest());
        node.put("filePlansIdentityRecorded", manifest.filePlansIdentityRecorded());
        if (manifest.filePlansSha256() == null) node.putNull("filePlansSha256");
        else node.put("filePlansSha256", manifest.filePlansSha256());
        node.put("filePlansSize", manifest.filePlansSize());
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
                                      State state, boolean treePresent, FilePlansIdentity filePlans) {
        return new ManifestSnapshot(jobId, handle, approval.sourceDigest(), state, approval.packageId(),
                approval.packageRegistryRevision(), approval.packageRegistryGeneration(),
                approval.globalConfigPath(), approval.environment(), approval.serverVersion(),
                approval.serverCommit() == null ? "" : approval.serverCommit(),
                approval.workerSchemaRegistryDigest() == null ? "" : approval.workerSchemaRegistryDigest(),
                approval.expiresAt(), approval.principal(),
                approval.executionFingerprint(), approval.definitionDigest(), null,
                approval.packageLogicalPaths(), approval.configLogicalPaths(), treePresent,
                filePlans.sha256(), filePlans.size(), true);
    }

    private static ManifestSnapshot copyState(ManifestSnapshot source, State state, boolean treePresent) {
        return new ManifestSnapshot(source.jobId(), source.handle(), source.sourceDigest(), state,
                source.packageId(), source.packageRegistryRevision(), source.packageRegistryGeneration(),
                source.globalConfigPath(), source.environment(), source.serverVersion(), source.serverCommit(),
                source.workerSchemaRegistryDigest(), source.expiresAt(), source.principal(),
                source.executionFingerprint(), source.definitionDigest(), source.admissionIntentDigest(),
                source.packageLogicalPaths(), source.configLogicalPaths(), treePresent,
                source.filePlansSha256(), source.filePlansSize(), source.filePlansIdentityRecorded());
    }

    private static ManifestSnapshot copyOwned(ManifestSnapshot source, OwnershipIntent intent) {
        return new ManifestSnapshot(source.jobId(), source.handle(), source.sourceDigest(), State.OWNED,
                source.packageId(), source.packageRegistryRevision(), source.packageRegistryGeneration(),
                source.globalConfigPath(), source.environment(), source.serverVersion(), source.serverCommit(),
                source.workerSchemaRegistryDigest(), source.expiresAt(), source.principal(),
                source.executionFingerprint(), source.definitionDigest(), intent.admissionIntentDigest(),
                source.packageLogicalPaths(), source.configLogicalPaths(), true,
                source.filePlansSha256(), source.filePlansSize(), source.filePlansIdentityRecorded());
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

    private static String optionalNullableText(JsonNode node, String field) throws IOException {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return null;
        if (!value.isTextual() || value.asText().isBlank())
            throw new IOException("Managed-source metadata field is invalid: " + field);
        return value.asText();
    }

    private static long requiredLong(JsonNode node, String field) throws IOException {
        return requiredLong(node, field, 0L);
    }

    private static long requiredLong(JsonNode node, String field, long minimum) throws IOException {
        JsonNode value = node.get(field);
        if (value == null || !value.canConvertToLong() || value.asLong() < minimum)
            throw new IOException("Managed-source metadata field is invalid: " + field);
        return value.asLong();
    }

    private static boolean requiredBoolean(JsonNode node, String field) throws IOException {
        JsonNode value = node.get(field);
        if (value == null || !value.isBoolean())
            throw new IOException("Managed-source metadata field is invalid: " + field);
        return value.asBoolean();
    }

    private static void requireCandidateMatches(FinalizedCandidate candidate, ManifestSnapshot manifest)
            throws IOException {
        requireJobId(candidate.jobId());
        requireHandle(candidate.handle());
        requireDigest(candidate.sourceDigest());
        if (!candidate.jobId().equals(manifest.jobId()) || !candidate.handle().equals(manifest.handle())
                || !MessageDigest.isEqual(candidate.sourceDigest().getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                manifest.sourceDigest().getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                || (manifest.filePlansIdentityRecorded()
                        && !sameFilePlansIdentity(candidate.filePlansSha256(), candidate.filePlansSize(),
                                manifest.filePlansSha256(), manifest.filePlansSize())))
            throw new IOException("Managed-source handle does not match its Job ownership binding");
    }

    private static void requireManifestMatchesApproval(ManifestSnapshot manifest,
            LiveSourceIdentity.ValidatedExecutionIdentity approval) throws IOException {
        if (!sameDigest(manifest.sourceDigest(), approval.sourceDigest())
                || !manifest.packageId().equals(approval.packageId())
                || !manifest.packageRegistryRevision().equals(approval.packageRegistryRevision())
                || manifest.packageRegistryGeneration() != approval.packageRegistryGeneration()
                || !manifest.globalConfigPath().equals(approval.globalConfigPath())
                || !manifest.environment().equals(approval.environment())
                || !manifest.serverVersion().equals(approval.serverVersion())
                || !manifest.serverCommit().equals(approval.serverCommit() == null ? "" : approval.serverCommit())
                || !manifest.workerSchemaRegistryDigest().equals(
                        approval.workerSchemaRegistryDigest() == null ? "" : approval.workerSchemaRegistryDigest())
                || !manifest.expiresAt().equals(approval.expiresAt())
                || !manifest.principal().equals(approval.principal())
                || !manifest.executionFingerprint().equals(approval.executionFingerprint())
                || !manifest.definitionDigest().equals(approval.definitionDigest())
                || !manifest.packageLogicalPaths().equals(approval.packageLogicalPaths())
                || !manifest.configLogicalPaths().equals(approval.configLogicalPaths()))
            throw new IOException("Managed-source manifest does not match the validated execution identity");
    }

    private static void requireDurableProof(OwnershipIntent intent, DurableOwnershipProof proof)
            throws IOException {
        if (proof == null || !intent.jobId().equals(proof.jobId())
                || !intent.handle().equals(proof.handle())
                || !sameDigest(intent.sourceDigest(), proof.sourceDigest())
                || !sameDigest(intent.admissionIntentDigest(), proof.admissionIntentDigest())
                || !sameDigest(intent.executionFingerprint(), proof.executionFingerprint())
                || !sameDigest(intent.definitionDigest(), proof.definitionDigest())
                || !sameFilePlansIdentity(intent.filePlansSha256(), intent.filePlansSize(),
                        proof.filePlansSha256(), proof.filePlansSize()))
            throw new IOException("H2 ownership readback does not match the exact managed-source intent");
    }

    private static boolean sameDigest(String left, String right) {
        return left != null && right != null && MessageDigest.isEqual(
                left.getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                right.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    private static void validateOwnershipIdentity(String jobId, String handle, String sourceDigest,
            String admissionIntentDigest, String executionFingerprint, String definitionDigest) {
        if (jobId == null || !jobId.matches(JOB_ID_PATTERN)
                || handle == null || !handle.matches(HANDLE_PATTERN)
                || sourceDigest == null || !sourceDigest.matches(DIGEST_PATTERN)
                || admissionIntentDigest == null || !admissionIntentDigest.matches(DIGEST_PATTERN)
                || executionFingerprint == null || !executionFingerprint.matches(DIGEST_PATTERN)
                || definitionDigest == null || !definitionDigest.matches(DIGEST_PATTERN))
            throw new IllegalArgumentException("Managed-source ownership identity is invalid");
    }

    @FunctionalInterface private interface OwnershipOperation { DurableOwnershipLookup run() throws Exception; }

    private static DurableOwnershipLookup invokeOwnershipPort(OwnershipOperation operation, String message)
            throws IOException {
        try { return operation.run(); }
        catch (IOException failure) { throw failure; }
        catch (Exception failure) { throw new IOException(message, failure); }
    }

    private static void requireBoundLookup(OwnershipIntent intent, DurableOwnershipLookup lookup)
            throws IOException {
        if (lookup == null || lookup.state() != DurableOwnershipState.BOUND)
            throw new IOException("Durable Job ownership is not confirmed as BOUND");
        requireDurableProof(intent, lookup.proof());
    }

    private void verifyCapturedTree(ManifestSnapshot manifest, OwnershipIntent intent,
            LiveSourceIdentity.ValidatedExecutionIdentity approval) throws IOException {
        requireManagedTree(manifest, intent);
        if (!manifest.filePlansIdentityRecorded())
            throw new IOException("Managed-source file-plan identity was not durably recorded");
        if (!sameFilePlansIdentity(intent.filePlansSha256(), intent.filePlansSize(),
                manifest.filePlansSha256(), manifest.filePlansSize()))
            throw new IOException("Managed-source file-plan identity does not match its ownership binding");
        Path tree = managedDirectory.resolve(intent.handle());
        LiveSourceIdentity.verifyOwnedCaptured(approval, tree.resolve("package"),
                tree.resolve("config"), new VerifiedOwnedCapture(intent));
        // The plans payload sits outside the selected Package/Config digest, so its exact
        // bytes are verified against the durable manifest/intent identity here, never
        // against a launch-time checksum recomputed from the payload itself.
        requireFilePlansIdentity(tree, manifest.filePlansSha256(), manifest.filePlansSize());
    }

    /** Approved compiled-plan identity: null digest + FILE_PLANS_ABSENT means none approved. */
    record FilePlansIdentity(String sha256, long size) { }

    private static void validateFilePlansIdentity(String sha256, long size, boolean unknownAllowed) {
        boolean absent = sha256 == null && size == FILE_PLANS_ABSENT;
        boolean present = sha256 != null && sha256.matches(DIGEST_PATTERN)
                && size >= 1 && size <= MAX_FILE_PLANS_BYTES;
        boolean unknown = unknownAllowed && sha256 == null && size == FILE_PLANS_UNKNOWN;
        if (!absent && !present && !unknown)
            throw new IllegalArgumentException("Managed-source file-plan identity is invalid");
    }

    static boolean sameFilePlansIdentity(String leftDigest, long leftSize,
                                         String rightDigest, long rightSize) {
        if (leftSize != rightSize) return false;
        if (leftDigest == null || rightDigest == null) return leftDigest == rightDigest;
        return sameDigest(leftDigest, rightDigest);
    }

    /** Digests the staged plans payload (if any) before promotion records its identity. */
    private static FilePlansIdentity captureFilePlansIdentity(Path tree) throws IOException {
        requireExactTreeEntries(tree, true);
        Path plans = tree.resolve(FILE_PLANS_NAME);
        if (!Files.exists(plans, LinkOption.NOFOLLOW_LINKS))
            return new FilePlansIdentity(null, FILE_PLANS_ABSENT);
        return digestFilePlans(plans);
    }

    /** Fails closed unless the tree's plans payload exactly matches the durable identity. */
    private static void requireFilePlansIdentity(Path tree, String expectedSha256, long expectedSize)
            throws IOException {
        requireExactTreeEntries(tree, expectedSha256 != null);
        if (expectedSha256 == null) return;
        FilePlansIdentity actual = digestFilePlans(tree.resolve(FILE_PLANS_NAME));
        if (!sameFilePlansIdentity(expectedSha256, expectedSize, actual.sha256(), actual.size()))
            throw new IOException("Managed-source file plans do not match the durable ownership identity");
    }

    private static FilePlansIdentity digestFilePlans(Path plans) throws IOException {
        if (Files.isSymbolicLink(plans) || !Files.isRegularFile(plans, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Managed-source file plans are unavailable");
        verifyPrivateFile(plans);
        long size = Files.size(plans);
        if (size < 1 || size > MAX_FILE_PLANS_BYTES)
            throw new IOException("Managed-source file plans are unavailable or oversized");
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException unavailable) {
            throw new IOException("SHA-256 is unavailable", unavailable);
        }
        long total = 0;
        byte[] buffer = new byte[8192];
        try (java.io.InputStream input = Files.newInputStream(plans, LinkOption.NOFOLLOW_LINKS)) {
            int count;
            while ((count = input.read(buffer)) >= 0) {
                total += count;
                if (total > MAX_FILE_PLANS_BYTES)
                    throw new IOException("Managed-source file plans are unavailable or oversized");
                digest.update(buffer, 0, count);
            }
        }
        if (total != size)
            throw new IOException("Managed-source file plans changed while being verified");
        return new FilePlansIdentity(java.util.HexFormat.of().formatHex(digest.digest()), total);
    }

    /** The owned tree contains exactly package/, config/ and optionally file-plans.bin. */
    private static void requireExactTreeEntries(Path tree, boolean plansMayBePresent) throws IOException {
        java.util.Set<String> names = new java.util.TreeSet<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(tree)) {
            for (Path entry : entries) names.add(entry.getFileName().toString());
        }
        java.util.Set<String> expected = plansMayBePresent
                ? java.util.Set.of("package", "config", FILE_PLANS_NAME)
                : java.util.Set.of("package", "config");
        boolean plansPresent = names.contains(FILE_PLANS_NAME);
        if (!names.containsAll(java.util.Set.of("package", "config"))
                || !expected.containsAll(names)
                || (!plansMayBePresent && plansPresent))
            throw new IOException("Managed-source tree contains unexpected entries");
    }

    private void requireManagedTree(ManifestSnapshot manifest, OwnershipIntent intent) throws IOException {
        Path tree = managedDirectory.resolve(intent.handle());
        if (!manifest.managedTreePresent() || Files.isSymbolicLink(tree)
                || !Files.isDirectory(tree, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Managed-source candidate tree is unavailable");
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

    private static UserPrincipal currentServiceOwner(Path parent) throws IOException {
        String userName = System.getProperty("user.name");
        if (userName == null || userName.isBlank())
            throw new IOException("Managed-source store cannot establish the current service owner");
        UserPrincipal serviceOwner;
        try {
            serviceOwner = parent.getFileSystem().getUserPrincipalLookupService()
                    .lookupPrincipalByName(userName);
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            throw new IOException("Managed-source store cannot resolve the current service owner", unavailable);
        }
        return serviceOwner;
    }

    /**
     * Initialization-only migration for the four known store directories. Each target
     * directory must be canonical and owned by the current service account before an overly
     * broad legacy mode is restricted; the containing data directory is not modified.
     * Runtime verification remains read-only.
     */
    private static void initializeStoreDirectory(Path path, UserPrincipal serviceOwner) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            try { Files.createDirectory(path, privateDirectoryAttribute()); }
            catch (java.nio.file.FileAlreadyExistsException raced) {
                // Revalidate the exact directory below before inspecting or changing its mode.
            }
        }
        verifyInitializationDirectoryIdentity(path, serviceOwner);
        Set<PosixFilePermission> actual = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
        if (actual.equals(PRIVATE_DIRECTORY)) return;
        if (!Files.isReadable(path) || !Files.isWritable(path) || !Files.isExecutable(path))
            throw new IOException("Managed-source directory cannot be repaired through normal service access"
                    + " (path=" + path + ", expected=" + PosixFilePermissions.toString(PRIVATE_DIRECTORY)
                    + ", actual=" + PosixFilePermissions.toString(actual) + ")");
        try {
            PosixFileAttributeView view = Files.getFileAttributeView(path,
                    PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (view == null) throw new IOException("POSIX permission updates are unavailable");
            view.setPermissions(PRIVATE_DIRECTORY);
            verifyInitializationDirectoryIdentity(path, serviceOwner);
            Set<PosixFilePermission> repaired = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
            if (!repaired.equals(PRIVATE_DIRECTORY))
                throw new IOException("Owner-only permission repair did not take effect");
        } catch (IOException | UnsupportedOperationException | SecurityException failure) {
            throw new IOException("Managed-source directory permissions require initialization repair"
                    + " (path=" + path + ", expected=" + PosixFilePermissions.toString(PRIVATE_DIRECTORY)
                    + ", actual=" + PosixFilePermissions.toString(actual) + ")", failure);
        }
    }

    private static void verifyInitializationDirectoryIdentity(Path path, UserPrincipal serviceOwner)
            throws IOException {
        if (path == null || Files.isSymbolicLink(path)
                || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Managed-source store directory is unsafe: path=" + path);
        Path canonical = path.toRealPath();
        if (!canonical.equals(path.toAbsolutePath().normalize()))
            throw new IOException("Managed-source store directory is not canonical: path=" + path);
        UserPrincipal actualOwner = Files.getOwner(path, LinkOption.NOFOLLOW_LINKS);
        if (!serviceOwner.equals(actualOwner))
            throw new IOException("Managed-source store directory is not owned by the current service user"
                    + " (path=" + path + ", expectedOwner=" + serviceOwner.getName()
                    + ", actualOwner=" + actualOwner.getName() + ")");
    }

    private static void verifyPrivateDirectory(Path path) throws IOException {
        if (path == null || Files.isSymbolicLink(path)
                || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Managed-source store directory is unsafe: path=" + path);
        Set<PosixFilePermission> actual;
        try {
            actual = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
        } catch (UnsupportedOperationException unsupported) {
            throw new IOException("Private managed-source directory permissions are unavailable", unsupported);
        }
        if (!actual.equals(PRIVATE_DIRECTORY))
            throw new IOException("Managed-source directory permissions are not private"
                    + " (path=" + path + ", expected=" + PosixFilePermissions.toString(PRIVATE_DIRECTORY)
                    + ", actual=" + PosixFilePermissions.toString(actual) + ")");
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
