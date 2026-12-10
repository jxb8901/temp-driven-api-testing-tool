package att.server;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.TimeUnit;

/** Durable, recoverable multi-file replacement used by Manifest and Change Set publication. */
final class SourceFileTransaction {
    static final class ActivationRollbackAuditPending extends IOException {
        ActivationRollbackAuditPending(Throwable cause) {
            super("Central Config rollback audit is pending recovery", cause);
        }
    }

    interface RevisionCheck { void verify() throws Exception; }
    interface RecoveryAudit { void record(AuditRecord record) throws Exception; }
    interface CommitAudit { void record(AuditRecord record) throws Exception; }
    /** Validates a frozen configured-import candidate before the active pointer switches. */
    interface ConfiguredImportValidator {
        void validate(Path candidateRoot, Path configuredRoot) throws Exception;
    }
    interface FaultInjector {
        void afterApply(int appliedCount) throws IOException;
        default void beforeJournal() throws IOException { }
        default void afterPointerSwitch() throws IOException { }
        default void beforeActivationRollbackPointerSwitch() throws IOException { }
        default void afterActivationRollbackPointerSwitch() throws IOException { }
    }

    static final class AuditRecord {
        final String transactionId, actor, domain, scopeId, action, outcome;
        final String beforeRevision, afterRevision, requestId;
        final String beforeSnapshotId, afterSnapshotId, validationRevision, activationStatus, createdAt, restoredFromSnapshotId;
        final List<String> resources;
        AuditRecord(String transactionId, String actor, String domain, String scopeId, String action, String outcome,
                    String beforeRevision, String afterRevision, String requestId, List<String> resources) {
            this(transactionId, actor, domain, scopeId, action, outcome, beforeRevision, afterRevision, requestId,
                    resources, null, null, null, defaultActivationStatus(domain), "UNKNOWN");
        }
        AuditRecord(String transactionId, String actor, String domain, String scopeId, String action, String outcome,
                    String beforeRevision, String afterRevision, String requestId, List<String> resources,
                    String beforeSnapshotId, String afterSnapshotId, String validationRevision,
                    String activationStatus, String createdAt) {
            this(transactionId,actor,domain,scopeId,action,outcome,beforeRevision,afterRevision,requestId,resources,
                    beforeSnapshotId,afterSnapshotId,validationRevision,activationStatus,createdAt,null);
        }
        AuditRecord(String transactionId, String actor, String domain, String scopeId, String action, String outcome,
                    String beforeRevision, String afterRevision, String requestId, List<String> resources,
                    String beforeSnapshotId, String afterSnapshotId, String validationRevision,
                    String activationStatus, String createdAt,String restoredFromSnapshotId) {
            this.transactionId = transactionId; this.actor = actor; this.domain = domain; this.scopeId = scopeId;
            this.action = action; this.outcome = outcome; this.beforeRevision = beforeRevision;
            this.afterRevision = afterRevision; this.requestId = requestId;
            this.beforeSnapshotId = beforeSnapshotId; this.afterSnapshotId = afterSnapshotId;
            this.validationRevision = validationRevision;
            this.activationStatus = validActivationStatus(activationStatus);
            this.createdAt = createdAt == null ? "UNKNOWN" : createdAt;
            if(restoredFromSnapshotId!=null&&!restoredFromSnapshotId.matches("R[A-F0-9]{32}"))
                throw new IllegalArgumentException("Invalid restored source snapshot identity");
            this.restoredFromSnapshotId=restoredFromSnapshotId;
            if (resources != null && resources.size() > 64)
                throw new IllegalArgumentException("Source publication audit exceeds its resource limit");
            List<String> orderedResources = new ArrayList<String>(resources == null
                    ? Collections.<String>emptyList() : resources);
            Collections.sort(orderedResources);
            this.resources = Collections.unmodifiableList(orderedResources);
        }
        AuditRecord withActivationStatus(String status) {
            return new AuditRecord(transactionId, actor, domain, scopeId, action, outcome,
                    beforeRevision, afterRevision, requestId, resources, beforeSnapshotId, afterSnapshotId,
                    validationRevision, status, createdAt,restoredFromSnapshotId);
        }
        AuditRecord withOutcome(String nextOutcome) {
            return new AuditRecord(transactionId, actor, domain, scopeId, action, nextOutcome,
                    beforeRevision, afterRevision, requestId, resources, beforeSnapshotId, afterSnapshotId,
                    validationRevision, activationStatus, createdAt,restoredFromSnapshotId);
        }
        private static String defaultActivationStatus(String domain) {
            return ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG.equals(domain) ? "PENDING" : "NOT_APPLICABLE";
        }
        private static String validActivationStatus(String value) {
            if ("ACTIVE".equals(value) || "PENDING".equals(value) || "FAILED".equals(value)
                    || "UNAVAILABLE".equals(value) || "NOT_APPLICABLE".equals(value) || "UNKNOWN".equals(value))
                return value;
            throw new IllegalArgumentException("Invalid source activation status");
        }
    }

    static final class CommitResult {
        final String revision;
        final boolean auditConfirmed;
        final boolean published;
        final boolean noop;
        CommitResult(String revision, boolean auditConfirmed) {
            this(revision, auditConfirmed, true);
        }
        CommitResult(String revision, boolean auditConfirmed, boolean published) {
            this.revision = revision;
            this.auditConfirmed = auditConfirmed;
            this.published = published;
            this.noop = !published;
        }
    }

    static final class ImportResult {
        final String revisionId;
        final String treeDigest;
        final Path root;
        final boolean published;
        final boolean noop;
        ImportResult(SourceRevisionStore.ImportResult result) {
            this.revisionId = result.revision.id;
            this.treeDigest = result.revision.treeDigest;
            this.root = result.revision.root;
            this.published = result.published;
            this.noop = result.noop;
        }
    }

    static final class Write {
        final String logicalPath;
        final byte[] bytes;
        final String expectedHash;

        Write(String logicalPath, byte[] bytes, String expectedHash) {
            this.logicalPath = logicalPath;
            this.bytes = bytes == null ? null : bytes.clone();
            this.expectedHash = expectedHash;
        }
    }

    static final class RevisionConflict extends RuntimeException {
        RevisionConflict() { super("Source revision changed"); }
    }
    static final class Busy extends RuntimeException {
        Busy() { super("Source readers did not release the publication barrier before the deadline"); }
    }

    static final class SimulatedCrash extends IOException {
        SimulatedCrash() { super("Simulated interrupted source transaction"); }
    }

    private static final String JOURNAL_VERSION = "att-source-transaction-v1";
    private static final String LEGACY_REVISION_JOURNAL_VERSION = "att-source-revision-transaction-v2";
    private static final String OLDER_REVISION_JOURNAL_VERSION = "att-source-revision-transaction-v3";
    private static final String PREVIOUS_REVISION_JOURNAL_VERSION = "att-source-revision-transaction-v4";
    private static final String REVISION_JOURNAL_VERSION = "att-source-revision-transaction-v5";
    static final long MAX_FILE_BYTES = 16L * 1024L * 1024L;
    static final long MAX_BACKUP_BYTES = 64L * 1024L * 1024L;
    private final Path transactionRoot;
    private final SourcePublicationBarrier barrier;
    private final FaultInjector faultInjector;
    private final SourceRevisionStore revisions = new SourceRevisionStore();

    SourceFileTransaction(Path dataDirectory, SourcePublicationBarrier barrier) throws IOException {
        this(dataDirectory, barrier, null);
    }

    SourceFileTransaction(Path dataDirectory, SourcePublicationBarrier barrier, FaultInjector faultInjector) throws IOException {
        this.barrier = barrier;
        this.faultInjector = faultInjector;
        this.transactionRoot = dataDirectory.resolve("source-transactions").toAbsolutePath().normalize();
        privateDirectory(transactionRoot);
    }

    Lock readLock() { return barrier.readLock(); }

    /**
     * Serialize durable ownership creation with both per-scope collectors and publishers.
     * The Package-before-Central order matches central publication's ordered Package locks.
     * Do not call while holding a closure-store monitor or from expensive validation.
     */
    <T> T withRevisionPairLocks(String packageId, Path packageRoot, Path centralRoot,
                                Callable<T> operation) throws Exception {
        try (SourceRevisionStore.WriterLock packageLock = revisions.lock(
                ChangeSetPublisher.PACKAGE_SOURCE, packageId, packageRoot);
             SourceRevisionStore.WriterLock centralLock = revisions.lock(
                     ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG, ChangeSetPublisher.CENTRAL_SCOPE_ID, centralRoot)) {
            return operation.call();
        }
    }

    /** Hold every registered Package source writer lock in stable order while a central Config is committed. */
    <T> T withPackageWriterLocks(Map<String, Path> packageRoots, Callable<T> operation) throws Exception {
        List<Map.Entry<String, Path>> ordered = new ArrayList<>(packageRoots.entrySet());
        ordered.sort(Map.Entry.comparingByKey());
        List<SourceRevisionStore.WriterLock> held = new ArrayList<>();
        Throwable operationFailure = null;
        try {
            for (Map.Entry<String, Path> entry : ordered)
                held.add(revisions.lock(ChangeSetPublisher.PACKAGE_SOURCE, entry.getKey(), entry.getValue()));
            return operation.call();
        } catch (Exception | Error failure) {
            operationFailure = failure;
            throw failure;
        } finally {
            Exception closeFailure = null;
            for (int index = held.size() - 1; index >= 0; index--) {
                try { held.get(index).close(); }
                catch (Exception failure) {
                    if (closeFailure == null) closeFailure = failure;
                    else closeFailure.addSuppressed(failure);
                }
            }
            if (closeFailure != null) {
                if (operationFailure != null) operationFailure.addSuppressed(closeFailure);
                else throw closeFailure;
            }
        }
    }

    void registerRoot(String domain, String scopeId, Path root) throws Exception { revisions.register(domain, scopeId, root); }
    void registerRoot(String domain, String scopeId, Path root, Path configuredConfigFile) throws Exception {
        revisions.register(domain, scopeId, root, configuredConfigFile);
    }

    Path pin(String domain, String scopeId, Path root) throws Exception { return revisions.pin(domain, scopeId, root).root; }
    /** Returns the pointer-selected immutable revision without importing the configured mirror. */
    Path activeRevisionRoot(String domain, String scopeId, Path root) throws Exception {
        return revisions.readActive(domain, scopeId, root).root;
    }
    /** Cheap pointer identity; does not rehash the full revision tree. */
    String activeRevisionId(String domain, String scopeId, Path root) throws Exception {
        return revisions.readActivePointer(domain, scopeId, root).id;
    }
    boolean configuredSourceMatchesActive(String domain, String scopeId, Path root) throws Exception {
        return revisions.configuredSourceMatchesActive(domain, scopeId, root);
    }
    Path executionPin(String domain, String scopeId, Path root) throws Exception { return revisions.executionPin(domain, scopeId, root); }

    /**
     * Explicit Package configured-mirror import/publish. Identical content is a no-op.
     * Central Config always returns the active revision without importing.
     */
    ImportResult importConfiguredSource(String domain, String scopeId, Path root) throws Exception {
        if (revisions.registeredRoot(domain, scopeId) == null) registerRoot(domain, scopeId, root);
        return new ImportResult(revisions.importConfiguredSource(domain, scopeId, root));
    }

    Path revisionRoot(String domain,String scopeId,Path root,String revisionId) throws Exception {
        return revisions.revisionRoot(domain,scopeId,root,revisionId);
    }

    void exportActiveToConfiguredRoot(String domain,String scopeId,Path root,String revisionId) throws Exception {
        revisions.exportActiveToConfiguredRoot(domain,scopeId,root,revisionId);
    }

    /** Restore the last-known-good pointer when a committed central Config cannot activate. */
    void rollbackActivation(AuditRecord record, String activationStatus) throws Exception {
        if (record == null || !ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG.equals(record.domain)
                || record.beforeSnapshotId == null || record.afterSnapshotId == null
                || !Set.of("FAILED", "UNAVAILABLE").contains(activationStatus))
            throw new IOException("Central Config activation rollback request is invalid");
        Path sourceRoot = revisions.registeredRoot(record.domain, record.scopeId);
        if (sourceRoot == null) throw new IOException("Central Config source root is unavailable");
        if (revisions.writerLockHeld(record.domain, record.scopeId, sourceRoot)) {
            rollbackActivationLocked(record, activationStatus, sourceRoot);
            return;
        }
        try (SourceRevisionStore.WriterLock ignored = revisions.lock(record.domain, record.scopeId, sourceRoot)) {
            rollbackActivationLocked(record, activationStatus, sourceRoot);
        }
    }

    private void rollbackActivationLocked(AuditRecord record, String activationStatus, Path sourceRoot) throws Exception {
        SourceRevisionStore.Revision active = revisions.readActive(record.domain, record.scopeId, sourceRoot);
        if (!active.id.equals(record.afterSnapshotId)
                && !active.id.equals(record.beforeSnapshotId))
            throw new IOException("Central Config active revision changed during activation rollback");
        if (active.transactionId != null && !record.transactionId.equals(active.transactionId))
            throw new IOException("Central Config transaction changed during activation rollback");

        Path transaction = transactionRoot.resolve(record.transactionId);
        Path journalPath = transaction.resolve("journal");
        Path afterRoot = revisions.revisionRoot(record.domain, record.scopeId, sourceRoot, record.afterSnapshotId);
        String afterTreeDigest = SourceRevisionStore.treeDigest(record.domain, afterRoot);
        AuditRecord rollbackRecord = record.withOutcome("ROLLED_BACK").withActivationStatus(activationStatus);
        if (!Files.isRegularFile(journalPath, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(journalPath)) {
            if (!active.id.equals(record.afterSnapshotId) || active.transactionId != null)
                throw new IOException("Central Config activation journal is unavailable");
            if (Files.exists(transaction, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Central Config activation journal path is occupied");
            privateDirectory(transaction);
            writeRevisionJournal(transaction, sourceRoot, record.beforeSnapshotId, record.afterSnapshotId,
                    afterTreeDigest, rollbackRecord);
            writeForcedAtomically(transaction.resolve("COMMITTED"),
                    (record.transactionId + "\n" + record.afterRevision + "\n").getBytes(StandardCharsets.UTF_8));
        } else {
            RevisionJournal journal = readRevisionJournal(journalPath);
            if (!record.transactionId.equals(journal.transactionId)
                    || !record.beforeSnapshotId.equals(journal.beforeId)
                    || !record.afterSnapshotId.equals(journal.afterId))
                throw new IOException("Central Config activation journal changed during rollback");
        }
        writeRevisionJournal(transaction, sourceRoot, record.beforeSnapshotId, record.afterSnapshotId,
                afterTreeDigest, rollbackRecord);

        if (active.id.equals(record.afterSnapshotId)) {
            if (faultInjector != null) faultInjector.beforeActivationRollbackPointerSwitch();
            revisions.switchTo(record.domain, record.scopeId, sourceRoot, record.beforeSnapshotId,
                    record.beforeRevision, record.transactionId);
            if (faultInjector != null) faultInjector.afterActivationRollbackPointerSwitch();
        }
        revisions.exportActiveToConfiguredRoot(record.domain, record.scopeId, sourceRoot, record.beforeSnapshotId);
        SourceRevisionStore.Revision restored = revisions.readActive(record.domain, record.scopeId, sourceRoot);
        if (!record.beforeSnapshotId.equals(restored.id)
                || !java.util.Objects.equals(record.beforeRevision, restored.sourceRevision))
            throw new IOException("Central Config last-known-good revision failed read-back");
        if (record.transactionId.equals(restored.transactionId))
            revisions.clearTransactionId(record.domain, record.scopeId, sourceRoot,
                    record.beforeSnapshotId, record.transactionId);
    }

    /** Finalizes a rollback only after its ROLLED_BACK audit row is durable. */
    void completeActivationRollback(AuditRecord record) throws Exception {
        if (record == null || !ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG.equals(record.domain)
                || record.beforeSnapshotId == null || record.afterSnapshotId == null)
            throw new IOException("Central Config activation rollback finalization is invalid");
        Path sourceRoot = revisions.registeredRoot(record.domain, record.scopeId);
        if (sourceRoot == null) throw new IOException("Central Config source root is unavailable");
        if (revisions.writerLockHeld(record.domain, record.scopeId, sourceRoot)) {
            completeActivationRollbackLocked(record, sourceRoot);
            return;
        }
        try (SourceRevisionStore.WriterLock ignored = revisions.lock(record.domain, record.scopeId, sourceRoot)) {
            completeActivationRollbackLocked(record, sourceRoot);
        }
    }

    private void completeActivationRollbackLocked(AuditRecord record, Path sourceRoot) throws Exception {
        SourceRevisionStore.Revision active = revisions.readActive(record.domain, record.scopeId, sourceRoot);
        if (!record.beforeSnapshotId.equals(active.id) || active.transactionId != null)
            throw new IOException("Central Config rollback is not durably active");
        revisions.deleteRevision(record.domain, record.scopeId, sourceRoot, record.afterSnapshotId);
        Path transaction = transactionRoot.resolve(record.transactionId);
        if (Files.exists(transaction, LinkOption.NOFOLLOW_LINKS)) cleanupRevisionTransaction(transaction);
    }

    SourceRevisionStore.WriterLock lock(String domain,String scopeId,Path root) throws Exception {
        return revisions.lock(domain,scopeId,root);
    }

    int pruneUnreferencedRevisions(String domain,String scopeId,Path root,java.util.Set<String> retainedIds) throws Exception {
        return revisions.pruneUnreferencedRevisions(domain,scopeId,root,retainedIds);
    }

    Path registeredRoot(String domain, String scopeId) { return revisions.registeredRoot(domain, scopeId); }

    boolean ownsRevision(String domain, String scopeId, Path configuredRoot, Path candidate) {
        return revisions.ownsRevision(domain, scopeId, configuredRoot, candidate);
    }

    boolean ownsExecutionRevision(String domain, String scopeId, Path configuredRoot, Path candidate) {
        return revisions.ownsExecutionRevision(domain, scopeId, configuredRoot, candidate);
    }

    String commit(String domain, String scopeId, Path root, String actor, String beforeRevision,
                  String afterRevision, Map<String, Write> writes, RevisionCheck revisionCheck) throws Exception {
        return commitWithAudit(domain, scopeId, root, actor, beforeRevision, afterRevision, writes,
                revisionCheck, null, Collections.emptyList(), auditAction(domain), null).revision;
    }

    CommitResult commitWithAudit(String domain, String scopeId, Path root, String actor, String beforeRevision,
                                 String afterRevision, Map<String, Write> writes, RevisionCheck revisionCheck,
                                 String requestId, List<String> resources, String action, CommitAudit audit) throws Exception {
        return commitWithAudit(domain, scopeId, root, actor, beforeRevision, afterRevision, writes, revisionCheck,
                requestId, resources, action, null, AuditRecord.defaultActivationStatus(domain), audit);
    }

    CommitResult commitWithAudit(String domain, String scopeId, Path root, String actor, String beforeRevision,
                                 String afterRevision, Map<String, Write> writes, RevisionCheck revisionCheck,
                                 String requestId, List<String> resources, String action, String validationRevision,
                                 String activationStatus, CommitAudit audit) throws Exception {
        return commitWithAudit(domain,scopeId,root,actor,beforeRevision,afterRevision,writes,revisionCheck,
                requestId,resources,action,validationRevision,activationStatus,null,audit);
    }

    CommitResult commitWithAudit(String domain, String scopeId, Path root, String actor, String beforeRevision,
                                 String afterRevision, Map<String, Write> writes, RevisionCheck revisionCheck,
                                 String requestId, List<String> resources, String action, String validationRevision,
                                 String activationStatus,String restoredFromSnapshotId,CommitAudit audit) throws Exception {
        if (writes == null || writes.isEmpty()) throw new IllegalArgumentException("A non-empty source change set is required");
        if (validationRevision != null && !isDigest(validationRevision))
            throw new IllegalArgumentException("Invalid source validation revision");
        if (revisions.registeredRoot(domain, scopeId) == null) registerRoot(domain, scopeId, root);
        Path sourceRoot = revisions.registeredRoot(domain, scopeId);
        if (sourceRoot == null) throw new IOException("Source revision root is unavailable");
        String transactionId = "T" + UUID.randomUUID().toString().replace("-", "").toUpperCase(java.util.Locale.ROOT);
        Path transaction = transactionRoot.resolve(transactionId);
        Path candidate = null;
        boolean journalReady = false;
        boolean pointerSwitched = false;
        String beforeId = null;
        String afterId = null;
        try (SourceRevisionStore.WriterLock ignored = revisions.lock(domain, scopeId, sourceRoot)) {
            // Publication never auto-imports configured-mirror drift. Readers observe only the
            // published pointer; operators use importConfiguredSource for deployment sync.
            SourceRevisionStore.Revision active = revisions.readActive(domain, scopeId, sourceRoot);
            ensurePriorSwitchRecoverable(active);
            if (active.transactionId != null)
                revisions.exportActiveToConfiguredRoot(domain, scopeId, sourceRoot, active.id);
            beforeId = active.id;
            List<PreparedWrite> prepared = prepare(active.root, writes);
            privateDirectory(transaction);
            afterId = "R" + UUID.randomUUID().toString().replace("-", "").toUpperCase(java.util.Locale.ROOT);
            AuditRecord record = new AuditRecord(transactionId, actor, domain, scopeId,
                    action == null ? auditAction(domain) : action, "COMMITTED", beforeRevision, afterRevision, requestId,
                    resources == null ? Collections.emptyList() : resources, beforeId, afterId, validationRevision,
                    activationStatus == null ? AuditRecord.defaultActivationStatus(domain) : activationStatus,
                    Instant.now().toString(),restoredFromSnapshotId);
            if (faultInjector != null) faultInjector.beforeJournal();
            writeRevisionJournal(transaction, sourceRoot, beforeId, afterId, null, record);
            journalReady = true;
            if (revisionCheck != null) revisionCheck.verify();
            candidate = revisions.createCandidate(domain, scopeId, sourceRoot, active, afterId, writes, faultInjector);
            String actualId = candidate.getFileName().toString();
            if (!afterId.equals(actualId)) throw new IOException("Prepared source revision identity changed");
            revisions.freezeCandidate(candidate, candidate);
            String afterTreeDigest = SourceRevisionStore.treeDigest(domain, candidate);
            // Include executable metadata so chmod-only candidates are real publications (#448).
            if (afterTreeDigest.equals(active.treeDigest)
                    && SourceRevisionStore.executableDigest(domain, candidate)
                            .equals(SourceRevisionStore.executableDigest(domain, active.root))) {
                // Semantic no-op: discard the candidate and leave the last-known-good pointer.
                try { revisions.deleteRevision(domain, scopeId, sourceRoot, afterId); }
                catch (Exception cleanupFailure) { /* best-effort */ }
                try { deleteTree(transaction); } catch (Exception cleanupFailure) { /* best-effort */ }
                journalReady = false;
                return new CommitResult(beforeRevision == null ? afterRevision : beforeRevision, true, false);
            }
            writeRevisionJournal(transaction, sourceRoot, beforeId, afterId, afterTreeDigest, record);
            if (revisionCheck != null) revisionCheck.verify(); // Last source, authorization, and gate freshness fence before the pointer swap.
            revisions.switchTo(domain, scopeId, sourceRoot, afterId, afterRevision, transactionId);
            pointerSwitched = true;
            if (faultInjector != null) faultInjector.afterPointerSwitch();
            writeForcedAtomically(transaction.resolve("COMMITTED"), (transactionId + "\n" + afterRevision + "\n").getBytes(StandardCharsets.UTF_8));
            revisions.exportActiveToConfiguredRoot(domain, scopeId, sourceRoot, afterId);
            boolean auditConfirmed = true;
            if (audit != null) {
                try { audit.record(record); }
                catch (Exception auditFailure) {
                    if (auditFailure instanceof ChangeSetPublisher.ValidationRejected
                            || auditFailure instanceof ActivationRollbackAuditPending) throw auditFailure;
                    auditConfirmed = false;
                }
            }
            if (auditConfirmed) {
                writeForcedAtomically(transaction.resolve("AUDITED"), (transactionId + "\n").getBytes(StandardCharsets.UTF_8));
                revisions.clearTransactionId(domain, scopeId, sourceRoot, afterId, transactionId);
                cleanupRevisionTransaction(transaction);
            }
            return new CommitResult(afterRevision, auditConfirmed, true);
        } catch (SimulatedCrash interrupted) {
            throw interrupted;
        } catch (Exception failure) {
            if (pointerSwitched) {
                if (failure instanceof ActivationRollbackAuditPending pending) {
                    ChangeSetPublisher.ValidationRejected rejected =
                            new ChangeSetPublisher.ValidationRejected("ATT-CONFIG-ACTIVATION-FAILED");
                    rejected.addSuppressed(pending);
                    throw rejected;
                }
                if (failure instanceof ChangeSetPublisher.ValidationRejected) {
                    try {
                        SourceRevisionStore.Revision active = revisions.readActive(domain, scopeId, sourceRoot);
                        if (beforeId != null && beforeId.equals(active.id) && active.transactionId == null) {
                            if (afterId != null) revisions.deleteRevision(domain, scopeId, sourceRoot, afterId);
                            cleanupRevisionTransaction(transaction);
                        }
                    } catch (Exception cleanupFailure) { failure.addSuppressed(cleanupFailure); }
                    throw failure;
                }
                // The complete revision is already active. Keep the journal for startup audit replay.
                return new CommitResult(afterRevision, false, true);
            }
            if (transaction != null && journalReady) {
                try { if (afterId != null) revisions.deleteRevision(domain, scopeId, sourceRoot, afterId); }
                catch (Exception cleanupFailure) { failure.addSuppressed(cleanupFailure); }
                try { deleteTree(transaction); } catch (Exception cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            } else if (transaction != null) {
                try { deleteTree(transaction); } catch (Exception cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            }
            throw failure;
        }
    }

    /**
     * Journaled Package configured-mirror import. Copies the configured root into a candidate,
     * validates, then switches the active pointer. Semantic equality (tree + executable) is a no-op.
     * Central Config is rejected. Failed validation leaves the last-known-good revision untouched.
     */
    CommitResult commitConfiguredImport(String domain, String scopeId, Path root, String actor,
                                        String requestId, RevisionCheck revisionCheck,
                                        ConfiguredImportValidator validator, CommitAudit audit) throws Exception {
        if (ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG.equals(domain))
            throw new IOException("Central Config does not support configured-source import");
        if (revisions.registeredRoot(domain, scopeId) == null) registerRoot(domain, scopeId, root);
        Path sourceRoot = revisions.registeredRoot(domain, scopeId);
        if (sourceRoot == null) throw new IOException("Source revision root is unavailable");
        String transactionId = "T" + UUID.randomUUID().toString().replace("-", "").toUpperCase(java.util.Locale.ROOT);
        Path transaction = transactionRoot.resolve(transactionId);
        Path candidate = null;
        boolean journalReady = false;
        boolean pointerSwitched = false;
        String beforeId = null;
        String afterId = null;
        String beforeRevision = null;
        String afterRevision = null;
        try (SourceRevisionStore.WriterLock ignored = revisions.lock(domain, scopeId, sourceRoot)) {
            SourceRevisionStore.Revision active = revisions.readActive(domain, scopeId, sourceRoot);
            ensurePriorSwitchRecoverable(active);
            if (active.transactionId != null)
                revisions.exportActiveToConfiguredRoot(domain, scopeId, sourceRoot, active.id);
            beforeId = active.id;
            beforeRevision = active.treeDigest;
            if (SourceRevisionStore.semanticContentEquals(domain, sourceRoot, active.root))
                return new CommitResult(beforeRevision, true, false);

            privateDirectory(transaction);
            afterId = "R" + UUID.randomUUID().toString().replace("-", "").toUpperCase(java.util.Locale.ROOT);
            AuditRecord record = new AuditRecord(transactionId, actor, domain, scopeId,
                    "SOURCE_CONFIGURED_IMPORT_PUBLISH", "COMMITTED", beforeRevision, beforeRevision, requestId,
                    List.of(), beforeId, afterId, null,
                    AuditRecord.defaultActivationStatus(domain), Instant.now().toString(), null);
            if (faultInjector != null) faultInjector.beforeJournal();
            writeRevisionJournal(transaction, sourceRoot, beforeId, afterId, null, record);
            journalReady = true;
            if (revisionCheck != null) revisionCheck.verify();
            candidate = revisions.createConfiguredImportCandidate(domain, scopeId, sourceRoot, afterId);
            String actualId = candidate.getFileName().toString();
            if (!afterId.equals(actualId)) throw new IOException("Prepared source revision identity changed");
            revisions.freezeCandidate(candidate, sourceRoot);
            String afterTreeDigest = SourceRevisionStore.treeDigest(domain, candidate);
            String afterExecutable = SourceRevisionStore.executableDigest(domain, candidate);
            String sourceDigestAfterFreeze = SourceRevisionStore.treeDigest(domain, sourceRoot);
            String sourceExecutableAfterFreeze = SourceRevisionStore.executableDigest(domain, sourceRoot);
            if (!afterTreeDigest.equals(sourceDigestAfterFreeze)
                    || !afterExecutable.equals(sourceExecutableAfterFreeze))
                throw new IOException("Configured source changed while its revision was being imported");
            // Include executable metadata so chmod-only candidates are real publications (#448).
            if (afterTreeDigest.equals(active.treeDigest)
                    && afterExecutable.equals(SourceRevisionStore.executableDigest(domain, active.root))) {
                try { revisions.deleteRevision(domain, scopeId, sourceRoot, afterId); }
                catch (Exception cleanupFailure) { /* best-effort */ }
                try { deleteTree(transaction); } catch (Exception cleanupFailure) { /* best-effort */ }
                journalReady = false;
                return new CommitResult(beforeRevision, true, false);
            }
            afterRevision = afterTreeDigest;
            record = new AuditRecord(transactionId, actor, domain, scopeId,
                    "SOURCE_CONFIGURED_IMPORT_PUBLISH", "COMMITTED", beforeRevision, afterRevision, requestId,
                    List.of(), beforeId, afterId, null,
                    AuditRecord.defaultActivationStatus(domain), record.createdAt, null);
            writeRevisionJournal(transaction, sourceRoot, beforeId, afterId, afterTreeDigest, record);
            if (validator != null) {
                try { validator.validate(candidate, sourceRoot); }
                catch (ChangeSetPublisher.ValidationRejected rejected) { throw rejected; }
                catch (Exception validationFailure) {
                    ChangeSetPublisher.ValidationRejected rejected =
                            new ChangeSetPublisher.ValidationRejected("ATT-CONFIGURED-IMPORT-VALIDATION-FAILED");
                    rejected.addSuppressed(validationFailure);
                    throw rejected;
                }
            }
            if (revisionCheck != null) revisionCheck.verify();
            revisions.switchTo(domain, scopeId, sourceRoot, afterId, afterRevision, transactionId);
            pointerSwitched = true;
            if (faultInjector != null) faultInjector.afterPointerSwitch();
            writeForcedAtomically(transaction.resolve("COMMITTED"),
                    (transactionId + "\n" + afterRevision + "\n").getBytes(StandardCharsets.UTF_8));
            revisions.exportActiveToConfiguredRoot(domain, scopeId, sourceRoot, afterId);
            boolean auditConfirmed = true;
            if (audit != null) {
                try { audit.record(record); }
                catch (Exception auditFailure) {
                    if (auditFailure instanceof ChangeSetPublisher.ValidationRejected
                            || auditFailure instanceof ActivationRollbackAuditPending) throw auditFailure;
                    auditConfirmed = false;
                }
            }
            if (auditConfirmed) {
                writeForcedAtomically(transaction.resolve("AUDITED"), (transactionId + "\n").getBytes(StandardCharsets.UTF_8));
                revisions.clearTransactionId(domain, scopeId, sourceRoot, afterId, transactionId);
                cleanupRevisionTransaction(transaction);
            }
            return new CommitResult(afterRevision, auditConfirmed, true);
        } catch (SimulatedCrash interrupted) {
            throw interrupted;
        } catch (Exception failure) {
            if (pointerSwitched) {
                if (failure instanceof ChangeSetPublisher.ValidationRejected) {
                    try {
                        SourceRevisionStore.Revision active = revisions.readActive(domain, scopeId, sourceRoot);
                        if (beforeId != null && beforeId.equals(active.id) && active.transactionId == null) {
                            if (afterId != null) revisions.deleteRevision(domain, scopeId, sourceRoot, afterId);
                            cleanupRevisionTransaction(transaction);
                        }
                    } catch (Exception cleanupFailure) { failure.addSuppressed(cleanupFailure); }
                    throw failure;
                }
                return new CommitResult(afterRevision == null ? beforeRevision : afterRevision, false, true);
            }
            if (transaction != null && journalReady) {
                try { if (afterId != null) revisions.deleteRevision(domain, scopeId, sourceRoot, afterId); }
                catch (Exception cleanupFailure) { failure.addSuppressed(cleanupFailure); }
                try { deleteTree(transaction); } catch (Exception cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            } else if (transaction != null) {
                try { deleteTree(transaction); } catch (Exception cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            }
            throw failure;
        }
    }

    /** Recover every prepared transaction before Server routes or Workers are made available. */
    int recover(Map<String, Path> trustedRoots, RecoveryAudit audit) throws Exception {
        Lock writeLock = barrier.writeLock();
        writeLock.lock();
        List<SourceRevisionStore.WriterLock> rootLocks = new ArrayList<>();
        Throwable primaryFailure=null;
        try {
            acquireTrustedRootLocks(trustedRoots, rootLocks);
            if (!Files.isDirectory(transactionRoot, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(transactionRoot))
                throw new IOException("Source recovery storage is unavailable");
            List<Path> entries = new ArrayList<Path>();
            try (java.util.stream.Stream<Path> stream = Files.list(transactionRoot)) {
                stream.forEach(entries::add);
            }
            Collections.sort(entries, Comparator.comparing(path -> path.getFileName().toString()));
            int recovered = 0;
            for (Path entry : entries) {
                if (Files.isSymbolicLink(entry) || !Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("Source recovery storage contains an unsafe entry");
                if (!entry.getFileName().toString().startsWith("T")) continue;
                Path journal = entry.resolve("journal");
                if (!Files.exists(journal, LinkOption.NOFOLLOW_LINKS)) {
                    deleteTree(entry); // A crash before the durable journal never changed published files.
                    continue;
                }
                String firstLine = Files.readAllLines(journal, StandardCharsets.UTF_8).stream().findFirst().orElse("");
                if (firstLine.startsWith(REVISION_JOURNAL_VERSION + "\t")
                        || firstLine.startsWith(PREVIOUS_REVISION_JOURNAL_VERSION + "\t")
                        || firstLine.startsWith(OLDER_REVISION_JOURNAL_VERSION + "\t")
                        || firstLine.startsWith(LEGACY_REVISION_JOURNAL_VERSION + "\t")) {
                    recoverRevisionTransaction(entry, trustedRoots, audit);
                } else {
                    recoverLegacyTransaction(entry, trustedRoots, audit);
                }
                recovered++;
            }
            // Recovery never imports configured-mirror drift. Startup/opt-in publishers
            // call importConfiguredSource explicitly after recovery completes.
            return recovered;
        } catch(Exception|Error failure) {
            primaryFailure=failure;
            throw failure;
        } finally {
            Exception cleanupFailure=null;
            for (int index = rootLocks.size() - 1; index >= 0; index--) {
                try { rootLocks.get(index).close(); }
                catch(Exception failure) {
                    if(primaryFailure!=null)primaryFailure.addSuppressed(failure);
                    else if(cleanupFailure==null)cleanupFailure=failure;
                    else cleanupFailure.addSuppressed(failure);
                }
            }
            try { writeLock.unlock(); }
            catch(RuntimeException failure) {
                if(primaryFailure!=null)primaryFailure.addSuppressed(failure);
                else if(cleanupFailure==null)cleanupFailure=failure;
                else cleanupFailure.addSuppressed(failure);
            }
            if(primaryFailure==null&&cleanupFailure!=null)throw cleanupFailure;
        }
    }

    private void acquireTrustedRootLocks(Map<String, Path> trustedRoots,
                                         List<SourceRevisionStore.WriterLock> held) throws Exception {
        if (trustedRoots == null) throw new IOException("Trusted source roots are unavailable for recovery");
        List<Map.Entry<String, Path>> ordered = new ArrayList<>(trustedRoots.entrySet());
        ordered.sort(Map.Entry.comparingByKey());
        for (Map.Entry<String, Path> root : ordered) {
            int separator = root.getKey().indexOf(':');
            if (separator <= 0 || separator == root.getKey().length() - 1)
                throw new IOException("Source recovery root registration is invalid");
            held.add(revisions.lock(root.getKey().substring(0, separator), root.getKey().substring(separator + 1), root.getValue()));
        }
    }

    private void recoverRevisionTransaction(Path transaction, Map<String, Path> trustedRoots, RecoveryAudit audit) throws Exception {
        RevisionJournal parsed = readRevisionJournal(transaction.resolve("journal"));
        Path trusted = trustedRoots.get(parsed.domain + ":" + parsed.scopeId);
        if (trusted == null || !canonicalRoot(trusted).equals(parsed.sourceRoot))
            throw new IOException("Source recovery root no longer matches trusted registration");
        registerRoot(parsed.domain, parsed.scopeId, parsed.sourceRoot);
        SourceRevisionStore.Revision active = revisions.readActive(parsed.domain, parsed.scopeId, parsed.sourceRoot);
        boolean markedCommitted = validRevisionCommitMarker(transaction.resolve("COMMITTED"), parsed.transactionId, parsed.afterRevision);
        boolean activeAfter = parsed.afterId.equals(active.id);
        boolean activeBefore = parsed.beforeId.equals(active.id);
        boolean activeCommit = activeAfter && parsed.transactionId.equals(active.transactionId);
        boolean committed = activeAfter && (markedCommitted || activeCommit);
        if ("ROLLED_BACK".equals(parsed.outcome)) {
            if (parsed.afterTreeDigest == null || !revisions.revisionTreeMatches(parsed.domain, parsed.scopeId,
                    parsed.sourceRoot, parsed.afterId, parsed.afterTreeDigest))
                throw new IOException("Rejected source revision failed its rollback integrity check");
            if (activeAfter) {
                if (active.transactionId != null && !parsed.transactionId.equals(active.transactionId))
                    throw new IOException("Active source transaction changed during activation recovery");
                revisions.switchTo(parsed.domain, parsed.scopeId, parsed.sourceRoot, parsed.beforeId,
                        parsed.beforeRevision, parsed.transactionId);
                active = revisions.readActive(parsed.domain, parsed.scopeId, parsed.sourceRoot);
                activeBefore = parsed.beforeId.equals(active.id);
            }
            if (!activeBefore || active.transactionId != null && !parsed.transactionId.equals(active.transactionId))
                throw new IOException("Last-known-good source revision cannot be recovered");
            revisions.exportActiveToConfiguredRoot(parsed.domain, parsed.scopeId, parsed.sourceRoot, parsed.beforeId);
            if (parsed.transactionId.equals(active.transactionId))
                revisions.clearTransactionId(parsed.domain, parsed.scopeId, parsed.sourceRoot,
                        parsed.beforeId, parsed.transactionId);
            revisions.deleteRevision(parsed.domain, parsed.scopeId, parsed.sourceRoot, parsed.afterId);
            if (audit != null) audit.record(parsed.record("ROLLED_BACK"));
            cleanupRevisionTransaction(transaction);
            return;
        }
        if (committed) {
            if (parsed.afterTreeDigest == null || !revisions.revisionTreeMatches(parsed.domain, parsed.scopeId,
                    parsed.sourceRoot, parsed.afterId, parsed.afterTreeDigest))
                throw new IOException("Committed source revision failed its integrity check");
            revisions.exportActiveToConfiguredRoot(parsed.domain, parsed.scopeId, parsed.sourceRoot, parsed.afterId);
            AuditRecord record = parsed.record("COMMITTED");
            if (audit != null) audit.record(record);
            writeForcedAtomically(transaction.resolve("AUDITED"), (parsed.transactionId + "\n").getBytes(StandardCharsets.UTF_8));
            revisions.clearTransactionId(parsed.domain, parsed.scopeId, parsed.sourceRoot, parsed.afterId, parsed.transactionId);
            cleanupRevisionTransaction(transaction);
            return;
        }
        if (!activeBefore || (active.transactionId != null
                && !parsed.transactionId.equals(active.transactionId)))
            throw new IOException("Active source revision cannot be reconciled with its transaction journal");
        // The active pointer is still at the last-known-good revision. This also
        // recovers a crash during online activation rollback, even if COMMITTED
        // was already durably written for the candidate revision.
        revisions.exportActiveToConfiguredRoot(parsed.domain, parsed.scopeId, parsed.sourceRoot, parsed.beforeId);
        if (parsed.transactionId.equals(active.transactionId))
            revisions.clearTransactionId(parsed.domain, parsed.scopeId, parsed.sourceRoot,
                    parsed.beforeId, parsed.transactionId);
        revisions.deleteRevision(parsed.domain, parsed.scopeId, parsed.sourceRoot, parsed.afterId);
        if (audit != null) audit.record(parsed.record("ROLLED_BACK"));
        cleanupRevisionTransaction(transaction);
    }

    private void recoverLegacyTransaction(Path transaction, Map<String, Path> trustedRoots, RecoveryAudit audit) throws Exception {
        Journal parsed = readJournal(transaction.resolve("journal"));
        Path trusted = trustedRoots.get(parsed.domain + ":" + parsed.scopeId);
        if (trusted == null || !canonicalRoot(trusted).equals(parsed.root))
            throw new IOException("Source recovery root no longer matches trusted registration");
        boolean isCommitted = validCommitMarker(transaction.resolve("COMMITTED"), parsed.afterRevision)
                && committedFilesMatch(parsed);
        if (!isCommitted) rollback(transaction); // Startup is blocked if every backup cannot be restored.
        if (audit != null) audit.record(new AuditRecord(transaction.getFileName().toString(), parsed.actor, parsed.domain,
                parsed.scopeId, auditAction(parsed.domain), isCommitted ? "COMMITTED" : "ROLLED_BACK",
                parsed.beforeRevision, parsed.afterRevision, null,
                parsed.files.stream().map(file -> file.path).toList()));
        if (isCommitted) cleanupCommitted(transaction); else cleanupRolledBack(transaction);
    }

    private void ensurePriorSwitchRecoverable(SourceRevisionStore.Revision active) throws IOException {
        if (active.transactionId == null) return;
        Path previous = transactionRoot.resolve(active.transactionId);
        if (Files.exists(previous.resolve("journal"), LinkOption.NOFOLLOW_LINKS)
                && !validRevisionCommitMarker(previous.resolve("COMMITTED"), active.transactionId, active.sourceRevision))
            throw new IOException("The active source revision has an unfinished publication journal");
    }

    private static List<PreparedWrite> prepare(Path root, Map<String, Write> writes) throws Exception {
        List<PreparedWrite> result = new ArrayList<PreparedWrite>();
        Map<String, Boolean> unique = new LinkedHashMap<String, Boolean>();
        long backupBytes = 0L;
        for (Write write : writes.values()) {
            String relative = safeRelative(write.logicalPath);
            if (unique.put(relative, Boolean.TRUE) != null) throw new IllegalArgumentException("Duplicate source path");
            Path target = resolveWithoutLinks(root, relative);
            boolean exists = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
            if (write.expectedHash == null) {
                if (exists) throw new RevisionConflict();
            } else {
                long size = exists ? Files.size(target) : 0L;
                if (size > MAX_FILE_BYTES || backupBytes + size > MAX_BACKUP_BYTES)
                    throw new IllegalArgumentException("Source transaction backup exceeds its size limit");
                backupBytes += size;
                if (!exists || Files.isSymbolicLink(target) || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                        || !write.expectedHash.equals(hashFile(target))) throw new RevisionConflict();
            }
            if (write.bytes != null && write.bytes.length > MAX_FILE_BYTES) throw new IllegalArgumentException("Source file exceeds its size limit");
            result.add(new PreparedWrite(relative, write.bytes, write.expectedHash));
        }
        return result;
    }

    private static void prepareFiles(Path transaction, Path root, List<PreparedWrite> writes) throws Exception {
        Path backup = Files.createDirectory(transaction.resolve("before"));
        Path staged = Files.createDirectory(transaction.resolve("after"));
        setPrivate(backup); setPrivate(staged);
        for (int index = 0; index < writes.size(); index++) {
            PreparedWrite write = writes.get(index);
            Path target = resolveWithoutLinks(root, write.path);
            if (write.expectedHash != null) {
                Path saved = backup.resolve(Integer.toString(index));
                copyForced(target, saved);
                if (!write.expectedHash.equals(hashFile(saved))) throw new RevisionConflict();
            }
            if (write.bytes != null) writeForced(staged.resolve(Integer.toString(index)), write.bytes);
        }
        forceDirectory(backup);
        forceDirectory(staged);
        forceDirectory(transaction);
    }

    private static void writeJournal(Path transaction, String domain, String scopeId, Path root, String actor,
                                     String beforeRevision, String afterRevision, List<PreparedWrite> writes) throws Exception {
        StringBuilder value = new StringBuilder();
        value.append(JOURNAL_VERSION).append('\t').append(encoded(domain)).append('\t').append(encoded(scopeId))
                .append('\t').append(encoded(root.toString())).append('\t').append(encoded(actor))
                .append('\t').append(encoded(beforeRevision)).append('\t').append(encoded(afterRevision)).append('\n');
        for (int index = 0; index < writes.size(); index++) {
            PreparedWrite write = writes.get(index);
            value.append("F\t").append(index).append('\t').append(encoded(write.path)).append('\t')
                    .append(write.expectedHash == null ? "-" : write.expectedHash).append('\t')
                    .append(write.bytes == null ? "-" : hash(write.bytes)).append('\n');
        }
        writeForcedAtomically(transaction.resolve("journal"), value.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void writeRevisionJournal(Path transaction, Path sourceRoot, String beforeId, String afterId,
                                             String afterTreeDigest, AuditRecord record) throws Exception {
        StringBuilder value = new StringBuilder();
        value.append(REVISION_JOURNAL_VERSION).append('\t').append(encoded(record.transactionId))
                .append('\t').append(encoded(record.domain)).append('\t').append(encoded(record.scopeId))
                .append('\t').append(encoded(sourceRoot.toString())).append('\t').append(encoded(record.actor))
                .append('\t').append(encoded(record.action)).append('\t').append(encoded(record.beforeRevision))
                .append('\t').append(encoded(record.afterRevision)).append('\t').append(encoded(beforeId))
                .append('\t').append(encoded(afterId)).append('\t')
                .append(afterTreeDigest == null ? "-" : afterTreeDigest).append('\t')
                .append(record.requestId == null ? "-" : encoded(record.requestId)).append('\t')
                .append(record.validationRevision == null ? "-" : encoded(record.validationRevision)).append('\t')
                .append(encoded(record.activationStatus)).append('\t').append(encoded(record.createdAt)).append('\t')
                .append(record.restoredFromSnapshotId==null?"-":encoded(record.restoredFromSnapshotId)).append('\t')
                .append(encoded(record.outcome)).append('\n');
        for (String resource : record.resources) value.append("R\t").append(encoded(resource)).append('\n');
        writeForcedAtomically(transaction.resolve("journal"), value.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static RevisionJournal readRevisionJournal(Path path) throws Exception {
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 1024 * 1024)
            throw new IOException("Source transaction journal is unavailable");
        List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        if (lines.isEmpty()) throw new IOException("Source transaction journal is invalid");
        String[] fields = lines.get(0).split("\\t", -1);
        boolean legacy = LEGACY_REVISION_JOURNAL_VERSION.equals(fields[0]);
        boolean older = OLDER_REVISION_JOURNAL_VERSION.equals(fields[0]);
        boolean previous = PREVIOUS_REVISION_JOURNAL_VERSION.equals(fields[0]);
        boolean current = REVISION_JOURNAL_VERSION.equals(fields[0]);
        if (legacy ? fields.length != 13 : older ? fields.length != 16
                : previous ? fields.length != 17 : current ? fields.length != 18 : true)
            throw new IOException("Source transaction journal is invalid");
        String transactionId = decoded(fields[1]);
        String beforeId = decoded(fields[9]), afterId = decoded(fields[10]);
        String treeDigest = "-".equals(fields[11]) ? null : fields[11];
        String requestId = "-".equals(fields[12]) ? null : decoded(fields[12]);
        String validationRevision = legacy || "-".equals(fields[13]) ? null : decoded(fields[13]);
        String domain = decoded(fields[2]);
        String activationStatus = legacy ? AuditRecord.defaultActivationStatus(domain) : decoded(fields[14]);
        String createdAt = legacy ? "UNKNOWN" : decoded(fields[15]);
        String restoredFromSnapshotId=(current||previous)&& !"-".equals(fields[16])?decoded(fields[16]):null;
        String outcome=current?decoded(fields[17]):"COMMITTED";
        if (!transactionId.matches("T[A-F0-9]{32}") || !beforeId.matches("R[A-F0-9]{32}")
                || !afterId.matches("R[A-F0-9]{32}") || treeDigest != null && !isDigest(treeDigest)
                || restoredFromSnapshotId!=null&&!restoredFromSnapshotId.matches("R[A-F0-9]{32}")
                || !Set.of("COMMITTED","ROLLED_BACK","FAILED").contains(outcome))
            throw new IOException("Source transaction journal is invalid");
        String beforeRevision = decoded(fields[7]), afterRevision = decoded(fields[8]);
        if (!isDigest(beforeRevision) || !isDigest(afterRevision)
                || validationRevision != null && !isDigest(validationRevision))
            throw new IOException("Source transaction journal is invalid");
        try {
            if (!"UNKNOWN".equals(createdAt)) Instant.parse(createdAt);
            AuditRecord.validActivationStatus(activationStatus);
        } catch (RuntimeException invalidMetadata) {
            throw new IOException("Source transaction journal is invalid");
        }
        List<String> resources = new ArrayList<>();
        for (int index = 1; index < lines.size(); index++) {
            String[] resource = lines.get(index).split("\\t", -1);
            if (resource.length != 2 || !"R".equals(resource[0]) || resources.size() >= 64)
                throw new IOException("Source transaction journal is invalid");
            resources.add(safeRelative(decoded(resource[1])));
        }
        return new RevisionJournal(transactionId, domain, decoded(fields[3]),
                canonicalRoot(java.nio.file.Paths.get(decoded(fields[4]))), decoded(fields[5]), decoded(fields[6]),
                beforeRevision, afterRevision, beforeId, afterId, treeDigest, requestId, validationRevision,
                activationStatus, createdAt, restoredFromSnapshotId, outcome,resources);
    }

    private static boolean validRevisionCommitMarker(Path marker, String transactionId, String revision) throws IOException {
        if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) return false;
        if (Files.isSymbolicLink(marker) || !Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) || Files.size(marker) > 512)
            return false;
        List<String> lines = Files.readAllLines(marker, StandardCharsets.UTF_8);
        return lines.size() == 2 && transactionId.equals(lines.get(0)) && revision.equals(lines.get(1));
    }

    private static String auditAction(String domain) {
        return "SOURCE_CHANGE_SET_PUBLISH";
    }

    private void cleanupRevisionTransaction(Path transaction) throws IOException {
        // The durable DB audit is committed before AUDITED is written; journal removal is last.
        Files.deleteIfExists(transaction.resolve("journal"));
        forceDirectory(transaction);
        Files.deleteIfExists(transaction.resolve("COMMITTED"));
        Files.deleteIfExists(transaction.resolve("AUDITED"));
        forceDirectory(transaction);
        Files.deleteIfExists(transaction);
        forceDirectory(transactionRoot);
    }

    private static void apply(Path transaction, Path root, PreparedWrite write, int index) throws Exception {
        Path target = resolveWithoutLinks(root, write.path);
        Path parent = target.getParent();
        createDirectoriesWithoutLinks(root, parent);
        if (write.bytes == null) {
            Files.delete(target);
            forceDirectory(parent);
        } else {
            Path source = transaction.resolve("after").resolve(Integer.toString(index));
            Path replacement = Files.createTempFile(parent, ".att-source-replacement-", ".tmp");
            try {
                Files.delete(replacement);
                copyForced(source, replacement);
                Files.move(replacement, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                forceDirectory(parent);
            } finally {
                Files.deleteIfExists(replacement);
            }
        }
    }

    private static void rollback(Path transaction) throws Exception {
        Journal journal = readJournal(transaction.resolve("journal"));
        Path root = canonicalRoot(journal.root);
        for (int index = journal.files.size() - 1; index >= 0; index--) {
            JournalFile file = journal.files.get(index);
            Path target = resolveWithoutLinks(root, file.path);
            if (file.beforeHash == null) {
                Files.deleteIfExists(target);
                removeEmptyParents(root, target.getParent());
            } else {
                Path backup = transaction.resolve("before").resolve(Integer.toString(index));
                if (!Files.isRegularFile(backup, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(backup)
                        || !file.beforeHash.equals(hashFile(backup)))
                    throw new IOException("Source transaction backup failed its integrity check");
                createDirectoriesWithoutLinks(root, target.getParent());
                Path restore = Files.createTempFile(target.getParent(), ".att-source-restore-", ".tmp");
                try {
                    Files.delete(restore);
                    copyForced(backup, restore);
                    Files.move(restore, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    forceDirectory(target.getParent());
                } finally {
                    Files.deleteIfExists(restore);
                }
            }
        }
    }

    private static Journal readJournal(Path path) throws Exception {
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 1024 * 1024)
            throw new IOException("Source transaction journal is unavailable");
        List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        if (lines.isEmpty()) throw new IOException("Source transaction journal is invalid");
        String[] header = lines.get(0).split("\\t", -1);
        if (header.length != 7 || !JOURNAL_VERSION.equals(header[0])) throw new IOException("Source transaction journal is invalid");
        Journal result = new Journal(decoded(header[1]), decoded(header[2]), canonicalRoot(java.nio.file.Paths.get(decoded(header[3]))),
                decoded(header[4]), decoded(header[5]), decoded(header[6]));
        for (int line = 1; line < lines.size(); line++) {
            String[] fields = lines.get(line).split("\\t", -1);
            if (fields.length != 5 || !"F".equals(fields[0]) || Integer.parseInt(fields[1]) != result.files.size())
                throw new IOException("Source transaction journal is invalid");
            String before = "-".equals(fields[3]) ? null : fields[3];
            String after = "-".equals(fields[4]) ? null : fields[4];
            if (before != null && !isDigest(before) || after != null && !isDigest(after))
                throw new IOException("Source transaction journal is invalid");
            result.files.add(new JournalFile(safeRelative(decoded(fields[2])), before, after));
        }
        if (result.files.isEmpty()) throw new IOException("Source transaction journal is invalid");
        return result;
    }

    private static Path canonicalRoot(Path root) throws IOException {
        Path absolute = root.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(absolute) || !Files.isDirectory(absolute, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Source root is unavailable");
        Path real = absolute.toRealPath();
        if (!absolute.equals(real)) throw new IOException("Source root is unsafe");
        return real;
    }

    private static Path resolveWithoutLinks(Path root, String relative) throws IOException {
        Path target = root.resolve(relative.replace('/', java.io.File.separatorChar)).normalize();
        if (!target.startsWith(root) || target.equals(root)) throw new IOException("Source path is unsafe");
        Path current = root;
        Path rel = root.relativize(target);
        for (Path segment : rel) {
            current = current.resolve(segment);
            if (Files.isSymbolicLink(current)) throw new IOException("Source path contains an unsafe symlink");
        }
        return target;
    }

    private static void createDirectoriesWithoutLinks(Path root, Path parent) throws IOException {
        Path relative = root.relativize(parent);
        Path current = root;
        for (Path part : relative) {
            current = current.resolve(part);
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(current) || !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("Source directory is unsafe");
            } else {
                Files.createDirectory(current);
                forceDirectory(current.getParent());
            }
        }
    }

    private static void removeEmptyParents(Path root, Path parent) throws IOException {
        Path current = parent;
        while (current != null && !current.equals(root) && current.startsWith(root)) {
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) { current = current.getParent(); continue; }
            if (Files.isSymbolicLink(current) || !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) return;
            try (java.util.stream.Stream<Path> contents = Files.list(current)) {
                if (contents.findAny().isPresent()) return;
            }
            Files.deleteIfExists(current);
            forceDirectory(current.getParent());
            current = current.getParent();
        }
    }

    private static boolean validCommitMarker(Path marker, String expectedRevision) throws IOException {
        if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) return false;
        if (Files.isSymbolicLink(marker) || !Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) || Files.size(marker) > 256)
            return false;
        String value = new String(Files.readAllBytes(marker), StandardCharsets.UTF_8).trim();
        return expectedRevision.equals(value);
    }

    private static boolean committedFilesMatch(Journal journal) {
        try {
            for (JournalFile file : journal.files) {
                Path target = resolveWithoutLinks(journal.root, file.path);
                boolean exists = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
                if (file.afterHash == null) {
                    if (exists) return false;
                } else if (!exists || Files.isSymbolicLink(target)
                        || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                        || !file.afterHash.equals(hashFile(target))) return false;
            }
            return true;
        } catch (Exception unsafeOrUnreadable) {
            return false;
        }
    }

    private static String safeRelative(String value) throws IOException {
        if (value == null || value.isEmpty() || value.indexOf('\0') >= 0 || value.indexOf('\\') >= 0
                || value.length() > 512 || value.startsWith("/") || value.matches("^[A-Za-z]:.*"))
            throw new IOException("Source path is unsafe");
        String[] parts = value.split("/", -1);
        for (String part : parts) if (part.isEmpty() || part.length() > 128 || ".".equals(part) || "..".equals(part)
                || part.indexOf(':') >= 0 || hasControl(part)) throw new IOException("Source path is unsafe");
        return String.join("/", parts);
    }

    private static boolean hasControl(String value) {
        for (int index = 0; index < value.length(); index++) if (Character.isISOControl(value.charAt(index))) return true;
        return false;
    }

    private static void copyForced(Path source, Path destination) throws IOException {
        long size = Files.size(source);
        if (size > MAX_FILE_BYTES) throw new IOException("Source file exceeds its transaction limit");
        try (FileChannel in = FileChannel.open(source, StandardOpenOption.READ);
             FileChannel out = FileChannel.open(destination, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            ByteBuffer buffer = ByteBuffer.allocate(8192);
            long copied = 0L;
            int count;
            while ((count = in.read(buffer)) >= 0) {
                copied += count;
                if (copied > MAX_FILE_BYTES) throw new IOException("Source file exceeds its transaction limit");
                buffer.flip();
                while (buffer.hasRemaining()) out.write(buffer);
                buffer.clear();
            }
            out.force(true);
        }
        setPrivate(destination);
    }

    private static void writeForced(Path path, byte[] bytes) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) channel.write(buffer);
            channel.force(true);
        }
        setPrivate(path);
    }

    private static void writeForcedAtomically(Path path, byte[] bytes) throws IOException {
        Path temporary = Files.createTempFile(path.getParent(), ".att-source-marker-", ".tmp");
        try {
            writeReplace(temporary, bytes);
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            forceDirectory(path.getParent());
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void writeReplace(Path path, byte[] bytes) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) channel.write(buffer);
            channel.force(true);
        }
        setPrivate(path);
    }

    private static void forceDirectory(Path directory) {
        if (directory == null) return;
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) { channel.force(true); }
        catch (IOException | UnsupportedOperationException unsupported) { /* Directory fsync is not supported by every provider. */ }
    }

    private static String hashFile(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (java.io.InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) >= 0) digest.update(buffer, 0, count);
        }
        return hex(digest.digest());
    }

    private static String hash(byte[] bytes) throws Exception { return hex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
    private static String hex(byte[] bytes) {
        StringBuilder value = new StringBuilder(bytes.length * 2);
        for (byte item : bytes) value.append(String.format("%02x", item & 255));
        return value.toString();
    }
    private static boolean isDigest(String value) { return value != null && value.matches("[a-f0-9]{64}"); }
    private static String encoded(String value) { return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8)); }
    private static String decoded(String value) throws IOException {
        try { return new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8); }
        catch (IllegalArgumentException invalid) { throw new IOException("Source transaction journal is invalid"); }
    }

    private static void privateDirectory(Path directory) throws IOException {
        if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(directory))
            throw new IOException("Private source transaction storage is unsafe");
        Files.createDirectories(directory);
        setPrivate(directory);
    }

    private static void setPrivate(Path path) throws IOException {
        try { Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions.fromString(
                Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) ? "rwx------" : "rw-------")); }
        catch (UnsupportedOperationException unsupported) {
            boolean directory=Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS);
            boolean safe=path.toFile().setReadable(false,false)&&path.toFile().setWritable(false,false)
                    &&(!directory||path.toFile().setExecutable(false,false))
                    &&path.toFile().setReadable(true,true)&&path.toFile().setWritable(true,true)
                    &&(!directory||path.toFile().setExecutable(true,true));
            if(!safe)throw new IOException("Source transaction storage cannot be protected from other principals",unsupported);
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isSymbolicLink(root)) throw new IOException("Unsafe source transaction entry");
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.delete(file); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
                if (failure != null) throw failure;
                Files.delete(directory); return FileVisitResult.CONTINUE;
            }
        });
    }

    private void cleanupCommitted(Path transaction) throws IOException {
        // A durable commit marker remains until after the journal is gone and backups are no longer needed.
        Files.deleteIfExists(transaction.resolve("journal"));
        forceDirectory(transaction);
        deleteTree(transaction.resolve("before"));
        deleteTree(transaction.resolve("after"));
        Files.deleteIfExists(transaction.resolve("COMMITTED"));
        forceDirectory(transaction);
        Files.deleteIfExists(transaction);
        forceDirectory(transactionRoot);
    }

    private void cleanupRolledBack(Path transaction) throws IOException {
        // Published files are restored before removing the journal, making later orphan cleanup harmless.
        Files.deleteIfExists(transaction.resolve("journal"));
        forceDirectory(transaction);
        deleteTree(transaction.resolve("before"));
        deleteTree(transaction.resolve("after"));
        Files.deleteIfExists(transaction.resolve("COMMITTED"));
        forceDirectory(transaction);
        Files.deleteIfExists(transaction);
        forceDirectory(transactionRoot);
    }

    private static final class PreparedWrite {
        final String path;
        final byte[] bytes;
        final String expectedHash;
        PreparedWrite(String path, byte[] bytes, String expectedHash) {
            this.path = path; this.bytes = bytes == null ? null : bytes.clone(); this.expectedHash = expectedHash;
        }
    }

    private static final class Journal {
        final String domain, scopeId, actor, beforeRevision, afterRevision;
        final Path root;
        final List<JournalFile> files = new ArrayList<JournalFile>();
        Journal(String domain, String scopeId, Path root, String actor, String beforeRevision, String afterRevision) {
            this.domain = domain; this.scopeId = scopeId; this.root = root; this.actor = actor;
            this.beforeRevision = beforeRevision; this.afterRevision = afterRevision;
        }
    }

    private static final class JournalFile {
        final String path, beforeHash, afterHash;
        JournalFile(String path, String beforeHash, String afterHash) {
            this.path = path; this.beforeHash = beforeHash; this.afterHash = afterHash;
        }
    }

    private static final class RevisionJournal {
        final String transactionId, domain, scopeId, actor, action, beforeRevision, afterRevision;
        final String beforeId, afterId, afterTreeDigest, requestId, validationRevision, activationStatus, createdAt, outcome;
        final String restoredFromSnapshotId;
        final Path sourceRoot;
        final List<String> resources;
        RevisionJournal(String transactionId, String domain, String scopeId, Path sourceRoot, String actor,
                        String action, String beforeRevision, String afterRevision, String beforeId, String afterId,
                        String afterTreeDigest, String requestId, String validationRevision, String activationStatus,
                        String createdAt,String restoredFromSnapshotId,String outcome,List<String> resources) {
            this.transactionId = transactionId; this.domain = domain; this.scopeId = scopeId;
            this.sourceRoot = sourceRoot; this.actor = actor; this.action = action;
            this.beforeRevision = beforeRevision; this.afterRevision = afterRevision; this.beforeId = beforeId;
            this.afterId = afterId; this.afterTreeDigest = afterTreeDigest; this.requestId = requestId;
            this.validationRevision = validationRevision; this.activationStatus = activationStatus; this.createdAt = createdAt;
            this.restoredFromSnapshotId=restoredFromSnapshotId;
            this.outcome=outcome;
            this.resources = Collections.unmodifiableList(new ArrayList<>(resources));
        }
        AuditRecord record(String outcome) {
            return new AuditRecord(transactionId, actor, domain, scopeId, action, outcome,
                    beforeRevision, afterRevision, requestId, resources, beforeId, afterId, validationRevision,
                    activationStatus, createdAt,restoredFromSnapshotId);
        }
    }
}
