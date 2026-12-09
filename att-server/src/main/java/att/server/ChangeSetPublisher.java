package att.server;

import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.Lock;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import att.server.api.source.SourceManagementContracts.ImpactAcknowledgement;
import att.server.api.source.SourceManagementContracts.ImpactReport;

/** Shared, domain-separated Draft -> Validate -> Review -> Publish workflow for source files. */
final class ChangeSetPublisher implements AutoCloseable {
    static final String PACKAGE_SOURCE = "PACKAGE_SOURCE";
    static final String CENTRAL_RUNTIME_CONFIG = "CENTRAL_RUNTIME_CONFIG";
    static final String CENTRAL_SCOPE_ID = "central-runtime-config";
    static final int MAX_OPERATIONS = 32;
    static final int MAX_FILES = 64;
    static final int MAX_FILE_BYTES = 4 * 1024 * 1024;
    static final int MAX_CHANGE_BYTES = 8 * 1024 * 1024;
    static final int MAX_DRAFT_BYTES = 64 * 1024 * 1024;
    static final int MAX_HISTORY_PAGE_SIZE = 100;
    static final int MAX_HISTORY_OFFSET = 100000;
    static final int MAX_HISTORY_RECORDS = 500;
    static final int MAX_REVISION_FILES = 20000;
    static final long MAX_REVISION_BYTES = 512L * 1024L * 1024L;
    static final long MAX_REVISION_FILE_BYTES = 64L * 1024L * 1024L;
    private static final int MAX_WORKBOOK_ENTRIES = 512;
    private static final long MAX_WORKBOOK_EXPANDED_BYTES = 32L * 1024L * 1024L;
    private static final long MAX_WORKBOOK_EXPANSION_RATIO = 200L;
    private static final int MAX_REVIEW_DIFF_BYTES = 32 * 1024;
    private static final int MAX_REVIEW_DIFF_LINES = 400;
    private static final Pattern FILE_EXPRESSION = Pattern.compile("&\\{([^{}\\r\\n]{1,512})\\}");
    private static final Set<String> TEXT_EXTENSIONS = set("yaml", "yml", "xml", "json", "csv", "tsv", "txt", "sql", "properties", "md", "xlsx", "xls");
    private static final Set<String> BINARY_EXTENSIONS = set("xlsx", "xls");
    // Runtime source and validation closure is wider than the owner editing allowlist.
    // A referenced Tool script or binary File Expression can change execution even
    // when online editing of its extension is forbidden.
    private static final Set<String> CENTRAL_REFERENCE_EXTENSIONS = set("yaml", "yml", "xml", "json", "csv", "tsv", "txt", "sql",
            "properties", "md", "sh", "bash", "py", "js", "ts", "groovy", "rb", "pl", "ps1", "bat", "cmd", "xsd", "wsdl", "html",
            "graphql", "gql");

    interface Access {
        Scope resolve(String domain, String scopeId, String actor, boolean systemSettingsWrite) throws Exception;
    }
    interface CandidateValidator { ValidationResult validate(Candidate candidate) throws Exception; }
    /** Optional Worker/package validation for configured Package mirror imports. */
    interface ConfiguredImportValidator {
        void validate(String packageId, Path configuredRoot, Path candidateRoot) throws Exception;
    }
    interface SnapshotGenerator {
        byte[] generate(Candidate candidate, String workbookPath) throws Exception;
        default void release(byte[] snapshot) { }
    }
    interface ConfigPublishGate { GateDecision authorize(Candidate candidate, Map<String, Object> review) throws Exception; }
    static final class HistoryBatch {
        final List<SourceFileTransaction.AuditRecord> records;
        final long total;
        HistoryBatch(List<SourceFileTransaction.AuditRecord> records,long total) {
            this.records=Collections.unmodifiableList(new ArrayList<>(records));this.total=total;
        }
    }
    interface Audit {
        void record(String actor, String action, String domain, String scopeId, String detail) throws Exception;
        default HistoryBatch history(String domain,String scopeId,int offset,int limit) throws Exception {
            return new HistoryBatch(Collections.emptyList(),0);
        }
        default void recordCommitted(SourceFileTransaction.AuditRecord record) throws Exception {
            record(record.actor, record.action, record.domain, record.scopeId,
                    "transactionId=" + record.transactionId + " before=" + record.beforeRevision
                            + " after=" + record.afterRevision + " outcome=" + record.outcome
                            + " requestId=" + String.valueOf(record.requestId) + " resources=" + String.join(",", record.resources));
        }
    }

    static final class Scope {
        final String domain;
        final String scopeId;
        final Path root;
        final Path centralRoot;
        final String registryRevision;
        final String schemaRevision;

        Scope(String domain, String scopeId, Path root, Path centralRoot, String registryRevision, String schemaRevision) {
            this.domain = domain;
            this.scopeId = scopeId;
            this.root = root;
            this.centralRoot = centralRoot;
            this.registryRevision = registryRevision;
            this.schemaRevision = schemaRevision;
        }
    }

    static final class OperationInput {
        final String operation;
        final String path;
        final String targetPath;
        final byte[] content;

        OperationInput(String operation, String path, String targetPath, byte[] content) {
            this.operation = operation;
            this.path = path;
            this.targetPath = targetPath;
            this.content = content == null ? null : content.clone();
        }

        static OperationInput create(String path, byte[] content) { return new OperationInput("create", path, null, content); }
        static OperationInput replace(String path, byte[] content) { return new OperationInput("replace", path, null, content); }
        static OperationInput delete(String path) { return new OperationInput("delete", path, null, null); }
        static OperationInput move(String path, String targetPath) { return new OperationInput("move", path, targetPath, null); }
    }

    static final class ValidationResult {
        final boolean valid;
        final String revision;
        final String code;
        final att.server.api.source.SourceManagementContracts.RevisionSet revisions;
        private ValidationResult(boolean valid, String revision, String code,
                                 att.server.api.source.SourceManagementContracts.RevisionSet revisions) {
            this.valid = valid; this.revision = revision; this.code = code; this.revisions = revisions;
        }
        static ValidationResult accepted(String revision) { return accepted(revision, null); }
        static ValidationResult accepted(String revision,
                att.server.api.source.SourceManagementContracts.RevisionSet revisions) {
            return new ValidationResult(true, revision, null, revisions);
        }
        static ValidationResult rejected(String code) { return new ValidationResult(false, null, safeCode(code), null); }
    }

    static final class GateDecision {
        final boolean allowed;
        final boolean stale;
        final String approvalRevision;
        final String code;
        private GateDecision(boolean allowed, boolean stale, String approvalRevision, String code) {
            this.allowed = allowed; this.stale = stale; this.approvalRevision = approvalRevision; this.code = code;
        }
        static GateDecision allow(String approvalRevision) { return new GateDecision(true, false, approvalRevision, null); }
        static GateDecision block(String code) { return new GateDecision(false, false, null, safeCode(code)); }
        static GateDecision stale(String code) { return new GateDecision(false, true, null, safeCode(code)); }
    }

    static final class Candidate {
        private final String id;
        final Scope scope;
        final String actor;
        private final Map<String, byte[]> changes;
        private final Map<String, String> expectedHashes;
        private final List<Diff> diff;
        private final String sourceRevision;
        private final String registryRevision;
        private final String manifestRevision;
        private final String configRevision;
        private final String schemaRevision;
        private final RevisionState base;

        private Candidate(Draft draft) {
            this.id = draft.id;
            this.scope = draft.scope;
            this.actor = draft.actor;
            this.changes = cloneChanges(draft.changes);
            this.expectedHashes = new LinkedHashMap<String, String>(draft.expectedHashes);
            this.diff = immutableDiff(draft.diff);
            this.sourceRevision = draft.base.sourceRevision;
            this.registryRevision = draft.base.registryRevision;
            this.manifestRevision = draft.base.manifestRevision;
            this.configRevision = draft.base.configRevision;
            this.schemaRevision = draft.base.schemaRevision;
            this.base = draft.base;
        }

        String domain() { return scope.domain; }
        String scopeId() { return scope.scopeId; }
        Path root() { return scope.root; }
        String sourceRevision() { return sourceRevision; }
        String registryRevision() { return registryRevision; }
        String manifestRevision() { return manifestRevision; }
        String configRevision() throws Exception {
            if (!CENTRAL_RUNTIME_CONFIG.equals(scope.domain)) return configRevision;
            Map<String, String> hashes = new LinkedHashMap<String, String>(base.centralIndex.hashes);
            for (Map.Entry<String, byte[]> entry : changes.entrySet()) {
                if (entry.getValue() == null) hashes.remove(entry.getKey());
                else hashes.put(entry.getKey(), hash(entry.getValue()));
            }
            return digestHashes(hashes);
        }
        String schemaRevision() { return schemaRevision; }
        String changeSetId() { return id; }
        String packageSourceRevision() throws Exception {
            if (!PACKAGE_SOURCE.equals(scope.domain)) return null;
            return att.server.api.source.PackageSourceRevision.digest(scope.root, changes);
        }
        List<Map<String, Object>> changedFiles() { return diffView(diff); }
        Set<String> paths() { return Collections.unmodifiableSet(new HashSet<String>(changes.keySet())); }
        String packageBaseHash(String logicalPath) { return base.packageIndex.hashes.get(logicalPath); }
        long packageBaseSize(String logicalPath) {
            Path path = base.packageIndex.files.get(logicalPath);
            try { return path == null ? 0L : Files.size(path); }
            catch (IOException failure) { return 0L; }
        }

        /** Effective logical paths in this candidate's own source tree, including unchanged files. */
        Set<String> files() {
            Map<String, Path> indexed = PACKAGE_SOURCE.equals(scope.domain) ? base.packageIndex.files : base.centralIndex.files;
            Set<String> result = new java.util.TreeSet<String>(indexed.keySet());
            for (Map.Entry<String, byte[]> entry : changes.entrySet()) {
                if (entry.getValue() == null) result.remove(entry.getKey());
                else result.add(entry.getKey());
            }
            return Collections.unmodifiableSet(result);
        }

        /** Central Config closure pinned with a Package draft's source fence. */
        Set<String> centralFiles() {
            return Collections.unmodifiableSet(new java.util.TreeSet<String>(base.centralIndex.files.keySet()));
        }

        byte[] readCentral(String logicalPath) throws IOException {
            String path = normalizePath(logicalPath);
            Path source = base.centralIndex.files.get(path);
            if (source == null) return null;
            if (Files.isSymbolicLink(source) || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Pinned central source is unavailable");
            byte[] bytes = readBounded(source, MAX_REVISION_FILE_BYTES);
            String expected = base.centralIndex.hashes.get(path);
            if (!matchesHash(expected, bytes)) throw new IOException("Pinned central source changed");
            return bytes;
        }

        /** Trusted base Config bytes bound to this candidate's source fence. */
        byte[] readBaseCentral(String logicalPath) throws IOException {
            String path = normalizePath(logicalPath);
            Path source = base.centralIndex.files.get(path);
            if (source == null) return null;
            if (Files.isSymbolicLink(source) || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Pinned central baseline is unavailable");
            byte[] bytes = readBounded(source, MAX_REVISION_FILE_BYTES);
            if (!matchesHash(base.centralIndex.hashes.get(path), bytes))
                throw new IOException("Pinned central baseline changed");
            return bytes;
        }

        byte[] read(String logicalPath) throws IOException {
            String path = normalizePath(logicalPath);
            if (changes.containsKey(path)) {
                byte[] value = changes.get(path);
                return value == null ? null : value.clone();
            }
            Path source = checkedPath(scope.root, path);
            if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS)) return null;
            if (Files.isSymbolicLink(source) || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Candidate source is unavailable");
            byte[] bytes = readBounded(source, MAX_REVISION_FILE_BYTES);
            ScanIndex index = PACKAGE_SOURCE.equals(scope.domain) ? base.packageIndex : base.centralIndex;
            String expected = index.hashes.get(path);
            if (!matchesHash(expected, bytes)) throw new IOException("Pinned candidate source changed");
            return bytes;
        }
    }

    static final class Denied extends RuntimeException { Denied() { super("Source editing is not authorized"); } }
    static final class Missing extends RuntimeException { Missing() { super("Change Set was not found"); } }
    static final class Conflict extends RuntimeException {
        final String code;
        Conflict() { this("ATT-CHANGESET-CONFLICT", "Source revision changed"); }
        Conflict(String code) { this(code, "Impact inputs changed; request a fresh report and review before publishing"); }
        private Conflict(String code, String message) { super(message); this.code = safeCode(code); }
    }
    static final class Capacity extends RuntimeException { Capacity() { super("Change Set capacity is full"); } }
    static final class Busy extends RuntimeException { Busy() { super("Source readers are still using the published revision"); } }
    static final class ValidationRejected extends RuntimeException {
        final String code;
        ValidationRejected(String code) { super("Candidate source validation was rejected"); this.code = safeCode(code); }
    }

    private static final class RevisionState {
        final String sourceRevision, registryRevision, manifestRevision, configRevision, schemaRevision;
        final String packageTreeRevision, centralTreeRevision;
        final ScanIndex packageIndex, centralIndex;
        RevisionState(String sourceRevision, String registryRevision, String manifestRevision, String configRevision,
                      String schemaRevision, String packageTreeRevision, String centralTreeRevision,
                      ScanIndex packageIndex, ScanIndex centralIndex) {
            this.sourceRevision = sourceRevision; this.registryRevision = registryRevision;
            this.manifestRevision = manifestRevision; this.configRevision = configRevision;
            this.schemaRevision = schemaRevision; this.packageTreeRevision = packageTreeRevision;
            this.centralTreeRevision = centralTreeRevision; this.packageIndex = packageIndex; this.centralIndex = centralIndex;
        }
        boolean same(RevisionState other) {
            return other != null && equal(sourceRevision, other.sourceRevision) && equal(registryRevision, other.registryRevision)
                    && equal(manifestRevision, other.manifestRevision) && equal(configRevision, other.configRevision)
                    && equal(schemaRevision, other.schemaRevision);
        }
    }

    private static final class ScanIndex {
        final Map<String, Path> files = new LinkedHashMap<String, Path>();
        final Map<String, String> hashes = new LinkedHashMap<String, String>();
        final Map<String, String> caseNames = new LinkedHashMap<String, String>();
        long bytes;
    }

    private static final class Diff {
        final String operation, path, targetPath, oldHash;
        String newHash;
        final long oldBytes;
        long newBytes;
        final boolean automatic;
        int referenceUpdates;
        Diff(String operation, String path, String targetPath, String oldHash, String newHash,
             long oldBytes, long newBytes, boolean automatic) {
            this.operation = operation; this.path = path; this.targetPath = targetPath; this.oldHash = oldHash;
            this.newHash = newHash; this.oldBytes = oldBytes; this.newBytes = newBytes; this.automatic = automatic;
        }
    }

    private static final class Draft {
        final String id, actor;
        final Scope scope;
        final RevisionState base;
        final Instant expires;
        final Map<String, byte[]> changes;
        final Map<String, String> expectedHashes;
        final List<Diff> diff;
        final Map<String, SnapshotAuthorization> generatedSnapshots = new LinkedHashMap<String, SnapshotAuthorization>();
        String validationRevision;
        att.server.api.source.SourceManagementContracts.RevisionSet validationRevisions;
        String restoreSnapshotId;
        boolean reviewed;
        boolean publishing;
        Draft(String id, String actor, Scope scope, RevisionState base, Instant expires, Map<String, byte[]> changes,
              Map<String, String> expectedHashes, List<Diff> diff) {
            this.id = id; this.actor = actor; this.scope = scope; this.base = base; this.expires = expires;
            this.changes = cloneChanges(changes); this.expectedHashes = new LinkedHashMap<String, String>(expectedHashes);
            this.diff = new ArrayList<Diff>(immutableDiff(diff));
        }
    }

    private static final class SnapshotAuthorization {
        final String workbookPath, workbookHash, sidecarPath, sidecarHash, snapshotHash;
        SnapshotAuthorization(String workbookPath, String workbookHash, String sidecarPath,
                              String sidecarHash, String snapshotHash) {
            this.workbookPath = workbookPath; this.workbookHash = workbookHash;
            this.sidecarPath = sidecarPath; this.sidecarHash = sidecarHash; this.snapshotHash = snapshotHash;
        }
    }

    private final Clock clock;
    private final int maxDrafts, maxDraftsPerActor, ttlSeconds;
    private final Access access;
    private final CandidateValidator validator;
    private final ConfigPublishGate configGate;
    private final SnapshotGenerator snapshotGenerator;
    private final ConfigImpactAnalyzer impactAnalyzer;
    private final Audit audit;
    private final SourceFileTransaction transaction;
    private final Lock sourceReadLock;
    private final Map<String, Draft> drafts = new LinkedHashMap<String, Draft>();
    private long stagedBytes;
    private volatile ConfiguredImportValidator configuredImportValidator;

    ChangeSetPublisher(Clock clock, int maxDrafts, int maxDraftsPerActor, int ttlSeconds, Access access,
                       CandidateValidator validator, ConfigPublishGate configGate, Audit audit,
                       SourceFileTransaction transaction) {
        this(clock, maxDrafts, maxDraftsPerActor, ttlSeconds, access, validator, configGate, audit, transaction, null);
    }

    ChangeSetPublisher(Clock clock, int maxDrafts, int maxDraftsPerActor, int ttlSeconds, Access access,
                       CandidateValidator validator, ConfigPublishGate configGate, Audit audit,
                       SourceFileTransaction transaction, SnapshotGenerator snapshotGenerator) {
        this(clock, maxDrafts, maxDraftsPerActor, ttlSeconds, access, validator, configGate, audit,
                transaction, snapshotGenerator, null);
    }

    ChangeSetPublisher(Clock clock, int maxDrafts, int maxDraftsPerActor, int ttlSeconds, Access access,
                       CandidateValidator validator, ConfigPublishGate configGate, Audit audit,
                       SourceFileTransaction transaction, SnapshotGenerator snapshotGenerator,
                       ConfigImpactAnalyzer impactAnalyzer) {
        this.clock = clock; this.maxDrafts = maxDrafts; this.maxDraftsPerActor = maxDraftsPerActor;
        this.ttlSeconds = ttlSeconds; this.access = access; this.validator = validator;
        this.configGate = configGate; this.audit = audit; this.transaction = transaction;
        this.snapshotGenerator = snapshotGenerator;
        this.impactAnalyzer = impactAnalyzer;
        this.sourceReadLock = transaction.readLock();
    }

    static CandidateValidator unavailableValidator() {
        return candidate -> ValidationResult.rejected("ATT-CHANGESET-VALIDATOR-UNAVAILABLE");
    }

    static ConfigPublishGate unavailableConfigGate() {
        return (candidate, review) -> GateDecision.block("ATT-CONFIG-PRECOMMIT-UNAVAILABLE");
    }

    void setConfiguredImportValidator(ConfiguredImportValidator validator) {
        this.configuredImportValidator = validator;
    }

    synchronized Map<String, Object> stage(String domain, String scopeId, String actor, boolean systemSettingsWrite,
                                            String expectedSourceRevision, String expectedRegistryRevision,
                                            List<OperationInput> operations) throws Exception {
        return stage(domain, scopeId, actor, systemSettingsWrite, expectedSourceRevision, expectedRegistryRevision, operations, null);
    }

    synchronized Map<String, Object> stage(String domain, String scopeId, String actor, boolean systemSettingsWrite,
                                            String expectedSourceRevision, String expectedRegistryRevision,
                                            List<OperationInput> operations, String requestId) throws Exception {
        sourceReadLock.lock();
        try {
        Scope scope = authorizedScope(domain, scopeId, actor, systemSettingsWrite);
        expire();
        if (operations == null || operations.isEmpty() || operations.size() > MAX_OPERATIONS)
            throw new IllegalArgumentException("A Change Set must contain between 1 and 32 file operations");
        if (expectedSourceRevision == null) throw new IllegalArgumentException("baseSourceRevision is required");
        if (PACKAGE_SOURCE.equals(domain) && expectedRegistryRevision == null)
            throw new IllegalArgumentException("registryRevision is required for package source edits");
        if (!PACKAGE_SOURCE.equals(domain) && expectedRegistryRevision != null)
            throw new IllegalArgumentException("registryRevision does not apply to central source edits");
        RevisionState base = state(scope);
        if (!base.sourceRevision.equals(requireDigest(expectedSourceRevision))) throw new Conflict();
        if (!equal(expectedRegistryRevision, base.registryRevision)) throw new Conflict();
        if (drafts.size() >= maxDrafts || actorDraftCount(actor) >= maxDraftsPerActor) throw new Capacity();

        Normalized normalized = normalizeOperations(scope, base, operations);
        if (stagedBytes + normalized.byteCount > MAX_DRAFT_BYTES) throw new Capacity();
        String id = "C" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
        Draft draft = new Draft(id, actor, scope, base, clock.instant().plusSeconds(ttlSeconds),
                normalized.changes, normalized.expectedHashes, normalized.diff);
        audit.record(actor, "SOURCE_CHANGE_SET_STAGE", domain, scopeId,
                auditDetail(requestId, "changeSetId=" + id + " before=" + base.sourceRevision
                        + " outcome=STAGED paths=" + pathList(draft.diff)));
        drafts.put(id, draft); stagedBytes += normalized.byteCount;
        return view(draft, "draft");
        } finally { sourceReadLock.unlock(); }
    }

    synchronized Map<String,String> currentRevisions(String domain,String scopeId,String actor,boolean systemSettingsWrite) throws Exception {
        sourceReadLock.lock();
        try {
            RevisionState current=state(authorizedScope(domain,scopeId,actor,systemSettingsWrite));
            Map<String,String> result=new LinkedHashMap<>();
            result.put("baseSourceRevision",current.sourceRevision);
            if(current.registryRevision!=null)result.put("registryRevision",current.registryRevision);
            return Collections.unmodifiableMap(result);
        } finally { sourceReadLock.unlock(); }
    }

    synchronized Map<String,Object> sourceHistory(String domain,String scopeId,String actor,boolean systemSettingsWrite,
                                                   int offset,int limit) throws Exception {
        validateHistoryPage(offset,limit);
        sourceReadLock.lock();
        try {
            Scope scope=historyScope(domain,scopeId,actor,systemSettingsWrite);
            Map<String,Object> result=historyResponse(domain,scopeId,audit.history(domain,scopeId,offset,limit),offset,limit,true);
            RevisionState current=state(scope);result.put("currentSourceRevision",current.sourceRevision);
            if(current.registryRevision!=null)result.put("registryRevision",current.registryRevision);
            return result;
        } finally { sourceReadLock.unlock(); }
    }

    /** Safe summary for an authenticated Package operator who is not its source owner. */
    synchronized Map<String,Object> sourceHistorySummary(String packageId,int offset,int limit) throws Exception {
        validateHistoryPage(offset,limit);
        return historyResponse(PACKAGE_SOURCE,packageId,audit.history(PACKAGE_SOURCE,packageId,offset,limit),
                offset,limit,false);
    }

    synchronized Map<String,Object> sourceHistoryDiffSummary(String packageId,String beforeSnapshotId,
                                                              String afterSnapshotId) throws Exception {
        String before=requireSnapshotId(beforeSnapshotId),after=requireSnapshotId(afterSnapshotId);
        HistoryBatch first=audit.history(PACKAGE_SOURCE,packageId,0,MAX_HISTORY_PAGE_SIZE);
        for(int offset=0;offset<first.total&&offset<=MAX_HISTORY_OFFSET;offset+=MAX_HISTORY_PAGE_SIZE) {
            HistoryBatch page=offset==0?first:audit.history(PACKAGE_SOURCE,packageId,offset,MAX_HISTORY_PAGE_SIZE);
            for(SourceFileTransaction.AuditRecord record:page.records)
                if(before.equals(record.beforeSnapshotId)&&after.equals(record.afterSnapshotId)) {
                    Map<String,Object> item=new LinkedHashMap<>();item.put("createdAt",record.createdAt);
                    item.put("action",safeHistoryAction(record.action));item.put("changedResourceCount",record.resources.size());
                    item.put("contentAvailable",Boolean.FALSE);item.put("redacted",Boolean.TRUE);
                    Map<String,Object> result=new LinkedHashMap<>();result.put("schemaVersion","att-source-history-diff/v1");
                    result.put("domain",PACKAGE_SOURCE);result.put("scopeId",packageId);result.put("items",List.of(item));
                    result.put("total",1);result.put("hasMore",false);result.put("noStore",Boolean.TRUE);return result;
                }
        }
        throw new Missing();
    }

    private static Map<String,Object> historyResponse(String domain,String scopeId,HistoryBatch batch,
                                                       int offset,int limit,boolean includeSourceDetails) {
        List<Map<String,Object>> items=new ArrayList<>();
        for(SourceFileTransaction.AuditRecord record:batch.records) {
            Map<String,Object> item=new LinkedHashMap<>();
            item.put("transactionId",record.transactionId);item.put("domain",record.domain);
            item.put("createdAt",record.createdAt);item.put("action",safeHistoryAction(record.action));
            item.put("outcome",record.outcome);item.put("beforeRevision",record.beforeRevision);
            item.put("afterRevision",record.afterRevision);item.put("validationRevision",record.validationRevision);
            item.put("activationStatus",record.activationStatus);
            if(includeSourceDetails) {
                if(record.restoredFromSnapshotId!=null)item.put("restoredFromSnapshotId",safeSnapshotId(record.restoredFromSnapshotId));
                item.put("author",safeHistoryActor(record.actor));
                item.put("beforeSnapshotId",safeSnapshotId(record.beforeSnapshotId));
                item.put("afterSnapshotId",safeSnapshotId(record.afterSnapshotId));
                List<String> paths=new ArrayList<>();
                for(String path:record.resources)if(historyAllowedPath(domain,path))paths.add(path);
                item.put("changedResources",paths);
                item.put("revisionsAvailable",safeSnapshotId(record.beforeSnapshotId)!=null
                        &&safeSnapshotId(record.afterSnapshotId)!=null);
            } else {
                item.remove("beforeRevision");item.remove("afterRevision");item.remove("validationRevision");
                item.remove("activationStatus");item.put("changedResourceCount",record.resources.size());
            }
            items.add(item);
        }
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("schemaVersion","att-source-history/v1");result.put("domain",domain);result.put("scopeId",scopeId);
        result.put("items",items);result.put("offset",offset);result.put("limit",limit);result.put("total",batch.total);
        result.put("hasMore",offset+(long)items.size()<batch.total);result.put("noStore",Boolean.TRUE);
        Map<String,Object> retention=new LinkedHashMap<>();
        retention.put("policy","latest_committed_transactions_per_source_scope");
        retention.put("transactionLimit",MAX_HISTORY_RECORDS);retention.put("retainedTransactions",batch.total);
        retention.put("state",batch.total>MAX_HISTORY_RECORDS?"cleanup_pending":"within_limit");
        result.put("retention",retention);
        return result;
    }

    synchronized Map<String,Object> sourceHistoryDiff(String domain,String scopeId,String actor,boolean systemSettingsWrite,
                                                       String beforeSnapshotId,String afterSnapshotId,String selectedPath,
                                                       int offset,int limit) throws Exception {
        validateHistoryPage(offset,limit);sourceReadLock.lock();
        try {
            Scope scope=historyScope(domain,scopeId,actor,systemSettingsWrite);
            String beforeId=requireSnapshotId(beforeSnapshotId),afterId=requireSnapshotId(afterSnapshotId);
            Path revisionStoreRoot=historyStoreRoot(domain,scopeId);
            Path beforeRoot=transaction.revisionRoot(domain,scopeId,revisionStoreRoot,beforeId);
            Path afterRoot=transaction.revisionRoot(domain,scopeId,revisionStoreRoot,afterId);
            ScanIndex before=scan(beforeRoot,domain),after=scan(afterRoot,domain);
            Set<String> all=new java.util.TreeSet<>();all.addAll(before.hashes.keySet());all.addAll(after.hashes.keySet());
            List<Map<String,Object>> changed=new ArrayList<>();
            for(String path:all) {
                if(!historyAllowedPath(domain,path))continue;
                String oldHash=before.hashes.get(path),newHash=after.hashes.get(path);
                if(equal(oldHash,newHash))continue;
                Map<String,Object> item=new LinkedHashMap<>();item.put("path",path);
                item.put("change",oldHash==null?"added":newHash==null?"deleted":"modified");
                Path oldFile=before.files.get(path),newFile=after.files.get(path);
                item.put("beforeBytes",oldFile==null?0L:Files.size(oldFile));
                item.put("afterBytes",newFile==null?0L:Files.size(newFile));
                changed.add(item);
            }
            int start=selectedPath==null?Math.min(offset,changed.size()):0;
            int end=selectedPath==null?Math.min(changed.size(),start+limit):changed.size();
            List<Map<String,Object>> page=new ArrayList<>();
            for(int i=start;i<end;i++) {
                Map<String,Object> item=changed.get(i);
                if(selectedPath!=null&&!selectedPath.equals(item.get("path")))continue;
                page.add(item);
            }
            if(selectedPath!=null&&page.isEmpty())throw new Missing();
            if(selectedPath!=null) {
                Map<String,Object> item=page.get(0);String path=(String)item.get("path");
                byte[] oldBytes=null,newBytes=null;boolean unavailable=false;
                try {oldBytes=readHistoryBytes(before.files.get(path));newBytes=readHistoryBytes(after.files.get(path));}
                catch(IOException unsafeOrTooLarge) {unavailable=true;}
                if(unavailable) {item.put("contentAvailable",Boolean.FALSE);item.put("redacted",Boolean.FALSE);}
                else {
                    if(oldBytes==null)oldBytes=new byte[0];if(newBytes==null)newBytes=new byte[0];
                    String oldText=null,newText=null;
                    try {oldText=decodeUtf8(oldBytes);newText=decodeUtf8(newBytes);}
                    catch(IllegalArgumentException binary) { /* Binary revisions expose metadata only. */ }
                    if(oldText!=null&&newText!=null&&oldBytes.length+newBytes.length<=MAX_CHANGE_BYTES
                            &&!hasProtectedReviewContent(path,oldText)&&!hasProtectedReviewContent(path,newText)) {
                        item.put("contentAvailable",Boolean.TRUE);
                        item.put("beforeContent",before.files.containsKey(path)?oldText:null);
                        item.put("afterContent",after.files.containsKey(path)?newText:null);
                        item.put("contentDiff",contentDiff(path,oldText,newText));
                    } else {
                        item.put("contentAvailable",Boolean.FALSE);
                        item.put("redacted",Boolean.valueOf(oldText!=null&&newText!=null
                                &&(hasProtectedReviewContent(path,oldText)||hasProtectedReviewContent(path,newText))));
                    }
                }
            }
            Map<String,Object> result=new LinkedHashMap<>();result.put("schemaVersion","att-source-history-diff/v1");
            result.put("domain",domain);result.put("scopeId",scopeId);result.put("beforeSnapshotId",beforeId);
            result.put("afterSnapshotId",afterId);result.put("items",page);result.put("offset",offset);
            result.put("limit",limit);result.put("total",changed.size());result.put("hasMore",selectedPath==null&&end<changed.size());
            result.put("noStore",Boolean.TRUE);return result;
        } finally {sourceReadLock.unlock();}
    }

    synchronized Map<String,Object> stageRestore(String domain,String scopeId,String actor,boolean systemSettingsWrite,
                                                  String snapshotId,String expectedSourceRevision,
                                                  String expectedRegistryRevision,String requestId) throws Exception {
        sourceReadLock.lock();
        try {
            Scope scope=authorizedScope(domain,scopeId,actor,systemSettingsWrite);
            RevisionState base=state(scope);
            if(expectedSourceRevision==null||!base.sourceRevision.equals(requireDigest(expectedSourceRevision))
                    ||!equal(expectedRegistryRevision,base.registryRevision))throw new Conflict();
            String targetId=requireSnapshotId(snapshotId);
            Path targetRoot=transaction.revisionRoot(domain,scopeId,historyStoreRoot(domain,scopeId),targetId);
            ScanIndex target=scan(targetRoot,domain);
            ScanIndex current=PACKAGE_SOURCE.equals(domain)?base.packageIndex:base.centralIndex;
            Set<String> paths=new java.util.TreeSet<>();paths.addAll(current.hashes.keySet());paths.addAll(target.hashes.keySet());
            List<OperationInput> operations=new ArrayList<>();
            for(String path:paths) {
                if(!historyAllowedPath(domain,path))continue;
                String currentHash=current.hashes.get(path),targetHash=target.hashes.get(path);
                if(equal(currentHash,targetHash))continue;
                byte[] content=targetHash==null?null:readBounded(target.files.get(path),MAX_FILE_BYTES);
                operations.add(new OperationInput(targetHash==null?"delete":currentHash==null?"create":"replace",
                        path,null,content));
                if(operations.size()>MAX_OPERATIONS)throw new ValidationRejected("ATT-CHANGESET-RESTORE-LIMIT");
            }
            if(operations.isEmpty())throw new ValidationRejected("ATT-CHANGESET-RESTORE-NO-CHANGES");
            Map<String,Object> result=stage(domain,scopeId,actor,systemSettingsWrite,base.sourceRevision,
                    base.registryRevision,operations,requestId);
            String id=(String)result.get("changeSetId");Draft draft=drafts.get(id);
            if(draft==null)throw new Missing();draft.restoreSnapshotId=targetId;
            audit.record(actor,"SOURCE_CHANGE_SET_RESTORE_STAGE",domain,scopeId,
                    auditDetail(requestId,"changeSetId="+id+" sourceSnapshotId="+targetId+" paths="+pathList(draft.diff)));
            result.put("restoredFromSnapshotId",targetId);return result;
        } finally {sourceReadLock.unlock();}
    }

    private static void validateHistoryPage(int offset,int limit) {
        if(offset<0||offset>MAX_HISTORY_OFFSET||limit<1||limit>MAX_HISTORY_PAGE_SIZE)
            throw new IllegalArgumentException("History offset or limit is outside its supported range");
    }

    private Scope historyScope(String domain,String scopeId,String actor,boolean systemSettingsWrite) throws Exception {
        if(PACKAGE_SOURCE.equals(domain))return authorizedScope(domain,scopeId,actor,systemSettingsWrite);
        if(!CENTRAL_RUNTIME_CONFIG.equals(domain)||!CENTRAL_SCOPE_ID.equals(scopeId)
                ||actor==null||actor.trim().isEmpty()||!systemSettingsWrite)throw new Denied();
        try { return access.resolve(domain,scopeId,actor,true); }
        catch(Denied disabled) {
            Path root=transaction.registeredRoot(domain,scopeId);
            if(root==null)throw new Missing();
            return new Scope(domain,scopeId,root,root,null,"unavailable");
        }
    }

    private Path historyStoreRoot(String domain,String scopeId) throws Missing {
        Path root=transaction.registeredRoot(domain,scopeId);
        if(root==null)throw new Missing();
        return root;
    }

    private static boolean historyAllowedPath(String domain,String path) {
        try {requireAllowed(domain,normalizePath(path));return true;}
        catch(RuntimeException denied) {return false;}
    }

    private static String safeHistoryAction(String action) {
        return action!=null&&action.matches("[A-Z0-9_]{1,40}")?action:"SOURCE_PUBLICATION";
    }

    private static String safeHistoryActor(String actor) {
        return actor!=null&&actor.matches("[A-Za-z0-9._@-]{1,256}")?actor:"unavailable";
    }

    private static String safeSnapshotId(String value) {
        return value!=null&&value.matches("R[A-F0-9]{32}")?value:null;
    }

    private static String requireSnapshotId(String value) {
        String id=safeSnapshotId(value);if(id==null)throw new IllegalArgumentException("A source snapshot ID is required");return id;
    }

    private static byte[] readHistoryBytes(Path path) throws IOException {
        if(path==null)return null;
        if(Files.isSymbolicLink(path)||!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Source history is unavailable");
        return readBounded(path,MAX_FILE_BYTES);
    }

    private static List<String> contentDiff(String path,String before,String after) {
        String[] oldLines=before.split("\\n",-1),newLines=after.split("\\n",-1);
        if(oldLines.length+newLines.length>MAX_REVIEW_DIFF_LINES)return List.of("Content diff exceeds the line limit");
        int prefix=0;while(prefix<oldLines.length&&prefix<newLines.length&&oldLines[prefix].equals(newLines[prefix]))prefix++;
        int suffix=0;while(suffix<oldLines.length-prefix&&suffix<newLines.length-prefix
                &&oldLines[oldLines.length-1-suffix].equals(newLines[newLines.length-1-suffix]))suffix++;
        List<String> lines=new ArrayList<>();lines.add("--- "+path);lines.add("+++ "+path);
        int oldCount=oldLines.length-prefix-suffix,newCount=newLines.length-prefix-suffix;
        lines.add("@@ -"+(prefix+(oldCount==0?0:1))+","+oldCount+" +"+(prefix+(newCount==0?0:1))+","+newCount+" @@");
        for(int i=prefix;i<oldLines.length-suffix;i++)lines.add("-"+oldLines[i]);
        for(int i=prefix;i<newLines.length-suffix;i++)lines.add("+"+newLines[i]);
        return lines;
    }

    synchronized Map<String,Object> stagePackageArchive(String packageId,String actor,byte[] archive,
                                                        String requestId) throws Exception {
        requirePackageSourceEditor(packageId,actor);
        Map<String,byte[]> files=PackageSourceArchiveImport.parse(archive);
        sourceReadLock.lock();
        try {
            Scope scope=authorizedScope(PACKAGE_SOURCE,packageId,actor,false);
            RevisionState base=state(scope);
            List<OperationInput> operations=new ArrayList<>();
            List<String> paths=new ArrayList<>(files.keySet());
            Collections.sort(paths);
            for(String path:paths) {
                String operation=base.packageIndex.hashes.containsKey(path)?"replace":"create";
                operations.add(new OperationInput(operation,path,null,files.get(path)));
            }
            return stage(PACKAGE_SOURCE,packageId,actor,false,base.sourceRevision,base.registryRevision,
                    operations,requestId);
        } finally { sourceReadLock.unlock(); }
    }

    synchronized void requirePackageSourceEditor(String packageId,String actor) throws Exception {
        sourceReadLock.lock();
        try { authorizedScope(PACKAGE_SOURCE,packageId,actor,false); }
        finally { sourceReadLock.unlock(); }
    }

    /**
     * Explicit Package configured-mirror import through the shared publication pipeline:
     * authorize, re-check, journaled atomic commit with optional candidate validation and audit.
     * {@code configuredRoot} is the registry Package path (not the pinned revision root).
     */
    Map<String, Object> publishConfiguredPackageSource(String packageId, String actor, String requestId,
                                                       Path configuredRoot) throws Exception {
        if (packageId == null || packageId.isBlank()) throw new Missing();
        if (configuredRoot == null) throw new Conflict();
        Path canonicalConfigured;
        try { canonicalConfigured = canonicalRoot(configuredRoot); }
        catch (Exception invalid) { throw new Conflict(); }
        boolean systemPublisher = actor != null && actor.startsWith("system:");
        if (!systemPublisher) requirePackageSourceEditor(packageId, actor);
        else if (actor == null || actor.trim().isEmpty()) throw new Denied();

        sourceReadLock.lock();
        try {
            if (!systemPublisher) authorizedScope(PACKAGE_SOURCE, packageId, actor, false);
            Path registered = transaction.registeredRoot(PACKAGE_SOURCE, packageId);
            if (registered == null || !registered.equals(canonicalConfigured)) throw new Conflict();
            if (transaction.configuredSourceMatchesActive(PACKAGE_SOURCE, packageId, canonicalConfigured)) {
                String revisionId = transaction.activeRevisionId(PACKAGE_SOURCE, packageId, canonicalConfigured);
                Path active = transaction.activeRevisionRoot(PACKAGE_SOURCE, packageId, canonicalConfigured);
                String treeDigest = SourceRevisionStore.treeDigest(PACKAGE_SOURCE, active);
                audit.record(actor, "SOURCE_CONFIGURED_IMPORT", PACKAGE_SOURCE, packageId,
                        auditDetail(requestId, "outcome=NOOP revisionId=" + revisionId
                                + " treeDigest=" + treeDigest));
                Map<String, Object> noop = new LinkedHashMap<>();
                noop.put("schemaVersion", "att-package-configured-source-import/v1");
                noop.put("domain", PACKAGE_SOURCE);
                noop.put("scopeId", packageId);
                noop.put("published", Boolean.FALSE);
                noop.put("noop", Boolean.TRUE);
                noop.put("revisionId", revisionId);
                noop.put("treeDigest", treeDigest);
                noop.put("configuredSourceMatchesActive", Boolean.TRUE);
                noop.put("requestId", requestId);
                noop.put("noStore", Boolean.TRUE);
                return noop;
            }
            audit.record(actor, "SOURCE_CONFIGURED_IMPORT_INTENT", PACKAGE_SOURCE, packageId,
                    auditDetail(requestId, "outcome=INTENT configuredRoot=" + canonicalConfigured));
        } finally { sourceReadLock.unlock(); }

        final Path importRoot = canonicalConfigured;
        final ConfiguredImportValidator importValidator = configuredImportValidator;
        try {
            SourceFileTransaction.CommitResult commitResult = transaction.commitConfiguredImport(
                    PACKAGE_SOURCE, packageId, importRoot, actor, requestId,
                    () -> {
                        if (!systemPublisher) authorizedScope(PACKAGE_SOURCE, packageId, actor, false);
                        Path current = transaction.registeredRoot(PACKAGE_SOURCE, packageId);
                        if (current == null || !current.equals(importRoot)) throw new Conflict();
                        Path fresh = canonicalRoot(importRoot);
                        if (!fresh.equals(importRoot)) throw new Conflict();
                    },
                    (candidateRoot, configured) -> {
                        if (importValidator != null) importValidator.validate(packageId, configured, candidateRoot);
                    },
                    audit::recordCommitted);
            Path active = transaction.activeRevisionRoot(PACKAGE_SOURCE, packageId, importRoot);
            String revisionId = transaction.activeRevisionId(PACKAGE_SOURCE, packageId, importRoot);
            String treeDigest = commitResult.published
                    ? commitResult.revision
                    : SourceRevisionStore.treeDigest(PACKAGE_SOURCE, active);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("schemaVersion", "att-package-configured-source-import/v1");
            result.put("domain", PACKAGE_SOURCE);
            result.put("scopeId", packageId);
            result.put("published", Boolean.valueOf(commitResult.published));
            result.put("noop", Boolean.valueOf(commitResult.noop));
            result.put("revisionId", revisionId);
            result.put("treeDigest", treeDigest);
            result.put("configuredSourceMatchesActive", Boolean.valueOf(
                    transaction.configuredSourceMatchesActive(PACKAGE_SOURCE, packageId, importRoot)));
            result.put("auditConfirmed", Boolean.valueOf(commitResult.auditConfirmed));
            result.put("requestId", requestId);
            result.put("noStore", Boolean.TRUE);
            return result;
        } catch (SourceFileTransaction.RevisionConflict changed) {
            throw new Conflict();
        } catch (SourceFileTransaction.Busy busy) {
            throw new Busy();
        } catch (Exception failure) {
            String outcome = failure instanceof Conflict ? "CONFLICT"
                    : failure instanceof ValidationRejected ? "REJECTED" : "FAILED";
            String code = failure instanceof ValidationRejected ? ((ValidationRejected) failure).code : outcome;
            safeAudit(actor, "SOURCE_CONFIGURED_IMPORT", PACKAGE_SOURCE, packageId,
                    auditDetail(requestId, "outcome=" + outcome + " code=" + code));
            throw failure;
        }
    }

    synchronized Map<String, Object> validate(String domain, String scopeId, String actor, boolean systemSettingsWrite,
                                               String id) throws Exception {
        return validate(domain, scopeId, actor, systemSettingsWrite, id, null);
    }

    synchronized Map<String, Object> validate(String domain, String scopeId, String actor, boolean systemSettingsWrite,
                                               String id, String requestId) throws Exception {
        sourceReadLock.lock();
        try {
        Draft draft = draft(domain, scopeId, actor, systemSettingsWrite, id);
        requireCurrent(draft, systemSettingsWrite);
        Candidate candidate = new Candidate(draft);
        requireAuthorizedSnapshots(draft, candidate);
        validateFileReferences(candidate, draft.diff);
        try {
            ValidationResult result;
            try { result = validator.validate(candidate); }
            catch (Exception rejected) { throw new ValidationRejected("ATT-CHANGESET-VALIDATION-FAILED"); }
            if (result == null || !result.valid) throw new ValidationRejected(result == null ? "ATT-CHANGESET-VALIDATION-UNAVAILABLE" : result.code);
            String revision = result.revision == null ? validationRevision(candidate) : requireDigest(result.revision);
            audit.record(actor, "SOURCE_CHANGE_SET_VALIDATE", domain, scopeId,
                    auditDetail(requestId, "changeSetId=" + id + " revision=" + revision + " outcome=VALIDATED paths=" + pathList(draft.diff)));
            draft.validationRevision = revision;
            draft.validationRevisions = result.revisions;
            draft.reviewed = false;
            return view(draft, "validated");
        } catch (ValidationRejected rejected) {
            safeAudit(actor, "SOURCE_CHANGE_SET_VALIDATE", domain, scopeId,
                    auditDetail(requestId, "changeSetId=" + id + " outcome=REJECTED code=" + rejected.code));
            throw rejected;
        } catch (Conflict conflict) {
            safeAudit(actor, "SOURCE_CHANGE_SET_VALIDATE", domain, scopeId,
                    auditDetail(requestId, "changeSetId=" + id + " outcome=CONFLICT"));
            throw conflict;
        }
        } finally { sourceReadLock.unlock(); }
    }

    synchronized Map<String, Object> generateSnapshot(String domain, String scopeId, String actor,
                                                       boolean systemSettingsWrite, String id,
                                                       String expectedSourceRevision, String workbookPath,
                                                       String expectedWorkbookHash, String expectedSidecarHash,
                                                       String requestId) throws Exception {
        if (!PACKAGE_SOURCE.equals(domain)) throw new IllegalArgumentException("Testcase snapshots are Package-scoped");
        sourceReadLock.lock();
        try {
            Draft draft = draft(domain, scopeId, actor, systemSettingsWrite, id);
            requireCurrent(draft, systemSettingsWrite);
            if (expectedSourceRevision == null || !draft.base.sourceRevision.equals(requireDigest(expectedSourceRevision)))
                throw new Conflict();
            String workbook = normalizePath(workbookPath);
            requireAllowed(PACKAGE_SOURCE, workbook);
            if (!workbook.toLowerCase(Locale.ROOT).endsWith(".xlsx"))
                throw new IllegalArgumentException("Snapshot source must be an .xlsx workbook");
            if (snapshotGenerator == null) throw new ValidationRejected("ATT-SNAPSHOT-GENERATOR-UNAVAILABLE");

            Candidate candidate = new Candidate(draft);
            byte[] workbookBytes = candidate.read(workbook);
            if (workbookBytes == null || !hash(workbookBytes).equals(requireDigest(expectedWorkbookHash))) throw new Conflict();
            String sidecar = workbook.substring(0, workbook.length() - 5) + ".yaml";
            byte[] sidecarBytes = candidate.read(sidecar);
            if (sidecarBytes == null) {
                sidecar = workbook.substring(0, workbook.length() - 5) + ".yml";
                sidecarBytes = candidate.read(sidecar);
            }
            if (sidecarBytes == null || !hash(sidecarBytes).equals(requireDigest(expectedSidecarHash))) throw new Conflict();

            byte[] snapshot = snapshotGenerator.generate(candidate, workbook);
            try {
                if (snapshot == null || snapshot.length == 0 || snapshot.length > MAX_FILE_BYTES)
                    throw new IllegalArgumentException("Generated Testcase snapshot exceeds its size limit");
                String target = workbook.substring(0, workbook.length() - 5) + ".xml";
                validateContentEncoding(target, snapshot);
                String baseHash = draft.base.packageIndex.hashes.get(target);
                byte[] prior = draft.changes.get(target);
                long priorStaged = prior == null ? 0L : prior.length;
                if (stagedBytes - priorStaged + snapshot.length > MAX_DRAFT_BYTES) throw new Capacity();
                stagedBytes = stagedBytes - priorStaged + snapshot.length;
                draft.changes.put(target, snapshot);
                draft.expectedHashes.put(target, baseHash);
                Diff existing = null;
                for (Diff diff : draft.diff) if (target.equals(diff.path)) { existing = diff; break; }
                if (existing == null) {
                    draft.diff.add(new Diff(baseHash == null ? "create" : "replace", target, null, baseHash,
                            hash(snapshot), candidate.packageBaseSize(target), snapshot.length, false));
                } else {
                    existing.newHash = hash(snapshot);
                    existing.newBytes = snapshot.length;
                }
                String snapshotHash = hash(snapshot);
                draft.generatedSnapshots.put(target, new SnapshotAuthorization(workbook, hash(workbookBytes),
                        sidecar, hash(sidecarBytes), snapshotHash));
                draft.validationRevision = null;
                draft.validationRevisions = null;
                draft.reviewed = false;
                audit.record(actor, "SOURCE_TESTCASE_SNAPSHOT_GEN", domain, scopeId,
                        auditDetail(requestId, "changeSetId=" + id + " workbook=" + workbook
                                + " snapshot=" + target + " outcome=GENERATED"));
                Map<String, Object> result = view(draft, "draft");
                result.put("snapshotGenerated", Boolean.TRUE);
                result.put("snapshotPath", target);
                result.put("snapshotSha256", snapshotHash);
                return result;
            } finally { snapshotGenerator.release(snapshot); }
        } finally { sourceReadLock.unlock(); }
    }

    synchronized Map<String, Object> review(String domain, String scopeId, String actor, boolean systemSettingsWrite,
                                             String id) throws Exception {
        return review(domain, scopeId, actor, systemSettingsWrite, id, null);
    }

    synchronized Map<String, Object> review(String domain, String scopeId, String actor, boolean systemSettingsWrite,
                                             String id, String requestId) throws Exception {
        sourceReadLock.lock();
        try {
        Draft draft = draft(domain, scopeId, actor, systemSettingsWrite, id);
        requireCurrent(draft, systemSettingsWrite);
        if (draft.validationRevision == null) throw new ValidationRejected("ATT-CHANGESET-VALIDATION-REQUIRED");
        Candidate candidate = new Candidate(draft);
        requireAuthorizedSnapshots(draft, candidate);
        validateFileReferences(candidate, draft.diff);
        ValidationResult checked;
        try { checked = validator.validate(candidate); }
        catch (Exception rejected) { throw new ValidationRejected("ATT-CHANGESET-VALIDATION-FAILED"); }
        if (checked == null || !checked.valid) throw new ValidationRejected(checked == null
                ? "ATT-CHANGESET-VALIDATION-UNAVAILABLE" : checked.code);
        String checkedRevision = checked.revision == null ? validationRevision(candidate) : requireDigest(checked.revision);
        if (!draft.validationRevision.equals(checkedRevision)) throw new Conflict();
        audit.record(actor, "SOURCE_CHANGE_SET_REVIEW", domain, scopeId,
                auditDetail(requestId, "changeSetId=" + id + " revision=" + draft.base.sourceRevision
                        + " outcome=REVIEWED paths=" + pathList(draft.diff)));
        draft.reviewed = true;
        if (checked.revisions != null) draft.validationRevisions = checked.revisions;
        return view(draft, "reviewed");
        } finally { sourceReadLock.unlock(); }
    }

    synchronized ImpactReport impactReport(String domain, String scopeId, String actor,
                                           boolean systemSettingsWrite, String id,
                                           String pageCursor) throws Exception {
        if (!CENTRAL_RUNTIME_CONFIG.equals(domain)) return ImpactReport.unavailable("ATT-CONFIG-IMPACT-DOMAIN-UNSUPPORTED");
        if (impactAnalyzer == null) return ImpactReport.unavailable("ATT-CONFIG-IMPACT-UNAVAILABLE");
        sourceReadLock.lock();
        try {
            Draft draft = draft(domain, scopeId, actor, systemSettingsWrite, id);
            requireCurrent(draft, systemSettingsWrite);
            if (draft.validationRevision == null) throw new ValidationRejected("ATT-CHANGESET-VALIDATION-REQUIRED");
            Candidate candidate = new Candidate(draft);
            ValidationResult validated;
            try { validated = validator.validate(candidate); }
            catch (Exception unavailable) { return ImpactReport.unavailable("ATT-CONFIG-IMPACT-VALIDATION-UNAVAILABLE"); }
            if (validated == null || !validated.valid) return ImpactReport.unavailable(
                    validated == null ? "ATT-CONFIG-IMPACT-VALIDATION-UNAVAILABLE" : validated.code);
            String currentValidation = validated.revision == null
                    ? validationRevision(candidate) : requireDigest(validated.revision);
            if (!draft.validationRevision.equals(currentValidation)) throw new Conflict();
            return impactAnalyzer.report(candidate, pageCursor);
        } finally { sourceReadLock.unlock(); }
    }

    Map<String, Object> publish(String domain, String scopeId, String actor, boolean systemSettingsWrite,
                                String id) throws Exception {
        return publish(domain, scopeId, actor, systemSettingsWrite, id, null);
    }

    Map<String, Object> publish(String domain, String scopeId, String actor, boolean systemSettingsWrite,
                                String id, String requestId) throws Exception {
        return publish(domain, scopeId, actor, systemSettingsWrite, id, requestId, null);
    }

    Map<String, Object> publish(String domain, String scopeId, String actor, boolean systemSettingsWrite,
                                String id, String requestId, ImpactAcknowledgement acknowledgement) throws Exception {
        final Draft draft;
        synchronized (this) {
            draft = draft(domain, scopeId, actor, systemSettingsWrite, id);
            if (!draft.reviewed || draft.validationRevision == null) throw new ValidationRejected("ATT-CHANGESET-REVIEW-REQUIRED");
            if (draft.publishing) throw new Conflict();
            draft.publishing = true;
        }
        boolean committed = false;
        boolean auditConfirmed = false;
        try {
            String approvalRevision = null;
            String afterRevision;
            Map<String, SourceFileTransaction.Write> writes;
            Candidate candidate = new Candidate(draft);
            sourceReadLock.lock();
            try {
                requireCurrent(draft, systemSettingsWrite);
                requireAuthorizedSnapshots(draft, candidate);
                validateFileReferences(candidate, draft.diff);
                ValidationResult validated;
                try { validated = validator.validate(candidate); }
                catch (Exception failure) { throw new ValidationRejected("ATT-CHANGESET-VALIDATION-FAILED"); }
                if (validated == null || !validated.valid) throw new ValidationRejected(validated == null
                        ? "ATT-CHANGESET-VALIDATION-UNAVAILABLE" : validated.code);
                String newValidationRevision = validated.revision == null ? validationRevision(candidate) : requireDigest(validated.revision);
                if (!draft.validationRevision.equals(newValidationRevision)) throw new Conflict();
                if (validated.revisions != null) draft.validationRevisions = validated.revisions;

                if (CENTRAL_RUNTIME_CONFIG.equals(domain)) {
                    GateDecision decision;
                    try { decision = configGate.authorize(candidate, gateView(draft, acknowledgement)); }
                    catch (Exception failure) { throw new ValidationRejected("ATT-CONFIG-PRECOMMIT-BLOCKED"); }
                    if (decision != null && decision.stale) throw new Conflict("ATT-CONFIG-IMPACT-STALE");
                    if (decision == null || !decision.allowed)
                        throw new ValidationRejected(decision == null ? "ATT-CONFIG-PRECOMMIT-UNAVAILABLE" : decision.code);
                    approvalRevision = decision.approvalRevision == null ? null : requireDigest(decision.approvalRevision);
                    if (approvalRevision == null) throw new ValidationRejected("ATT-CONFIG-IMPACT-STALE");
                }

                afterRevision = publishedRevision(candidate);
                writes = new LinkedHashMap<String, SourceFileTransaction.Write>();
                for (Map.Entry<String, byte[]> entry : draft.changes.entrySet())
                    writes.put(entry.getKey(), new SourceFileTransaction.Write(entry.getKey(), entry.getValue(), draft.expectedHashes.get(entry.getKey())));
                audit.record(actor, "SOURCE_CHANGE_SET_PUBLISH_INTENT", domain, scopeId,
                        auditDetail(requestId, "changeSetId=" + id + " before=" + draft.base.sourceRevision
                                + " after=" + afterRevision + " outcome=INTENT gate="
                                + (approvalRevision == null ? "none" : approvalRevision)
                                + " paths=" + pathList(draft.diff)));
            } finally { sourceReadLock.unlock(); }
            final String approvedRevision=approvalRevision;
            try {
                SourceFileTransaction.CommitResult commitResult=transaction.commitWithAudit(domain, scopeId, draft.scope.root,
                        actor,draft.base.sourceRevision,afterRevision,writes,() -> {
                    Scope currentScope = authorizedScope(domain, scopeId, actor, systemSettingsWrite);
                    if (!draft.base.same(state(currentScope))) throw new Conflict();
                    if (CENTRAL_RUNTIME_CONFIG.equals(domain)) {
                        GateDecision fresh;
                        try { fresh=configGate.authorize(candidate,gateView(draft, acknowledgement)); }
                        catch(Exception failure) { throw new ValidationRejected("ATT-CONFIG-PRECOMMIT-BLOCKED"); }
                        if(fresh!=null&&fresh.stale)throw new Conflict("ATT-CONFIG-IMPACT-STALE");
                        if(fresh==null||!fresh.allowed)
                            throw new ValidationRejected(fresh==null?"ATT-CONFIG-PRECOMMIT-UNAVAILABLE":fresh.code);
                        String freshRevision=fresh.approvalRevision==null?null:requireDigest(fresh.approvalRevision);
                        if(!java.util.Objects.equals(approvedRevision,freshRevision))
                            throw new Conflict("ATT-CONFIG-IMPACT-STALE");
                    }
                },requestId,new ArrayList<>(draft.changes.keySet()),draft.restoreSnapshotId==null
                        ?"SOURCE_CHANGE_SET_PUBLISH":"SOURCE_RESTORE_PUBLISH",
                        draft.validationRevision,
                        CENTRAL_RUNTIME_CONFIG.equals(domain) ? "PENDING" : "NOT_APPLICABLE",
                        draft.restoreSnapshotId,audit::recordCommitted);
                committed = true;
                auditConfirmed=commitResult.auditConfirmed;
                synchronized (this) { removeDraft(draft); }
                Map<String, Object> result = new LinkedHashMap<String, Object>();
                result.put("schemaVersion", "att-source-change-set-publication/v1");
                result.put("published", Boolean.valueOf(commitResult.published));
                result.put("noop", Boolean.valueOf(commitResult.noop));
                result.put("domain", domain); result.put("scopeId", scopeId);
                result.put("changeSetId", id); result.put("beforeRevision", draft.base.sourceRevision);
                result.put("revision", commitResult.published ? afterRevision : draft.base.sourceRevision);
                result.put("validationRevision", draft.validationRevision);
                if(draft.restoreSnapshotId!=null)result.put("restoredFromSnapshotId",draft.restoreSnapshotId);
                result.put("auditConfirmed", Boolean.valueOf(auditConfirmed)); result.put("noStore", Boolean.TRUE);
                if (approvalRevision != null) result.put("configGateRevision", approvalRevision);
                result.put("changedFiles", draftDiffView(draft));
                return result;
            } catch (SourceFileTransaction.RevisionConflict changed) {
                throw new Conflict();
            } catch (SourceFileTransaction.Busy busy) {
                throw new Busy();
            }
        } catch (Exception failure) {
            String outcome = failure instanceof Conflict ? "CONFLICT"
                    : failure instanceof ValidationRejected ? "REJECTED" : "FAILED";
            String code = failure instanceof ValidationRejected ? ((ValidationRejected) failure).code : outcome;
            safeAudit(actor, "SOURCE_CHANGE_SET_PUBLISH", domain, scopeId,
                    auditDetail(requestId, "changeSetId=" + id + " outcome=" + outcome
                            + " code=" + code + " paths=" + pathList(draft.diff)));
            throw failure;
        } finally {
            if (!committed) synchronized (this) { draft.publishing = false; }
        }
    }

    private Map<String, Object> gateView(Draft draft, ImpactAcknowledgement acknowledgement) throws Exception {
        Map<String, Object> result = view(draft, "reviewed");
        if (acknowledgement != null) {
            Map<String, Object> binding = new LinkedHashMap<>();
            binding.put("freshnessFingerprint", acknowledgement.freshnessFingerprint);
            binding.put("actor", acknowledgement.actor);
            binding.put("acknowledgementDigest", acknowledgement.acknowledgementDigest);
            result.put("impactAcknowledgement", binding);
        }
        return result;
    }

    synchronized Map<String, Object> discard(String domain, String scopeId, String actor, boolean systemSettingsWrite,
                                              String id) throws Exception {
        return discard(domain, scopeId, actor, systemSettingsWrite, id, null);
    }

    synchronized Map<String, Object> discard(String domain, String scopeId, String actor, boolean systemSettingsWrite,
                                              String id, String requestId) throws Exception {
        Draft draft = draft(domain, scopeId, actor, systemSettingsWrite, id);
        if (draft.publishing) throw new Conflict();
        audit.record(actor, "SOURCE_CHANGE_SET_DISCARD", domain, scopeId,
                auditDetail(requestId, "changeSetId=" + id + " before=" + draft.base.sourceRevision
                        + " outcome=DISCARDED paths=" + pathList(draft.diff)));
        removeDraft(draft);
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("schemaVersion", "att-source-change-set-discard/v1");
        result.put("discarded", Boolean.TRUE); result.put("changeSetId", id); result.put("noStore", Boolean.TRUE);
        return result;
    }

    synchronized void invalidateDrafts() { drafts.clear(); stagedBytes = 0L; }
    @Override public synchronized void close() { invalidateDrafts(); }

    private Normalized normalizeOperations(Scope scope, RevisionState base, List<OperationInput> inputs) throws Exception {
        Map<String, byte[]> changes = new LinkedHashMap<String, byte[]>();
        Map<String, String> expected = new LinkedHashMap<String, String>();
        List<Diff> diffs = new ArrayList<Diff>();
        List<Move> moves = new ArrayList<Move>();
        Set<String> stagedWorkbooks = new HashSet<String>();
        if (PACKAGE_SOURCE.equals(scope.domain)) for (OperationInput input : inputs) if (input != null) {
            if (input.path != null && input.path.toLowerCase(Locale.ROOT).endsWith(".xlsx"))
                stagedWorkbooks.add(input.path.toLowerCase(Locale.ROOT));
            if (input.targetPath != null && input.targetPath.toLowerCase(Locale.ROOT).endsWith(".xlsx"))
                stagedWorkbooks.add(input.targetPath.toLowerCase(Locale.ROOT));
        }
        Set<String> reserved = new HashSet<String>();
        long totalBytes = 0L;
        for (OperationInput input : inputs) {
            if (input == null) throw new IllegalArgumentException("A file operation is invalid");
            String operation = input.operation == null ? "" : input.operation.toLowerCase(Locale.ROOT);
            String path = normalizePath(input.path);
            requireAllowed(scope.domain, path);
            String target = input.targetPath == null ? null : normalizePath(input.targetPath);
            rejectDirectTestcaseSnapshot(scope, base, path, stagedWorkbooks);
            if (target != null) rejectDirectTestcaseSnapshot(scope, base, target, stagedWorkbooks);
            if ("create".equals(operation) || "replace".equals(operation)) {
                if (target != null || input.content == null) throw new IllegalArgumentException("A create or replace operation requires file content");
                if (input.content.length > MAX_FILE_BYTES) throw new IllegalArgumentException("A source file exceeds its size limit");
                validateContentEncoding(path, input.content);
                totalBytes += input.content.length;
            } else if ("delete".equals(operation)) {
                if (target != null || input.content != null) throw new IllegalArgumentException("A delete operation accepts only a path");
            } else if ("move".equals(operation)) {
                if (target == null || input.content != null) throw new IllegalArgumentException("A move operation requires a target path");
                requireAllowed(scope.domain, target);
                if (path.equals(target) || path.equalsIgnoreCase(target)) throw new IllegalArgumentException("A move target must have a different path");
            } else throw new IllegalArgumentException("Unsupported file operation");
            if (!reserved.add(path.toLowerCase(Locale.ROOT)) || (target != null && !reserved.add(target.toLowerCase(Locale.ROOT))))
                throw new IllegalArgumentException("A Change Set cannot modify the same path more than once");

            Path source = checkedPath(scope.root, path);
            String oldHash = PACKAGE_SOURCE.equals(scope.domain)
                    ? base.packageIndex.hashes.get(path) : base.centralIndex.hashes.get(path);
            boolean exists = Files.exists(source, LinkOption.NOFOLLOW_LINKS);
            if (exists && (Files.isSymbolicLink(source) || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)))
                throw new IllegalArgumentException("A source path is unsafe");
            if (exists && Files.size(source) > SourceFileTransaction.MAX_FILE_BYTES)
                throw new IllegalArgumentException("A source file exceeds its publication backup limit");
            if ("create".equals(operation)) {
                if (exists || oldHash != null) throw new Conflict();
                checkCaseCollision(scope, path);
                changes.put(path, input.content.clone()); expected.put(path, null);
                diffs.add(new Diff("create", path, null, null, hash(input.content), 0L, input.content.length, false));
            } else if ("replace".equals(operation)) {
                if (!exists || oldHash == null) throw new Conflict();
                changes.put(path, input.content.clone()); expected.put(path, oldHash);
                diffs.add(new Diff("replace", path, null, oldHash, hash(input.content), Files.size(source), input.content.length, false));
            } else if ("delete".equals(operation)) {
                if (!exists || oldHash == null) throw new Conflict();
                changes.put(path, null); expected.put(path, oldHash);
                diffs.add(new Diff("delete", path, null, oldHash, null, Files.size(source), 0L, false));
            } else {
                if (!exists || oldHash == null) throw new Conflict();
                Path destination = checkedPath(scope.root, target);
                if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) throw new Conflict();
                checkCaseCollision(scope, target);
                byte[] bytes = readBounded(source);
                validateContentEncoding(target, bytes);
                changes.put(path, null); changes.put(target, bytes);
                expected.put(path, oldHash); expected.put(target, null);
                diffs.add(new Diff("move", path, target, oldHash, hash(bytes), Files.size(source), bytes.length, false));
                moves.add(new Move(path, target));
                totalBytes += bytes.length;
            }
            if (totalBytes > MAX_CHANGE_BYTES) throw new IllegalArgumentException("A Change Set exceeds its total source limit");
        }
        applyMovedFileReferences(scope, base, changes, expected, diffs, moves);
        if (changes.size() > MAX_FILES) throw new IllegalArgumentException("A Change Set exceeds its file-count limit");
        long backupBytes = 0L;
        for (Diff diff : diffs) {
            backupBytes += diff.oldBytes;
            if (backupBytes > SourceFileTransaction.MAX_BACKUP_BYTES)
                throw new IllegalArgumentException("A Change Set exceeds its publication backup limit");
        }
        long staged = 0L;
        for (byte[] bytes : changes.values()) if (bytes != null) staged += bytes.length;
        if (staged > MAX_CHANGE_BYTES) throw new IllegalArgumentException("A Change Set exceeds its total source limit");
        return new Normalized(changes, expected, diffs, staged);
    }

    private void applyMovedFileReferences(Scope scope, RevisionState base, Map<String, byte[]> changes,
                                          Map<String, String> expected, List<Diff> diffs, List<Move> moves) throws Exception {
        if (!PACKAGE_SOURCE.equals(scope.domain) || moves.isEmpty()) return;
        for (Move move : moves) {
            if (isDescriptor(scope.root, move.source, changes)) continue;
            List<String> descriptors = descriptorPaths(scope.root, changes);
            for (String descriptor : descriptors) {
                byte[] current = candidateBytes(scope.root, changes, descriptor);
                if (current == null) continue;
                String text = decodeUtf8(current);
                Matcher matcher = FILE_EXPRESSION.matcher(text);
                StringBuffer rewritten = new StringBuffer();
                int count = 0;
                while (matcher.find()) {
                    String locator = matcher.group(1);
                    String resolved = resolveLocator(scope.root, descriptor, locator);
                    if (move.source.equals(resolved)) {
                        matcher.appendReplacement(rewritten, Matcher.quoteReplacement("&{" + move.target + "}"));
                        count++;
                    } else matcher.appendReplacement(rewritten, Matcher.quoteReplacement(matcher.group(0)));
                }
                matcher.appendTail(rewritten);
                if (count == 0) continue;
                byte[] rewrittenBytes = rewritten.toString().getBytes(StandardCharsets.UTF_8);
                if (rewrittenBytes.length > MAX_FILE_BYTES) throw new IllegalArgumentException("A referring descriptor exceeds its size limit");
                if (!changes.containsKey(descriptor)) {
                    String oldHash = base.packageIndex.hashes.get(descriptor);
                    if (oldHash == null) throw new Conflict();
                    expected.put(descriptor, oldHash);
                    Diff diff = new Diff("replace", descriptor, null, oldHash, hash(rewrittenBytes), current.length, rewrittenBytes.length, true);
                    diff.referenceUpdates = count; diffs.add(diff);
                } else {
                    for (Diff diff : diffs) if (descriptor.equals(diff.path)||descriptor.equals(diff.targetPath)) {
                        diff.referenceUpdates += count;
                        diff.newHash = hash(rewrittenBytes);
                        diff.newBytes = rewrittenBytes.length;
                    }
                }
                changes.put(descriptor, rewrittenBytes);
            }
        }
    }

    private void validateFileReferences(Candidate candidate, List<Diff> diffs) throws Exception {
        if (!PACKAGE_SOURCE.equals(candidate.domain())) return;
        Set<String> affected = new HashSet<String>();
        for (Diff diff : diffs) {
            if ("move".equals(diff.operation)) { affected.add(diff.path); affected.add(diff.targetPath); }
            else if ("delete".equals(diff.operation)) affected.add(diff.path);
        }
        if (affected.isEmpty()) return;
        for (String descriptor : descriptorPaths(candidate.root(), candidate.changes)) {
            byte[] bytes = candidate.read(descriptor);
            if (bytes == null) continue;
            String content = decodeUtf8(bytes);
            Matcher matcher = FILE_EXPRESSION.matcher(content);
            while (matcher.find()) {
                String locator = matcher.group(1);
                String resolved = resolveLocator(candidate.root(), descriptor, locator);
                if (resolved.isEmpty()) throw new ValidationRejected("ATT-CHANGESET-FILE-REFERENCE-UNRESOLVED");
                if (!affected.contains(resolved)) continue;
                byte[] target = candidate.read(resolved);
                if (target == null) throw new ValidationRejected("ATT-CHANGESET-DANGLING-FILE-REFERENCE");
            }
        }
    }

    private Scope authorizedScope(String domain, String scopeId, String actor, boolean systemSettingsWrite) throws Exception {
        if (!PACKAGE_SOURCE.equals(domain) && !CENTRAL_RUNTIME_CONFIG.equals(domain)) throw new Denied();
        if (CENTRAL_RUNTIME_CONFIG.equals(domain) && !CENTRAL_SCOPE_ID.equals(scopeId)) throw new Denied();
        if (actor == null || actor.trim().isEmpty()) throw new Denied();
        Scope scope;
        try { scope = access.resolve(domain, scopeId, actor, systemSettingsWrite); }
        catch (Denied denied) { throw denied; }
        catch (Exception failure) { throw new Denied(); }
        if (scope == null || !domain.equals(scope.domain) || !scopeId.equals(scope.scopeId)) throw new Denied();
        try { canonicalRoot(scope.root); } catch (Exception invalid) { throw new Conflict(); }
        if (CENTRAL_RUNTIME_CONFIG.equals(domain) && !systemSettingsWrite) throw new Denied();
        return scope;
    }

    private synchronized Draft draft(String domain, String scopeId, String actor, boolean systemSettingsWrite, String id) throws Exception {
        Scope current = authorizedScope(domain, scopeId, actor, systemSettingsWrite);
        expire();
        Draft draft = drafts.get(id);
        if (draft == null || !draft.scope.domain.equals(domain) || !draft.scope.scopeId.equals(scopeId) || !draft.actor.equals(actor))
            throw new Missing();
        if (!draft.scope.root.equals(canonicalRoot(current.root))) throw new Conflict();
        return draft;
    }

    private void requireCurrent(Draft draft, boolean systemSettingsWrite) throws Exception {
        Scope current = authorizedScope(draft.scope.domain, draft.scope.scopeId, draft.actor, systemSettingsWrite);
        if (!draft.scope.root.equals(canonicalRoot(current.root)) || !draft.base.same(state(current))) throw new Conflict();
    }

    private RevisionState state(Scope scope) throws Exception {
        Path root = canonicalRoot(scope.root);
        ScanIndex primary = scan(root, scope.domain);
        String packageTree = PACKAGE_SOURCE.equals(scope.domain)
                ? att.server.api.source.PackageSourceRevision.digest(root) : null;
        String centralTree;
        ScanIndex centralIndex;
        if (PACKAGE_SOURCE.equals(scope.domain)) {
            Path centralRoot = canonicalRoot(scope.centralRoot);
            centralIndex = scan(centralRoot, CENTRAL_RUNTIME_CONFIG);
            centralTree = digestIndex(centralIndex);
        } else {
            centralIndex = primary;
            centralTree = digestIndex(primary);
        }
        String manifest = PACKAGE_SOURCE.equals(scope.domain) ? primary.hashes.getOrDefault("package.yaml", hash(new byte[0])) : null;
        // CONFIG_SOURCE is the approved Config descriptor closure, not just config.yaml.
        String config = centralTree;
        String schema = scope.schemaRevision == null ? "unavailable" : requireDigest(scope.schemaRevision);
        String registry = PACKAGE_SOURCE.equals(scope.domain) ? requireDigest(scope.registryRevision) : null;
        String source = hash(join(scope.domain, scope.scopeId, packageTree, centralTree, registry, manifest, config, schema));
        return new RevisionState(source, registry, manifest, config, schema, packageTree, centralTree,
                PACKAGE_SOURCE.equals(scope.domain) ? primary : null, centralIndex);
    }

    String centralSourceRevision(Path root, String schemaRevision) throws Exception {
        Path canonical = canonicalRoot(root);
        return state(new Scope(CENTRAL_RUNTIME_CONFIG, CENTRAL_SCOPE_ID, canonical, canonical,
                null, schemaRevision)).sourceRevision;
    }

    private static ScanIndex scan(Path root, String domain) throws Exception {
        final ScanIndex index = new ScanIndex();
        final Path canonical = canonicalRoot(root);
        final int[] visited = new int[] { 0 };
        Files.walkFileTree(canonical, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) throws IOException {
                if (++visited[0] > MAX_REVISION_FILES * 3) throw new IOException("Source tree exceeds its entry limit");
                if (Files.isSymbolicLink(directory) || attrs.isSymbolicLink()) {
                    if (directory.equals(canonical)) throw new IOException("Source root contains an unsafe symlink");
                    String name = logical(canonical.relativize(directory));
                    if (managedPath(domain, name)) throw new IOException("Source tree contains an unsafe symlink");
                    return FileVisitResult.SKIP_SUBTREE;
                }
                String name = directory.equals(canonical) ? "" : logical(canonical.relativize(directory));
                if (!name.isEmpty() && excludedDirectory(domain, name)) return FileVisitResult.SKIP_SUBTREE;
                if (!name.isEmpty()) {
                    String key = name.toLowerCase(Locale.ROOT);
                    String prior = index.caseNames.put(key, name);
                    if (prior != null && !prior.equals(name)) throw new IOException("Source tree contains a case collision");
                }
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (++visited[0] > MAX_REVISION_FILES * 3) throw new IOException("Source tree exceeds its entry limit");
                String name = logical(canonical.relativize(file));
                if (!managedPath(domain, name)) return FileVisitResult.CONTINUE;
                if (Files.isSymbolicLink(file) || attrs.isSymbolicLink() || !attrs.isRegularFile())
                    throw new IOException("Source tree contains an unsafe file");
                if (!authorableExtension(name, domain) && !runtimeSourceDependency(name, domain))
                    return FileVisitResult.CONTINUE;
                if (index.files.size() >= MAX_REVISION_FILES) throw new IOException("Source tree exceeds its file limit");
                long size = attrs.size();
                if (size > MAX_REVISION_FILE_BYTES || index.bytes + size > MAX_REVISION_BYTES)
                    throw new IOException("Source tree exceeds its byte limit");
                String key = name.toLowerCase(Locale.ROOT);
                String prior = index.caseNames.put(key, name);
                if (prior != null && !prior.equals(name)) throw new IOException("Source tree contains a case collision");
                index.files.put(name, file);
                index.hashes.put(name, hashFile(file));
                index.bytes += size;
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException { throw failure; }
        });
        return index;
    }

    private static boolean managedPath(String domain, String path) {
        String normalized = path.toLowerCase(Locale.ROOT);
        if (CENTRAL_RUNTIME_CONFIG.equals(domain)) return normalized.equals("config") || normalized.startsWith("config/");
        return !excludedDirectory(PACKAGE_SOURCE, path) && !"att-server.yaml".equals(normalized);
    }

    private static boolean excludedDirectory(String domain, String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (CENTRAL_RUNTIME_CONFIG.equals(domain) && !lower.equals("config") && !lower.startsWith("config/")) return true;
        if (!CENTRAL_RUNTIME_CONFIG.equals(domain))
            return att.server.api.source.PackageSourceRevision.excludedDirectory(path);
        String[] parts = lower.split("/");
        for (String part : parts) {
            if (set("secrets", "credentials", "private", "auth", "roles", "security", "bootstrap",
                    "schemas", "output", "jobs", "cache", "node_modules", ".npm", ".yarn", ".git", ".att", "target", "logs", "reports",
                    "results", "artifacts", "work", "server").contains(part)) return true;
        }
        return false;
    }

    private static boolean authorableExtension(String path, String domain) {
        String normalized = path.toLowerCase(Locale.ROOT);
        if ("package.yaml".equals(normalized)) return PACKAGE_SOURCE.equals(domain);
        int dot = normalized.lastIndexOf('.');
        if (dot < 0 || dot == normalized.length() - 1) return false;
        String extension = normalized.substring(dot + 1);
        if (!TEXT_EXTENSIONS.contains(extension)) return false;
        if (CENTRAL_RUNTIME_CONFIG.equals(domain)) return centralPath(normalized);
        return true;
    }

    private static boolean runtimeSourceDependency(String path, String domain) {
        if (CENTRAL_RUNTIME_CONFIG.equals(domain))
            return centralSnapshotReferenceFile(path);
        return PACKAGE_SOURCE.equals(domain)
                && att.server.api.source.PackageSourceRevision.includes(path);
    }

    static boolean centralPath(String path) {
        if ("config/config.yaml".equals(path)) return true;
        return path.startsWith("config/environments/") || path.startsWith("config/tools/")
                || path.startsWith("config/toolgroups/") || path.startsWith("config/tool-groups/")
                || path.startsWith("config/dbhelpers/") || path.startsWith("config/mqhelpers/")
                || path.startsWith("config/httphelpers/") || path.startsWith("config/sshhelpers/");
    }

    /** The bounded, value-free source closure retained for central Config revisions. */
    static boolean centralSnapshotFile(String path) {
        String normalized = path.replace('\\', '/').toLowerCase(Locale.ROOT);
        // This bounded reference index is consumed by safe source inspection to link a
        // config/config.yaml reference to its helper file. Keep it in pinned revisions,
        // but do not add it to centralPath(): it is metadata, not an authorable category.
        return "config/source-references.yaml".equals(normalized)
                || centralPath(normalized) && centralReferencedTextExtension(normalized)
                || !excludedDirectory(CENTRAL_RUNTIME_CONFIG, normalized)
                && authorableExtension(normalized, CENTRAL_RUNTIME_CONFIG);
    }

    static boolean centralSnapshotReferenceFile(String path) {
        String normalized = path.replace('\\', '/').toLowerCase(Locale.ROOT);
        return normalized.startsWith("config/") && !excludedDirectory(CENTRAL_RUNTIME_CONFIG, normalized)
                && centralReferencedTextExtension(normalized);
    }

    static boolean centralReferencedTextExtension(String path) {
        String value = path.toLowerCase(Locale.ROOT);
        int dot = value.lastIndexOf('.');
        return dot >= 0 && CENTRAL_REFERENCE_EXTENSIONS.contains(value.substring(dot + 1));
    }

    /** Directory traversal predicate paired with centralSnapshotFile; unrelated ATT_HOME trees are skipped. */
    static boolean centralSnapshotDirectory(String path) {
        String normalized = path.replace('\\', '/').toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) return true;
        if (excludedDirectory(CENTRAL_RUNTIME_CONFIG, normalized)) return false;
        if ("config".equals(normalized)) return true;
        for (String prefix : List.of("config/environments", "config/tools", "config/toolgroups",
                "config/tool-groups", "config/dbhelpers", "config/mqhelpers", "config/httphelpers",
                "config/sshhelpers")) {
            if (normalized.equals(prefix) || normalized.startsWith(prefix + "/")) return true;
        }
        return false;
    }

    private static void rejectDirectTestcaseSnapshot(Scope scope, RevisionState base, String path,
                                                     Set<String> stagedWorkbooks) {
        if (!PACKAGE_SOURCE.equals(scope.domain) || !path.toLowerCase(Locale.ROOT).endsWith(".xml")) return;
        String workbook = path.substring(0, path.length() - 4) + ".xlsx";
        boolean exists = base.packageIndex.hashes.containsKey(workbook)
                || base.packageIndex.hashes.containsKey(workbook.toLowerCase(Locale.ROOT))
                || stagedWorkbooks.contains(workbook.toLowerCase(Locale.ROOT));
        if (exists) throw new IllegalArgumentException("Testcase XML snapshots must be produced by the explicit Generate/Update Snapshot action");
    }

    private static void requireAuthorizedSnapshots(Draft draft, Candidate candidate) throws Exception {
        if (!PACKAGE_SOURCE.equals(draft.scope.domain)) return;
        Set<String> files = candidate.files();
        for (String path : draft.changes.keySet()) {
            if (!path.toLowerCase(Locale.ROOT).endsWith(".xml")) continue;
            String workbookPath = path.substring(0, path.length() - 4) + ".xlsx";
            boolean workbookExists = files.contains(workbookPath) || files.contains(workbookPath.toLowerCase(Locale.ROOT));
            if (!workbookExists) continue;
            SnapshotAuthorization authorization = draft.generatedSnapshots.get(path);
            if (authorization == null) throw new ValidationRejected("ATT-SNAPSHOT-GENERATION-REQUIRED");
            byte[] workbook = candidate.read(authorization.workbookPath);
            byte[] sidecar = candidate.read(authorization.sidecarPath);
            byte[] snapshot = candidate.read(path);
            if (workbook == null || sidecar == null || snapshot == null
                    || !hash(workbook).equals(authorization.workbookHash)
                    || !hash(sidecar).equals(authorization.sidecarHash)
                    || !hash(snapshot).equals(authorization.snapshotHash)) throw new Conflict();
        }
    }

    private static void requireAllowed(String domain, String path) {
        String normalized = path.toLowerCase(Locale.ROOT);
        if (normalized.endsWith("/att-server.yaml") || "att-server.yaml".equals(normalized)
                || normalized.startsWith("config/") && !CENTRAL_RUNTIME_CONFIG.equals(domain)
                || normalized.startsWith("schemas/") || normalized.startsWith("../")
                || excludedDirectory(domain, path)) throw new IllegalArgumentException("Source path is outside the authoring allowlist");
        int dot = normalized.lastIndexOf('.');
        if (dot < 0 || !TEXT_EXTENSIONS.contains(normalized.substring(dot + 1)))
            throw new IllegalArgumentException("Source file type is outside the authoring allowlist");
        if (CENTRAL_RUNTIME_CONFIG.equals(domain) && !centralPath(normalized))
            throw new IllegalArgumentException("Central Runtime Config path is outside the authoring allowlist");
        if (protectedSourcePath(normalized)) throw new IllegalArgumentException("Protected source paths cannot be authored online");
        if (PACKAGE_SOURCE.equals(domain) && normalized.startsWith("config/"))
            throw new IllegalArgumentException("Package Config files cannot be edited through Package source APIs");
    }

    private static boolean protectedSourcePath(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".pem") || lower.endsWith(".key") || lower.endsWith(".jks")
                || lower.endsWith(".p12") || lower.endsWith(".pfx") || lower.endsWith(".keystore")) return true;
        for (String segment : lower.split("/")) if (set("secrets", "credentials", "private", "auth", "roles",
                "security", "bootstrap").contains(segment)) return true;
        return false;
    }

    private void checkCaseCollision(Scope scope, String path) throws Exception {
        RevisionState current = state(scope);
        ScanIndex index = PACKAGE_SOURCE.equals(scope.domain) ? current.packageIndex : current.centralIndex;
        String[] segments = path.split("/");
        String prefix = "";
        for (String segment : segments) {
            prefix = prefix.isEmpty() ? segment : prefix + "/" + segment;
            String prior = index.caseNames.get(prefix.toLowerCase(Locale.ROOT));
            if (prior != null && !prior.equals(prefix)) throw new IllegalArgumentException("Source path has a case collision");
        }
    }

    private static List<String> descriptorPaths(Path root, Map<String, byte[]> changes) throws Exception {
        Set<String> result = new java.util.TreeSet<String>();
        for (String name : scan(root, PACKAGE_SOURCE).files.keySet()) if (isDescriptor(root, name, changes)) result.add(name);
        for (Map.Entry<String, byte[]> change : changes.entrySet()) {
            if (isDescriptor(root, change.getKey(), changes)) {
                if (change.getValue() == null) result.remove(change.getKey()); else result.add(change.getKey());
            }
        }
        return new ArrayList<String>(result);
    }

    private static boolean isDescriptor(Path root, String path) {
        return isDescriptor(root, path, Collections.<String, byte[]>emptyMap());
    }

    private static boolean isDescriptor(Path root, String path, Map<String, byte[]> changes) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (!(lower.endsWith(".yaml") || lower.endsWith(".yml"))) return false;
        if (lower.startsWith("templates/") || lower.startsWith("flows/")) return true;
        String flowPrefix = configuredFlowRootPrefix(root, changes);
        return flowPrefix != null && lower.startsWith(flowPrefix);
    }

    /** Package-relative lowercase prefix for the configured Flow root, including trailing slash. */
    private static String configuredFlowRootPrefix(Path root) {
        return configuredFlowRootPrefix(root, Collections.<String, byte[]>emptyMap());
    }

    /**
     * Prefer a staged {@code package.yaml} when classifying a Draft so a custom
     * {@code resources.flowRoot} introduced in the same Change Set is honored.
     */
    private static String configuredFlowRootPrefix(Path root, Map<String, byte[]> changes) {
        try {
            att.config.PackageConfig pkg;
            byte[] stagedManifest = changes == null ? null : changes.get("package.yaml");
            if (stagedManifest != null) {
                pkg = att.config.PackageConfig.parse(root, new String(stagedManifest, StandardCharsets.UTF_8));
            } else {
                pkg = att.config.PackageConfig.load(root);
            }
            String flow = pkg.flowRoot().toString().replace('\\', '/');
            if (flow.isEmpty()) return "flows/";
            if (!flow.endsWith("/")) flow = flow + "/";
            return flow.toLowerCase(Locale.ROOT);
        } catch (Exception unavailable) {
            return "flows/";
        }
    }

    private static String resolveLocator(Path root, String descriptor, String locator) throws Exception {
        if (locator == null || locator.isEmpty() || locator.trim().isEmpty() || !locator.equals(locator.trim())
                || locator.indexOf("${") >= 0 || locator.indexOf("#{") >= 0 || locator.contains("&{")) return "";
        if (locator.indexOf('\\') >= 0 || locator.startsWith("/") || locator.matches("^[A-Za-z]:.*")) return "";
        Path selected;
        try {
            Path parsed = Paths.get(locator);
            Path base = locator.startsWith("./") || locator.startsWith("../")
                    ? root.resolve(parent(descriptor).replace('/', java.io.File.separatorChar)) : root;
            selected = base.resolve(parsed).normalize();
        } catch (RuntimeException invalid) { return ""; }
        if (!selected.startsWith(root) || selected.equals(root)) return "";
        Path current = root;
        for (Path part : root.relativize(selected)) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) return "";
        }
        return logical(root.relativize(selected));
    }

    private static byte[] candidateBytes(Path root, Map<String, byte[]> changes, String path) throws IOException {
        if (changes.containsKey(path)) return changes.get(path);
        Path file = checkedPath(root, path);
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null;
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Candidate source is unavailable");
        return readBounded(file);
    }

    private static byte[] readBounded(Path path) throws IOException {
        return readBounded(path, MAX_FILE_BYTES);
    }

    /**
     * Unchanged pinned source can be up to the bounded revision-file limit.
     * Do not apply the tighter incoming-edit limit when materializing the
     * already-digested full candidate for validation.
     */
    private static byte[] readBounded(Path path, long limit) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream(8192);
        try (java.io.InputStream input = Files.newInputStream(path)) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) >= 0) {
                if ((long)output.size() + count > limit)
                    throw new IllegalArgumentException("Source file exceeds its size limit");
                output.write(buffer, 0, count);
            }
        }
        return output.toByteArray();
    }

    private static void validateContentEncoding(String path, byte[] bytes) {
        String lower = path.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        String extension = dot < 0 ? "" : lower.substring(dot + 1);
        if (BINARY_EXTENSIONS.contains(extension)) {
            if ("xlsx".equals(extension)) validateWorkbookArchive(bytes);
            return;
        }
        decodeUtf8(bytes);
    }

    private static void validateWorkbookArchive(byte[] bytes) {
        if (bytes == null || bytes.length == 0) throw new IllegalArgumentException("Workbook archive is invalid");
        int entries = 0;
        long expanded = 0L;
        boolean contentTypes = false;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            byte[] buffer = new byte[8192];
            while ((entry = zip.getNextEntry()) != null) {
                if (++entries > MAX_WORKBOOK_ENTRIES) throw new IllegalArgumentException("Workbook archive exceeds its entry limit");
                String name = entry.getName();
                if (name == null || name.isEmpty() || name.startsWith("/") || name.indexOf('\\') >= 0
                        || name.matches("^[A-Za-z]:.*")) throw new IllegalArgumentException("Workbook archive contains an unsafe entry");
                for (String segment : name.split("/")) if ("..".equals(segment) || ".".equals(segment))
                    throw new IllegalArgumentException("Workbook archive contains an unsafe entry");
                if ("[Content_Types].xml".equals(name)) contentTypes = true;
                int count;
                while ((count = zip.read(buffer)) != -1) {
                    expanded += count;
                    if (expanded > MAX_WORKBOOK_EXPANDED_BYTES || expanded > (long) bytes.length * MAX_WORKBOOK_EXPANSION_RATIO)
                        throw new IllegalArgumentException("Workbook archive exceeds its expanded size limit");
                }
                zip.closeEntry();
            }
        } catch (IOException invalid) { throw new IllegalArgumentException("Workbook archive is invalid or exceeds its limits"); }
        if (entries == 0 || !contentTypes) throw new IllegalArgumentException("Workbook archive is invalid");
    }

    private static String decodeUtf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException invalid) { throw new IllegalArgumentException("Source text must be valid UTF-8"); }
    }

    private static void validateContentEncodingForMove(String path, byte[] bytes) {
        if (bytes == null) return;
        String lower = path.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        String extension = dot < 0 ? "" : lower.substring(dot + 1);
        if (!BINARY_EXTENSIONS.contains(extension)) decodeUtf8(bytes);
    }

    private void removeDraft(Draft draft) {
        if (drafts.remove(draft.id) != null) {
            for (byte[] bytes : draft.changes.values()) if (bytes != null) stagedBytes = Math.max(0L, stagedBytes - bytes.length);
        }
    }

    private long actorDraftCount(String actor) {
        long count = 0L;
        for (Draft draft : drafts.values()) if (draft.actor.equals(actor)) count++;
        return count;
    }

    synchronized void expireDrafts() { expire(); }

    private void expire() {
        Instant now = clock.instant();
        List<Draft> expired = new ArrayList<Draft>();
        for (Draft draft : drafts.values()) if (!draft.expires.isAfter(now)) expired.add(draft);
        for (Draft draft : expired) removeDraft(draft);
    }

    private Map<String, Object> view(Draft draft, String state) throws Exception {
        String currentState = draft.reviewed ? "reviewed" : draft.validationRevision == null ? state : "validated";
        List<Map<String, Object>> changedFiles = draftDiffView(draft);
        att.server.api.source.SourceManagementContracts.ChangeSetView dto =
                new att.server.api.source.SourceManagementContracts.ChangeSetView(draft.id,
                        att.server.api.source.SourceManagementContracts.Domain.valueOf(draft.scope.domain),
                        draft.scope.scopeId,
                        att.server.api.source.SourceManagementContracts.DraftState.valueOf(currentState.toUpperCase(Locale.ROOT)),
                        draft.validationRevision != null && draft.validationRevisions != null
                                ? draft.validationRevisions : revisionSet(draft),
                        draftEtag(draft, currentState), true, categories(draft),
                        manifestChanged(draft), Collections.emptyList(), Collections.emptyList(),
                        draft.base.sourceRevision, draft.base.registryRevision, draft.base.manifestRevision,
                        draft.base.configRevision, draft.base.schemaRevision, draft.expires.toString(),
                        changedFiles, draft.validationRevision, null, null, null, null);
        return ServerRuntime.JSON.convertValue(dto, LinkedHashMap.class);
    }

    private static att.server.api.source.SourceManagementContracts.RevisionSet revisionSet(Draft draft) throws Exception {
        att.server.api.source.SourceManagementContracts.RevisionIdentity registration = draft.base.registryRevision == null ? null
                : att.server.api.source.SourceManagementContracts.RevisionIdentity.of(
                att.server.api.source.SourceManagementContracts.RevisionKind.PACKAGE_REGISTRATION,
                "package-registry", draft.base.registryRevision);
        String candidatePackageRevision = new Candidate(draft).packageSourceRevision();
        att.server.api.source.SourceManagementContracts.RevisionIdentity packageSource =
                candidatePackageRevision == null ? null
                        : att.server.api.source.SourceManagementContracts.RevisionIdentity.of(
                        att.server.api.source.SourceManagementContracts.RevisionKind.PACKAGE_SOURCE,
                        draft.scope.scopeId, candidatePackageRevision);
        att.server.api.source.SourceManagementContracts.RevisionIdentity changeSet =
                att.server.api.source.SourceManagementContracts.RevisionIdentity.of(
                        att.server.api.source.SourceManagementContracts.RevisionKind.CHANGE_SET,
                        draft.id, draft.validationRevision == null ? draft.id : draft.validationRevision);
        att.server.api.source.SourceManagementContracts.RevisionIdentity manifest = draft.base.manifestRevision == null ? null
                : att.server.api.source.SourceManagementContracts.RevisionIdentity.of(
                att.server.api.source.SourceManagementContracts.RevisionKind.PACKAGE_MANIFEST,
                draft.scope.scopeId, draft.base.manifestRevision);
        String effectiveConfigRevision = new Candidate(draft).configRevision();
        att.server.api.source.SourceManagementContracts.RevisionIdentity config = effectiveConfigRevision == null ? null
                : att.server.api.source.SourceManagementContracts.RevisionIdentity.of(
                att.server.api.source.SourceManagementContracts.RevisionKind.CONFIG_SOURCE,
                "central-runtime-config", effectiveConfigRevision);
        att.server.api.source.SourceManagementContracts.RevisionIdentity schema = draft.base.schemaRevision == null ? null
                : att.server.api.source.SourceManagementContracts.RevisionIdentity.of(
                att.server.api.source.SourceManagementContracts.RevisionKind.ENGINE_SCHEMA,
                "installed-engine", draft.base.schemaRevision);
        return new att.server.api.source.SourceManagementContracts.RevisionSet(registration, null, changeSet,
                manifest, config, null, null, schema, null, packageSource, null);
    }

    private static String draftEtag(Draft draft, String state) throws Exception {
        List<String> values = new ArrayList<String>();
        values.add(draft.id); values.add(state); values.add(draft.base.sourceRevision);
        values.add(String.valueOf(draft.validationRevision));
        for (Diff diff : draft.diff) {
            values.add(diff.operation); values.add(diff.path); values.add(String.valueOf(diff.targetPath));
            values.add(String.valueOf(diff.oldHash)); values.add(String.valueOf(diff.newHash));
        }
        return hash(join(values.toArray(new String[values.size()])));
    }

    private static List<att.server.api.source.SourceManagementContracts.PackageCategory> categories(Draft draft) {
        java.util.EnumSet<att.server.api.source.SourceManagementContracts.PackageCategory> result =
                java.util.EnumSet.noneOf(att.server.api.source.SourceManagementContracts.PackageCategory.class);
        if (!PACKAGE_SOURCE.equals(draft.scope.domain)) return Collections.emptyList();
        for (Diff diff : draft.diff) {
            addCategory(result, diff.path, draft.scope.root, draft.changes);
            if (diff.targetPath != null) addCategory(result, diff.targetPath, draft.scope.root, draft.changes);
        }
        return new ArrayList<att.server.api.source.SourceManagementContracts.PackageCategory>(result);
    }

    private static void addCategory(Set<att.server.api.source.SourceManagementContracts.PackageCategory> result,
                                    String path, Path packageRoot, Map<String, byte[]> changes) {
        if (path == null || "package.yaml".equals(path)) return;
        String normalized = path.replace('\\', '/');
        // Configured Flow roots may legally nest under testcase/, load/, or testdata/; classify FLOW first.
        if (isFlowPath(normalized, packageRoot, changes))
            result.add(att.server.api.source.SourceManagementContracts.PackageCategory.FLOW);
        else if (normalized.startsWith("testcase/")) result.add(att.server.api.source.SourceManagementContracts.PackageCategory.TESTCASE);
        else if (normalized.startsWith("load/")) result.add(att.server.api.source.SourceManagementContracts.PackageCategory.LOAD);
        else if (normalized.startsWith("testdata/")) result.add(att.server.api.source.SourceManagementContracts.PackageCategory.TESTDATA);
        else if (normalized.startsWith("templates/") && (normalized.endsWith("template.yaml") || normalized.endsWith("template.yml")))
            result.add(att.server.api.source.SourceManagementContracts.PackageCategory.TEMPLATE);
        else result.add(att.server.api.source.SourceManagementContracts.PackageCategory.FILE);
    }

    private static boolean isFlowPath(String path, Path packageRoot, Map<String, byte[]> changes) {
        if (path.startsWith("flows/") || path.startsWith("templates/flows/")) return true;
        String prefix = configuredFlowRootPrefix(packageRoot, changes);
        return prefix != null && path.toLowerCase(Locale.ROOT).startsWith(prefix);
    }

    private static boolean manifestChanged(Draft draft) {
        if (!PACKAGE_SOURCE.equals(draft.scope.domain)) return false;
        for (Diff diff : draft.diff) if ("package.yaml".equals(diff.path) || "package.yaml".equals(diff.targetPath)) return true;
        return false;
    }

    private static List<Map<String, Object>> diffView(List<Diff> diffs) {
        List<Map<String, Object>> result = new ArrayList<Map<String, Object>>();
        for (Diff diff : diffs) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("operation", diff.operation); item.put("path", diff.path);
            if (diff.targetPath != null) item.put("targetPath", diff.targetPath);
            item.put("oldHash", diff.oldHash); item.put("newHash", diff.newHash);
            item.put("oldBytes", Long.valueOf(diff.oldBytes)); item.put("newBytes", Long.valueOf(diff.newBytes));
            item.put("automatic", Boolean.valueOf(diff.automatic));
            if (diff.referenceUpdates > 0) item.put("updatedFileReferences", Integer.valueOf(diff.referenceUpdates));
            result.add(item);
        }
        return result;
    }

    private List<Map<String,Object>> draftDiffView(Draft draft) throws Exception {
        Map<String,List<Map<String,Object>>> inbound=inboundReferenceMap(draft);
        List<Map<String,Object>> result=new ArrayList<>();
        for(Diff diff:draft.diff) {
            Map<String,Object> item=new LinkedHashMap<>(diffView(Collections.singletonList(diff)).get(0));
            item.put("inboundReferences",inbound.getOrDefault(diff.path,Collections.emptyList()));
            addReviewContent(draft,diff,item);
            result.add(item);
        }
        return result;
    }

    private Map<String,List<Map<String,Object>>> inboundReferenceMap(Draft draft) throws Exception {
        Map<String,List<Map<String,Object>>> result=new LinkedHashMap<>();
        if(!PACKAGE_SOURCE.equals(draft.scope.domain)
                ||draft.diff.stream().noneMatch(diff->"move".equals(diff.operation)||"delete".equals(diff.operation)))return result;
        Set<String> affected=new HashSet<>();
        for(Diff diff:draft.diff)if("move".equals(diff.operation)||"delete".equals(diff.operation))affected.add(diff.path);
        Map<String,Map<String,Integer>> counts=new LinkedHashMap<>();
        for(String descriptor:descriptorPaths(draft.scope.root,Collections.emptyMap())) {
            byte[] bytes=candidateBytes(draft.scope.root,Collections.emptyMap(),descriptor);
            if(bytes==null)continue;
            Matcher matcher=FILE_EXPRESSION.matcher(decodeUtf8(bytes));
            while(matcher.find()) {
                String resolved=resolveLocator(draft.scope.root,descriptor,matcher.group(1));
                if(!affected.contains(resolved))continue;
                counts.computeIfAbsent(resolved,ignored->new LinkedHashMap<>()).merge(descriptor,1,Integer::sum);
            }
        }
        for(Map.Entry<String,Map<String,Integer>> target:counts.entrySet()) {
            List<Map<String,Object>> references=new ArrayList<>();
            for(Map.Entry<String,Integer> reference:target.getValue().entrySet())
                references.add(Map.of("descriptorPath",reference.getKey(),"referenceCount",reference.getValue()));
            result.put(target.getKey(),references);
        }
        return result;
    }

    private void addReviewContent(Draft draft,Diff diff,Map<String,Object> item) throws Exception {
        boolean move="move".equals(diff.operation);
        byte[] before=diff.oldHash==null?new byte[0]:readBounded(checkedPath(draft.scope.root,diff.path));
        byte[] after=move?candidateBytes(draft.scope.root,draft.changes,diff.targetPath)
                :draft.changes.get(diff.path);
        if(move&&java.util.Arrays.equals(before,after)) {
            item.put("contentSummary","Moved without changing file content");
            return;
        }
        if(after==null)after=new byte[0];
        if((long)before.length+(after==null?0:after.length)>MAX_REVIEW_DIFF_BYTES) {
            item.put("contentSummary","Content change exceeds the inline review limit; replace-only summary");
            return;
        }
        String oldText,newText;
        try { oldText=decodeUtf8(before);newText=after==null?"":decodeUtf8(after); }
        catch(IllegalArgumentException binary) {
            item.put("contentSummary","Binary content changed; replace-only summary");
            return;
        }
        if(hasProtectedReviewContent(diff.path,oldText)
                ||hasProtectedReviewContent(diff.targetPath==null?diff.path:diff.targetPath,newText)) {
            item.put("contentSummary","Protected or unparseable content changed; replace-only summary");
            return;
        }
        String[] oldLines=oldText.split("\\n",-1),newLines=newText.split("\\n",-1);
        if(oldLines.length+newLines.length>MAX_REVIEW_DIFF_LINES) {
            item.put("contentSummary","Content change exceeds the inline review limit; replace-only summary");
            return;
        }
        int prefix=0;
        while(prefix<oldLines.length&&prefix<newLines.length&&oldLines[prefix].equals(newLines[prefix]))prefix++;
        int suffix=0;
        while(suffix<oldLines.length-prefix&&suffix<newLines.length-prefix
                &&oldLines[oldLines.length-1-suffix].equals(newLines[newLines.length-1-suffix]))suffix++;
        List<String> patch=new ArrayList<>();
        patch.add("--- "+diff.path);patch.add("+++ "+(diff.targetPath==null?diff.path:diff.targetPath));
        int oldCount=oldLines.length-prefix-suffix,newCount=newLines.length-prefix-suffix;
        int oldStart=prefix+(oldCount==0?0:1),newStart=prefix+(newCount==0?0:1);
        patch.add("@@ -"+oldStart+","+oldCount+" +"+newStart+","+newCount+" @@");
        for(int index=prefix;index<oldLines.length-suffix;index++)patch.add("-"+oldLines[index]);
        for(int index=prefix;index<newLines.length-suffix;index++)patch.add("+"+newLines[index]);
        item.put("contentDiff",patch);
    }

    private static boolean hasProtectedReviewContent(String path,String text) {
        String safeText=att.server.api.internal.DiagnosticSanitizer.redactText(text);
        String safePaths=att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(text);
        if(!safeText.equals(text)||!safePaths.equals(text)
                ||text.matches("(?is).*\\bclassification\\s*[:=]\\s*['\"]?secret\\b.*"))return true;
        String lower=path.toLowerCase(Locale.ROOT);
        try {
            Object raw;
            if(lower.endsWith(".json"))raw=ServerRuntime.JSON.readValue(text,Object.class);
            else if(lower.endsWith(".yaml")||lower.endsWith(".yml")) {
                org.yaml.snakeyaml.LoaderOptions options=new org.yaml.snakeyaml.LoaderOptions();
                options.setAllowDuplicateKeys(false);options.setMaxAliasesForCollections(0);
                options.setNestingDepthLimit(64);options.setCodePointLimit(MAX_REVIEW_DIFF_BYTES);
                raw=new org.yaml.snakeyaml.Yaml(new org.yaml.snakeyaml.constructor.SafeConstructor(options)).load(text);
            } else return false;
            return !java.util.Objects.equals(raw,att.security.SecretProtection.exportValue(raw));
        } catch(Exception invalidStructuredText) { return true; }
    }

    private static List<Diff> immutableDiff(List<Diff> source) {
        List<Diff> copy = new ArrayList<Diff>();
        for (Diff diff : source) {
            Diff cloned = new Diff(diff.operation, diff.path, diff.targetPath, diff.oldHash, diff.newHash,
                    diff.oldBytes, diff.newBytes, diff.automatic);
            cloned.referenceUpdates = diff.referenceUpdates; copy.add(cloned);
        }
        return Collections.unmodifiableList(copy);
    }

    private static Map<String, byte[]> cloneChanges(Map<String, byte[]> source) {
        Map<String, byte[]> result = new LinkedHashMap<String, byte[]>();
        for (Map.Entry<String, byte[]> entry : source.entrySet())
            result.put(entry.getKey(), entry.getValue() == null ? null : entry.getValue().clone());
        return result;
    }

    private String validationRevision(Candidate candidate) throws Exception {
        List<String> values = new ArrayList<String>();
        values.add(candidate.sourceRevision()); values.add(candidate.schemaRevision());
        for (String path : new java.util.TreeSet<String>(candidate.changes.keySet())) {
            byte[] bytes = candidate.changes.get(path);
            values.add(path); values.add(bytes == null ? "deleted" : hash(bytes));
        }
        return hash(join(values.toArray(new String[values.size()])));
    }

    static String publishedRevision(Candidate candidate) throws Exception {
        Map<String, String> packageHashes = PACKAGE_SOURCE.equals(candidate.domain())
                ? new LinkedHashMap<String, String>(candidate.base.packageIndex.hashes) : null;
        Map<String, String> centralHashes = new LinkedHashMap<String, String>(candidate.base.centralIndex.hashes);
        Map<String, String> targetHashes = PACKAGE_SOURCE.equals(candidate.domain()) ? packageHashes : centralHashes;
        for (Map.Entry<String, byte[]> entry : candidate.changes.entrySet()) {
            if (entry.getValue() == null) targetHashes.remove(entry.getKey());
            else targetHashes.put(entry.getKey(), hash(entry.getValue()));
        }
        String packageTree = PACKAGE_SOURCE.equals(candidate.domain())
                ? candidate.packageSourceRevision() : null;
        String centralTree = PACKAGE_SOURCE.equals(candidate.domain())
                ? candidate.base.centralTreeRevision : digestHashes(centralHashes);
        String manifest = PACKAGE_SOURCE.equals(candidate.domain())
                ? packageHashes.getOrDefault("package.yaml", hash(new byte[0])) : null;
        String config = PACKAGE_SOURCE.equals(candidate.domain()) ? candidate.configRevision()
                : digestHashes(centralHashes);
        return hash(join(candidate.domain(), candidate.scopeId(), packageTree, centralTree,
                candidate.registryRevision(), manifest, config, candidate.schemaRevision()));
    }

    private static Path canonicalRoot(Path root) throws IOException {
        if (root == null) throw new IOException("Source root is unavailable");
        Path absolute = root.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(absolute) || !Files.isDirectory(absolute, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Source root is unavailable");
        Path canonical = absolute.toRealPath();
        if (!absolute.equals(canonical)) throw new IOException("Source root is unsafe");
        return canonical;
    }

    private static Path checkedPath(Path root, String logical) throws IOException {
        String path = normalizePath(logical);
        Path target = root.resolve(path.replace('/', java.io.File.separatorChar)).normalize();
        if (!target.startsWith(root) || target.equals(root)) throw new IOException("Source path is unsafe");
        Path current = root;
        for (Path part : root.relativize(target)) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) throw new IOException("Source path contains an unsafe symlink");
        }
        return target;
    }

    private static String normalizePath(String raw) {
        if (raw == null || raw.isEmpty() || raw.indexOf('\0') >= 0 || raw.indexOf('\\') >= 0 || raw.startsWith("/")
                || raw.length() > 512 || raw.matches("^[A-Za-z]:.*") || !raw.equals(raw.trim()))
            throw new IllegalArgumentException("Source path is unsafe");
        String[] parts = raw.split("/", -1);
        for (String part : parts) if (part.isEmpty() || part.length() > 128 || ".".equals(part) || "..".equals(part)
                || part.indexOf(':') >= 0 || hasControl(part)) throw new IllegalArgumentException("Source path is unsafe");
        return String.join("/", parts);
    }

    private static String safeCode(String code) {
        if (code == null || !code.matches("ATT-[A-Z0-9-]{3,80}")) return "ATT-CHANGESET-VALIDATION-FAILED";
        return code;
    }
    private static String auditDetail(String requestId, String detail) {
        String safeRequestId = requestId != null && requestId.matches("[A-Za-z0-9._-]{1,80}") ? requestId : "unavailable";
        return "requestId=" + safeRequestId + " " + detail;
    }
    private static String pathList(List<Diff> diffs) {
        StringBuilder result = new StringBuilder();
        for (Diff diff : diffs) {
            if (result.length() > 0) result.append(',');
            result.append(diff.operation).append(':').append(diff.path);
            if (diff.targetPath != null) result.append("->").append(diff.targetPath);
        }
        return result.toString();
    }
    private void safeAudit(String actor, String action, String domain, String scopeId, String detail) {
        try { audit.record(actor, action, domain, scopeId, detail); }
        catch (Exception failure) {
            String requestId = "unavailable";
            String prefix = "requestId=";
            if (detail != null && detail.startsWith(prefix)) {
                int end = detail.indexOf(' ', prefix.length());
                String candidate = end < 0 ? detail.substring(prefix.length())
                        : detail.substring(prefix.length(), end);
                if (candidate.matches("[A-Za-z0-9._-]{1,80}")) requestId = candidate;
            }
            java.util.logging.Logger.getLogger(ChangeSetPublisher.class.getName()).warning(
                    ServerRuntime.protectedSubmissionFailure(requestId, "source-change-set.audit.secondary", failure));
        }
    }
    private static String requireDigest(String value) {
        if (value == null || !value.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("A valid source revision is required");
        return value;
    }
    private static String digestIndex(ScanIndex index) throws Exception {
        return digestHashes(index.hashes);
    }
    private static String digestHashes(Map<String, String> hashes) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (String path : new java.util.TreeSet<String>(hashes.keySet())) {
            digest.update(path.getBytes(StandardCharsets.UTF_8)); digest.update((byte) 0);
            digest.update(hashes.get(path).getBytes(StandardCharsets.UTF_8)); digest.update((byte) 0);
        }
        return hex(digest.digest());
    }
    private static String hash(String value) throws Exception { return hash(value.getBytes(StandardCharsets.UTF_8)); }
    private static String hash(byte[] value) throws Exception { return hex(MessageDigest.getInstance("SHA-256").digest(value)); }
    private static boolean matchesHash(String expected, byte[] value) throws IOException {
        if (expected == null) return false;
        try { return expected.equals(hash(value)); }
        catch (Exception failure) { throw new IOException("Candidate source fingerprint is unavailable"); }
    }
    private static String hashFile(Path path) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (java.io.InputStream input = Files.newInputStream(path)) {
                byte[] buffer = new byte[8192]; int count;
                while ((count = input.read(buffer)) >= 0) digest.update(buffer, 0, count);
            }
            return hex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static String hex(byte[] value) {
        StringBuilder result = new StringBuilder(value.length * 2);
        for (byte item : value) result.append(String.format("%02x", item & 255));
        return result.toString();
    }
    private static String join(String... values) { return String.join("\n", values); }
    private static boolean equal(Object left, Object right) { return left == null ? right == null : left.equals(right); }
    private static boolean hasControl(String value) {
        for (int index = 0; index < value.length(); index++) if (Character.isISOControl(value.charAt(index))) return true;
        return false;
    }
    private static String parent(String path) { int slash = path.lastIndexOf('/'); return slash < 0 ? "" : path.substring(0, slash); }
    private static String logical(Path path) { return path.toString().replace('\\', '/'); }
    private static Set<String> set(String... values) {
        Set<String> result = new HashSet<String>(); Collections.addAll(result, values); return Collections.unmodifiableSet(result);
    }

    private static final class Normalized {
        final Map<String, byte[]> changes;
        final Map<String, String> expectedHashes;
        final List<Diff> diff;
        final long byteCount;
        Normalized(Map<String, byte[]> changes, Map<String, String> expectedHashes, List<Diff> diff, long byteCount) {
            this.changes = changes; this.expectedHashes = expectedHashes; this.diff = diff; this.byteCount = byteCount;
        }
    }
    private static final class Move {
        final String source, target;
        Move(String source, String target) { this.source = source; this.target = target; }
    }
}
