package att.server;

import att.server.api.source.SourceManagementContracts;
import att.server.api.source.SourceManagementContracts.ImmutableSourceClosureStore;
import att.server.api.source.SourceManagementContracts.RevisionIdentity;
import att.server.api.source.SourceManagementContracts.RevisionKind;
import att.server.api.source.SourceManagementContracts.RevisionSet;
import att.server.api.source.SourceManagementContracts.SourceLease;
import att.server.api.source.SourceManagementContracts.SourceLeaseRequest;
import att.server.api.source.SourceManagementContracts.StaleSourceException;
import att.server.api.source.SourceManagementContracts.VersionedSourceBytes;
import att.server.api.source.SourceSnapshotLimits;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.FileVisitResult;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Durable ownership and exact reads for immutable Package and central Config source trees. */
final class JobSourceClosureStore implements ImmutableSourceClosureStore {
    static final String PROVENANCE_VERSION = "att-job-source-provenance/v1";
    static final String JOB_OWNER_PREFIX = "job:";
    static final String SCHEDULE_OWNER_PREFIX = "schedule:";
    private static final long MAX_READ_BYTES = 64L * 1024L * 1024L;
    private static final long MAX_SNAPSHOT_BYTES = 512L * 1024L * 1024L;
    private static final String SNAPSHOT_VERSION = "att-worker-source-snapshot/v2";
    private static final String PACKAGE_DOMAIN = SourceRevisionDomains.PACKAGE_SOURCE;
    private static final String CONFIG_DOMAIN = SourceRevisionDomains.CENTRAL_RUNTIME_CONFIG;

    static final class SnapshotSizeLimitException extends IOException {
        final String code;
        SnapshotSizeLimitException(String code, String message) { super(message); this.code = code; }
    }

    record SourceCaptureEstimate(long sourceBytes, long totalBytes, int fileCount) { }

    static final class SourceProvenance implements AutoCloseable {
        final RevisionSet revisions;
        final String validationFingerprint;
        final List<Map<String,Object>> dependencies;
        final List<String> logicalPaths;
        final List<String> packageLogicalPaths;
        final List<String> configLogicalPaths;
        byte[] compiledFilePlans;
        att.server.api.internal.WorkerInspectionArtifact.Lease transferLease;

        SourceProvenance(RevisionSet revisions, String validationFingerprint,
                         List<Map<String,Object>> dependencies, List<String> logicalPaths, byte[] compiledFilePlans,
                         att.server.api.internal.WorkerInspectionArtifact.Lease transferLease) {
            // Preserve the former untyped closure semantics for restored callers.
            this(revisions, validationFingerprint, dependencies, logicalPaths, logicalPaths,
                    compiledFilePlans, transferLease);
        }

        SourceProvenance(RevisionSet revisions, String validationFingerprint,
                         List<Map<String,Object>> dependencies, List<String> packageLogicalPaths,
                         List<String> configLogicalPaths, byte[] compiledFilePlans,
                         att.server.api.internal.WorkerInspectionArtifact.Lease transferLease) {
            this.revisions = java.util.Objects.requireNonNull(revisions);
            if (validationFingerprint != null && !validationFingerprint.matches("[a-f0-9]{64}"))
                throw new IllegalArgumentException("Execution validation fingerprint is invalid");
            this.validationFingerprint = validationFingerprint;
            this.dependencies = List.copyOf(dependencies == null ? List.of() : dependencies);
            this.packageLogicalPaths = List.copyOf(packageLogicalPaths == null ? List.of() : packageLogicalPaths);
            this.configLogicalPaths = List.copyOf(configLogicalPaths == null ? List.of() : configLogicalPaths);
            LinkedHashSet<String> allPaths = new LinkedHashSet<>(this.packageLogicalPaths);
            allPaths.addAll(this.configLogicalPaths);
            this.logicalPaths = List.copyOf(allPaths);
            this.compiledFilePlans = compiledFilePlans;
            this.transferLease = transferLease;
        }

        Map<String, Object> view() { return view(true); }

        Map<String, Object> view(boolean available) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("schemaVersion", PROVENANCE_VERSION);
            result.put("revisions", ServerRuntime.JSON.convertValue(revisions, Map.class));
            if (validationFingerprint != null) result.put("validationFingerprint", validationFingerprint);
            result.put("dependencyClosure", dependencies);
            result.put("snapshotState", available ? "RETAINED" : "UNAVAILABLE");
            if (!available) result.put("requiredAction", "Review and replace this execution snapshot before running it again.");
            return result;
        }

        List<String> logicalPaths() { return logicalPaths; }

        @Override public void close() {
            compiledFilePlans=null;
            if(transferLease!=null)transferLease.close();
            transferLease=null;
        }
    }

    static final class SourceSnapshot {
        final String leaseId;
        final RevisionSet revisions;
        final Path directory;
        final Path packageRoot;
        final Path configRoot;
        final Path workerConfigPath;
        final Path archivePath;
        final String archiveSha256;
        final String configRelativePath;
        final List<Map<String,Object>> dependencies;
        final List<String> logicalPaths;
        final List<String> packageLogicalPaths;
        final List<String> configLogicalPaths;

        SourceSnapshot(String leaseId, RevisionSet revisions, Path directory, Path packageRoot, Path configRoot, Path workerConfigPath,
                       Path archivePath, String archiveSha256, String configRelativePath,
                       List<Map<String,Object>> dependencies, List<String> packageLogicalPaths,
                       List<String> configLogicalPaths) {
            this.leaseId=leaseId;this.revisions=revisions;this.directory=directory;this.packageRoot=packageRoot;
            this.configRoot=configRoot;this.workerConfigPath=workerConfigPath;
            this.archivePath=archivePath;this.archiveSha256=archiveSha256;this.configRelativePath=configRelativePath;
            this.dependencies=List.copyOf(dependencies==null?List.of():dependencies);
            this.packageLogicalPaths=List.copyOf(packageLogicalPaths==null?List.of():packageLogicalPaths);
            this.configLogicalPaths=List.copyOf(configLogicalPaths==null?List.of():configLogicalPaths);
            LinkedHashSet<String> allPaths=new LinkedHashSet<>(this.packageLogicalPaths);allPaths.addAll(this.configLogicalPaths);
            this.logicalPaths=List.copyOf(allPaths);
        }
    }

    static final class StagedSourceTrees implements AutoCloseable {
        final Path directory;
        final Path packageRoot;
        final Path configRoot;
        final boolean durableCapture;

        StagedSourceTrees(Path directory,boolean durableCapture) {
            this.directory=directory;
            this.packageRoot=directory.resolve("package");
            this.configRoot=directory.resolve("config");
            this.durableCapture=durableCapture;
        }

        @Override public void close() throws IOException { deleteTreeStrict(directory); }
    }

    private static final class Registration {
        final RevisionIdentity identity;
        final String domain;
        final Path root;
        Registration(RevisionIdentity identity, String domain, Path root) {
            this.identity = identity; this.domain = domain; this.root = root;
        }
    }

    private static final class LeaseRecord {
        public String id;
        public String packageId;
        public String environment;
        public Map<String, Object> revisions;
        public String packageRevisionKey;
        public String configRevisionKey;
        public String packageRoot;
        public String configRoot;
        public String configPath;
        public List<String> logicalPaths;
        public List<String> packageLogicalPaths;
        public List<String> configLogicalPaths;
        public List<Map<String,Object>> dependencies;
        public String snapshotArchivePath;
        public String snapshotArchiveSha256;
        public String compiledFilePlansSha256;
        public String packageTreeDigest;
        public String configTreeDigest;
        public String packageExecutableDigest;
        public String configExecutableDigest;
        public Set<String> owners;
    }

    private final Path directory;
    private final Path leasesDirectory;
    private final Path snapshotsDirectory;
    private final Path materializedDirectory;
    private final Path retiredPath;
    private final Map<String, Registration> registrations = new ConcurrentHashMap<>();
    private final Map<String, LeaseRecord> leases = new ConcurrentHashMap<>();
    private final Set<String> retired = ConcurrentHashMap.newKeySet();
    private volatile boolean leaseIndexIncomplete;

    JobSourceClosureStore(Path dataDirectory) throws IOException {
        directory = dataDirectory.resolve("job-source-closures").toAbsolutePath().normalize();
        leasesDirectory = directory.resolve("leases");
        snapshotsDirectory = directory.resolve("snapshots");
        materializedDirectory = directory.resolve("materialized");
        retiredPath = directory.resolve("retired.json");
        createPrivateDirectory(directory);
        createPrivateDirectory(leasesDirectory);
        createPrivateDirectory(snapshotsDirectory);
        createPrivateDirectory(materializedDirectory);
        loadRetired();
        loadLeases();
    }

    synchronized void registerSnapshot(RevisionIdentity identity, String domain, Path root) throws IOException {
        if (identity == null || root == null || !(PACKAGE_DOMAIN.equals(domain) || CONFIG_DOMAIN.equals(domain)))
            throw new IllegalArgumentException("An immutable source revision and scope are required");
        Path canonical = root.toRealPath();
        if (Files.isSymbolicLink(root) || !Files.isDirectory(canonical, LinkOption.NOFOLLOW_LINKS)
                || !canonical.getFileName().toString().equals(identity.revision))
            throw new IOException("Immutable source revision is unavailable");
        String key = revisionKey(identity);
        if (retired.contains(key)) throw new StaleSourceException();
        Registration current = registrations.get(key);
        if (current != null && (!current.root.equals(canonical) || !current.domain.equals(domain)))
            throw new IOException("Immutable source revision identity is ambiguous");
        registrations.put(key, new Registration(identity, domain, canonical));
    }

    SourceProvenance provenance(RevisionSet revisions, String validationFingerprint,
                                List<Map<String,Object>> dependencies, List<String> logicalPaths) {
        return provenance(revisions,validationFingerprint,dependencies,logicalPaths,null);
    }
    SourceProvenance provenance(RevisionSet revisions, String validationFingerprint,
                                List<Map<String,Object>> dependencies, List<String> logicalPaths,
                                byte[] compiledFilePlans) {
        return provenance(revisions,validationFingerprint,dependencies,logicalPaths,compiledFilePlans,null);
    }

    SourceProvenance provenance(RevisionSet revisions, String validationFingerprint,
                                List<Map<String,Object>> dependencies, List<String> logicalPaths,
                                byte[] compiledFilePlans,
                                att.server.api.internal.WorkerInspectionArtifact.Lease transferLease) {
        return new SourceProvenance(revisions, validationFingerprint, dependencies, logicalPaths,
                compiledFilePlans,transferLease);
    }

    SourceProvenance provenance(RevisionSet revisions, String validationFingerprint,
                                List<Map<String,Object>> dependencies, List<String> packageLogicalPaths,
                                List<String> configLogicalPaths, byte[] compiledFilePlans,
                                att.server.api.internal.WorkerInspectionArtifact.Lease transferLease) {
        return new SourceProvenance(revisions, validationFingerprint, dependencies, packageLogicalPaths,
                configLogicalPaths, compiledFilePlans, transferLease);
    }

    @Override public synchronized SourceLease acquire(SourceLeaseRequest request) throws IOException, StaleSourceException {
        return acquire(request, null, List.of(), null);
    }

    synchronized SourceLease acquire(SourceLeaseRequest request, Path workerConfigPath,
                                     List<Map<String, Object>> dependencies, byte[] compiledFilePlans) throws IOException {
        if (request == null || request.packageId == null || request.packageId.isBlank())
            throw new IOException("A Package source scope is required");
        RevisionIdentity business = request.expectedRevisions.packageSourceRevision;
        RevisionIdentity config = request.expectedRevisions.configSource;
        if (business == null || config == null || business.kind != RevisionKind.PACKAGE_SOURCE
                || config.kind != RevisionKind.CONFIG_SOURCE || !request.packageId.equals(business.scopeId)
                || !"central-runtime-config".equals(config.scopeId) || request.logicalPaths.isEmpty())
            throw new StaleSourceException();
        String packageKey = revisionKey(business), configKey = revisionKey(config);
        if (retired.contains(packageKey) || retired.contains(configKey)) throw new StaleSourceException();
        Registration packageSource = registrations.get(packageKey), configSource = registrations.get(configKey);
        if (!available(packageSource, PACKAGE_DOMAIN, business) || !available(configSource, CONFIG_DOMAIN, config))
            throw new StaleSourceException();

        LeaseRecord record = new LeaseRecord();
        record.id = "L" + UUID.randomUUID().toString().replace("-", "").toUpperCase(java.util.Locale.ROOT);
        record.packageId = request.packageId;
        record.environment = request.environment;
        record.revisions = ServerRuntime.JSON.convertValue(request.expectedRevisions, Map.class);
        record.packageRevisionKey = packageKey;
        record.configRevisionKey = configKey;
        record.packageRoot = packageSource.root.toString();
        record.configRoot = configSource.root.toString();
        if(request.legacyUnscopedPaths) {
            LinkedHashSet<String> packagePaths=new LinkedHashSet<>(),configPaths=new LinkedHashSet<>();
            for(String logicalPath:request.logicalPaths) {
                Path packageFile=packageSource.root.resolve(logicalPath).normalize();
                Path configFile=configSource.root.resolve(logicalPath).normalize();
                if(!packageFile.startsWith(packageSource.root)||!configFile.startsWith(configSource.root))throw new StaleSourceException();
                if(Files.exists(packageFile,LinkOption.NOFOLLOW_LINKS))packagePaths.add(logicalPath);
                if(Files.exists(configFile,LinkOption.NOFOLLOW_LINKS))configPaths.add(logicalPath);
                if(!Files.exists(packageFile,LinkOption.NOFOLLOW_LINKS)&&!Files.exists(configFile,LinkOption.NOFOLLOW_LINKS))
                    throw new StaleSourceException();
            }
            record.packageLogicalPaths=List.copyOf(packagePaths);
            record.configLogicalPaths=List.copyOf(configPaths);
        } else {
            record.packageLogicalPaths = List.copyOf(request.packageLogicalPaths);
            record.configLogicalPaths = List.copyOf(request.configLogicalPaths);
        }
        LinkedHashSet<String> approvedPaths=new LinkedHashSet<>(record.packageLogicalPaths);
        approvedPaths.addAll(record.configLogicalPaths);
        record.logicalPaths = List.copyOf(approvedPaths);
        record.dependencies = List.of();
        record.owners = new LinkedHashSet<>(Set.of(request.ownerReference));
        if (workerConfigPath != null)
            configureSnapshot(record, workerConfigPath, dependencies, compiledFilePlans);
        try {
            createSnapshotArchive(record, compiledFilePlans);
            persist(record);
        } catch (IOException failure) {
            try { deleteSnapshotFiles(record); }
            catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
        leases.put(record.id, record);
        return new LeaseHandle(record.id, request.ownerReference);
    }

    @Override public synchronized void release(String leaseId, String ownerReference) throws IOException {
        LeaseRecord record = leases.get(leaseId);
        if (record == null || record.owners == null || !record.owners.remove(ownerReference)) return;
        if (record.owners.isEmpty()) {
            leases.remove(leaseId);
            Files.deleteIfExists(leasePath(leaseId));
            deleteSnapshotFiles(record);
            forceDirectory(leasesDirectory);
        } else persist(record);
    }

    /** Releases a durable Job or Schedule owner without requiring the caller to retain a handle. */
    synchronized void releaseOwner(String ownerReference) throws IOException {
        if (ownerReference == null || ownerReference.isBlank()) return;
        for (LeaseRecord record : new ArrayList<>(leases.values()))
            if (record.owners != null && record.owners.contains(ownerReference)) release(record.id, ownerReference);
    }

    @Override public synchronized void retire(RevisionIdentity revision) throws IOException {
        if (revision == null) throw new IllegalArgumentException("A source revision is required");
        retired.add(revisionKey(revision));
        List<String> values = new ArrayList<>(retired); Collections.sort(values);
        writeAtomic(retiredPath, ServerRuntime.JSON.writeValueAsBytes(values));
    }

    synchronized boolean hasOwner(String ownerReference) {
        if (ownerReference == null) return false;
        for (LeaseRecord record : leases.values())
            if (record.owners != null && record.owners.contains(ownerReference)) return snapshotAvailable(record);
        return false;
    }

    /** Source revisions held by durable Job/Schedule leases must outlive history retention. */
    synchronized Set<String> retainedSourceRevisionIds(String domain,String scopeId) throws IOException {
        if(!PACKAGE_DOMAIN.equals(domain)&&!CONFIG_DOMAIN.equals(domain))
            throw new IllegalArgumentException("The immutable source domain is invalid");
        refreshDurableLeases();
        if(leaseIndexIncomplete)throw new IOException("The immutable source lease index is incomplete");
        Set<String> retained=new LinkedHashSet<>();
        try {
            for(LeaseRecord record:leases.values()) {
                RevisionSet revisions=revisionSet(record.revisions);
                RevisionIdentity identity=PACKAGE_DOMAIN.equals(domain)
                        ?(revisions.packageSourceRevision==null?revisions.businessSource:revisions.packageSourceRevision)
                        :revisions.configSource;
                if(identity==null)throw new IOException("A durable source lease has no revision identity");
                if(scopeId.equals(identity.scopeId)) {
                    if(!identity.revision.matches("R[A-F0-9]{32}"))
                        throw new IOException("A durable source lease revision identity is invalid");
                    retained.add(identity.revision);
                }
            }
        } catch(RuntimeException invalid) {
            throw new IOException("A durable source lease revision identity is invalid",invalid);
        }
        return Collections.unmodifiableSet(retained);
    }

    private void refreshDurableLeases() throws IOException {
        Set<String> present=new LinkedHashSet<>();
        leaseIndexIncomplete=false;
        try(DirectoryStream<Path> paths=Files.newDirectoryStream(leasesDirectory,"L*.json")) {
            for(Path path:paths) {
                if(Files.isSymbolicLink(path)||!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)
                        ||Files.size(path)>SourceSnapshotLimits.MAX_METADATA_BYTES) { leaseIndexIncomplete=true;continue; }
                try {
                    LeaseRecord record=ServerRuntime.JSON.readValue(path.toFile(),LeaseRecord.class);
                    if(record.id==null||!record.id.matches("L[A-F0-9]{32}")||record.owners==null||record.owners.isEmpty()
                            ||record.packageRoot==null||record.configRoot==null||record.revisions==null
                            ||!path.getFileName().toString().equals(record.id+".json")) {
                        leaseIndexIncomplete=true;continue;
                    }
                    normalizeLeasePaths(record);
                    present.add(record.id);leases.put(record.id,record);
                } catch(Exception invalid) { leaseIndexIncomplete=true; }
            }
        }
        if(!leaseIndexIncomplete)leases.keySet().retainAll(present);
    }

    synchronized void bindWorkerConfiguration(String leaseId,Path workerConfigPath) throws IOException {
        bindWorkerConfiguration(leaseId,workerConfigPath,List.of());
    }

    synchronized void bindWorkerConfiguration(String leaseId,Path workerConfigPath,
                                               List<Map<String,Object>> dependencies) throws IOException {
        LeaseRecord record=leases.get(leaseId);
        if(record==null)throw new IOException("The immutable source lease is unavailable");
        try {
            byte[] emptyPlans=att.template.FileExpressionResolver.FileExpressionSnapshot.empty(Path.of(record.packageRoot)).encodeApprovedReferences();
            bindWorkerConfiguration(leaseId,workerConfigPath,dependencies,emptyPlans);
        } catch(IOException failure) { throw failure; }
        catch(Exception failure) { throw new IOException("Unable to encode the empty File-expression plan snapshot",failure); }
    }

    synchronized void bindWorkerConfiguration(String leaseId,Path workerConfigPath,
                                               List<Map<String,Object>> dependencies,byte[] compiledFilePlans) throws IOException {
        LeaseRecord record=leases.get(leaseId);
        if(record==null)throw new IOException("The immutable source lease is unavailable");
        if(record.configPath!=null&&record.snapshotArchiveSha256!=null)
            throw new IOException("The immutable source lease already has a Worker snapshot");
        String oldConfigPath=record.configPath,oldPlansDigest=record.compiledFilePlansSha256;
        String oldArchivePath=record.snapshotArchivePath,oldArchiveDigest=record.snapshotArchiveSha256;
        String oldPackageDigest=record.packageTreeDigest,oldConfigDigest=record.configTreeDigest;
        String oldPackageExecutableDigest=record.packageExecutableDigest,oldConfigExecutableDigest=record.configExecutableDigest;
        List<String> oldLogicalPaths=record.logicalPaths;
        List<String> oldPackageLogicalPaths=record.packageLogicalPaths,oldConfigLogicalPaths=record.configLogicalPaths;
        List<Map<String,Object>> oldDependencies=record.dependencies;
        Path archive=snapshotsDirectory.resolve(record.id+".zip"),rollbackArchive=null;
        boolean rollbackArchiveReady=false;
        byte[] oldLeaseBytes=null;
        try {
            Path lease=leasePath(record.id);
            if(Files.isRegularFile(lease,LinkOption.NOFOLLOW_LINKS)&&!Files.isSymbolicLink(lease))
                oldLeaseBytes=Files.readAllBytes(lease);
            if(oldArchiveDigest!=null&&Files.isRegularFile(archive,LinkOption.NOFOLLOW_LINKS)
                    &&!Files.isSymbolicLink(archive)) {
                if(!oldArchiveDigest.equals(digestFile(archive)))throw new StaleSourceException();
                rollbackArchive=snapshotsDirectory.resolve(".rollback-"+record.id+"-"+UUID.randomUUID().toString().replace("-",""));
                Files.copy(archive,rollbackArchive,StandardCopyOption.COPY_ATTRIBUTES);
                rollbackArchiveReady=true;
            }
            configureSnapshot(record, workerConfigPath, dependencies, compiledFilePlans);
            createSnapshotArchive(record,compiledFilePlans);
            persist(record);
            if(rollbackArchive!=null)Files.deleteIfExists(rollbackArchive);
        } catch(IOException failure) {
            try {
                if(rollbackArchiveReady&&rollbackArchive!=null&&Files.exists(rollbackArchive,LinkOption.NOFOLLOW_LINKS))
                    Files.move(rollbackArchive,archive,StandardCopyOption.REPLACE_EXISTING);
                else if(oldArchiveDigest==null||!oldArchiveDigest.equals(digestIfRegular(archive)))
                    Files.deleteIfExists(archive);
            } catch(IOException cleanup) { failure.addSuppressed(cleanup); }
            record.configPath=oldConfigPath;record.compiledFilePlansSha256=oldPlansDigest;
            record.logicalPaths=oldLogicalPaths;record.packageLogicalPaths=oldPackageLogicalPaths;
            record.configLogicalPaths=oldConfigLogicalPaths;record.dependencies=oldDependencies;
            record.snapshotArchivePath=oldArchivePath;record.snapshotArchiveSha256=oldArchiveDigest;
            record.packageTreeDigest=oldPackageDigest;record.configTreeDigest=oldConfigDigest;
            record.packageExecutableDigest=oldPackageExecutableDigest;record.configExecutableDigest=oldConfigExecutableDigest;
            if(oldLeaseBytes!=null)try { writeAtomic(leasePath(record.id),oldLeaseBytes); }
            catch(IOException cleanup) { failure.addSuppressed(cleanup); }
            if(rollbackArchive!=null)try { Files.deleteIfExists(rollbackArchive); }
            catch(IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private static String digestIfRegular(Path path) throws IOException {
        return !Files.isSymbolicLink(path)&&Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)?digestFile(path):null;
    }

    private static void configureSnapshot(LeaseRecord record, Path workerConfigPath,
                                          List<Map<String, Object>> dependencies, byte[] compiledFilePlans) throws IOException {
        if(compiledFilePlans==null||compiledFilePlans.length==0||compiledFilePlans.length>128L*1024L*1024L)
            throw new IOException("The approved File-expression plans are unavailable or oversized");
        Path root=Path.of(record.configRoot).toRealPath(),file=workerConfigPath.toRealPath();
        if(!file.startsWith(root)||!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)||Files.isSymbolicLink(workerConfigPath))
            throw new StaleSourceException();
        record.configPath=root.relativize(file).toString().replace(java.io.File.separatorChar,'/');
        LinkedHashSet<String> configPaths=new LinkedHashSet<>(record.configLogicalPaths==null
                ?Collections.<String>emptyList():record.configLogicalPaths);
        configPaths.add(record.configPath);
        record.configLogicalPaths=List.copyOf(configPaths);
        LinkedHashSet<String> allPaths=new LinkedHashSet<>(record.packageLogicalPaths==null
                ?Collections.<String>emptyList():record.packageLogicalPaths);
        allPaths.addAll(record.configLogicalPaths);
        record.logicalPaths=List.copyOf(allPaths);
        record.dependencies=dependencies==null?List.of():List.copyOf(dependencies);
        record.compiledFilePlansSha256=digest(compiledFilePlans);
    }

    synchronized SourceLease retainOwner(String ownerReference,String newOwner) throws IOException {
        for(LeaseRecord record:leases.values())if(record.owners!=null&&record.owners.contains(ownerReference))
            return new LeaseHandle(record.id,ownerReference).retain(newOwner);
        throw new StaleSourceException();
    }

    synchronized SourceSnapshot snapshotForOwner(String ownerReference) throws IOException {
        for(LeaseRecord record:leases.values())if(record.owners!=null&&record.owners.contains(ownerReference)) {
            verifySnapshot(record);
            Path root=materializeSnapshot(record);
            Path packageRoot=root.resolve("package");
            Path configRoot=root.resolve("config");
            RevisionSet revisions=revisionSet(record.revisions);
            if(revisions.businessSource==null||revisions.configSource==null)throw new StaleSourceException();
            Path workerConfig=record.configPath==null?null:configRoot.resolve(record.configPath).normalize();
            if(workerConfig==null||!workerConfig.startsWith(configRoot)||!Files.isRegularFile(workerConfig,LinkOption.NOFOLLOW_LINKS)
                    ||Files.isSymbolicLink(workerConfig))throw new StaleSourceException();
            return new SourceSnapshot(record.id,revisions,root,packageRoot,configRoot,workerConfig,
                    Path.of(record.snapshotArchivePath),record.snapshotArchiveSha256,record.configPath,
                    record.dependencies,record.packageLogicalPaths,record.configLogicalPaths);
        }
        throw new StaleSourceException();
    }

    /**
     * Disposable, unowned candidate capture. The clock is supplied by trusted server code and
     * can be controlled by deterministic tests. This is intentionally not called by admission
     * or dispatch.
     */
    /**
     * Measures the exact approved file set before staging so the managed-store reservation can
     * cover the whole capture. The staged copy still rechecks the approval and enforces this
     * byte ceiling, so a concurrent source growth cannot consume unreserved disk.
     */
    static SourceCaptureEstimate estimateApprovedSource(
            LiveSourceIdentity.ValidatedExecutionIdentity approval, ResolvedLiveSourceContext context,
            byte[] compiledFilePlans, Clock clock) throws IOException {
        Objects.requireNonNull(approval,"validated approval");
        Objects.requireNonNull(context,"trusted live context");
        Objects.requireNonNull(clock,"trusted clock");
        LiveSourceIdentity.requireNotExpired(approval,clock.instant());
        LiveSourceIdentity.verifyContextBinding(approval,context);
        List<String> packagePaths=LiveSourceIdentity.validateLogicalPaths(approval.packageLogicalPaths(),false);
        List<String> configPaths=LiveSourceIdentity.validateLogicalPaths(approval.configLogicalPaths(),false);
        if(packagePaths.size()+configPaths.size()>LiveSourceIdentity.MAX_FILES)
            throw new IOException("Selected source closure exceeds its file limit");
        Path packageRoot=LiveSourceIdentity.canonicalDirectory(context.packageRoot(),"Registered Package root");
        Path configRoot=LiveSourceIdentity.canonicalDirectory(context.globalConfigRoot(),"Configured Global Config root");
        long total=0;
        for(var item:List.of(java.util.Map.entry(packageRoot,packagePaths),
                java.util.Map.entry(configRoot,configPaths))) {
            for(String relative:item.getValue()) {
                Path file=LiveSourceIdentity.resolveSelectedFile(item.getKey(),relative);
                long size=Files.size(file);
                if(size<0||size>LiveSourceIdentity.MAX_FILE_BYTES)
                    throw new IOException("Selected source file exceeds its size limit");
                try { total=Math.addExact(total,size); }
                catch(ArithmeticException overflow) { throw new IOException("Selected source closure size is unavailable",overflow); }
                if(total>LiveSourceIdentity.MAX_TOTAL_BYTES)
                    throw new SnapshotSizeLimitException("ATT-SOURCE-SNAPSHOT-TOTAL-LIMIT",
                            "The approved source closure exceeds its aggregate size limit");
            }
        }
        long plans=compiledFilePlans==null?0:compiledFilePlans.length;
        if(plans>128L*1024L*1024L)
            throw new IOException("The approved File-expression plans exceed their size limit");
        long combined;
        try {combined=Math.addExact(total,plans);}
        catch(ArithmeticException overflow) {throw new IOException("Approved source reservation size is unavailable",overflow);}
        return new SourceCaptureEstimate(total,combined,packagePaths.size()+configPaths.size()+(plans>0?1:0));
    }

    static StagedSourceTrees stageApprovedSourceForVerification(
            LiveSourceIdentity.ValidatedExecutionIdentity approval, ResolvedLiveSourceContext context,
            Path stagingParent, Clock clock) throws IOException {
        return stageApprovedSourceForVerification(approval, context, stagingParent, null, clock);
    }

    /**
     * Disposable capture for managed admission, including the exact compiled File-expression
     * plans that were approved with the source closure. Plans are a sibling metadata file, not
     * Package or Config source, so the selected-source digest remains unchanged.
     */
    static StagedSourceTrees stageApprovedSourceForVerification(
            LiveSourceIdentity.ValidatedExecutionIdentity approval, ResolvedLiveSourceContext context,
            Path stagingParent, byte[] compiledFilePlans, Clock clock) throws IOException {
        return stageApprovedSourceForVerification(approval,context,stagingParent,compiledFilePlans,clock,
                LiveSourceIdentity.MAX_TOTAL_BYTES);
    }

    static StagedSourceTrees stageApprovedSourceForVerification(
            LiveSourceIdentity.ValidatedExecutionIdentity approval, ResolvedLiveSourceContext context,
            Path stagingParent, byte[] compiledFilePlans, Clock clock, long maxSourceBytes) throws IOException {
        Objects.requireNonNull(clock,"clock");
        if(maxSourceBytes<0||maxSourceBytes>LiveSourceIdentity.MAX_TOTAL_BYTES)
            throw new IllegalArgumentException("The source staging reservation is invalid");
        if (compiledFilePlans != null && (compiledFilePlans.length == 0
                || compiledFilePlans.length > 128L * 1024L * 1024L))
            throw new IOException("The approved File-expression plans are unavailable or oversized");
        LiveSourceIdentity.requireNotExpired(approval,clock.instant());
        LiveSourceIdentity.verifyContextBinding(approval,context);
        List<String> packagePaths=LiveSourceIdentity.validateLogicalPaths(approval.packageLogicalPaths(),false);
        List<String> configPaths=LiveSourceIdentity.validateLogicalPaths(approval.configLogicalPaths(),false);
        if(packagePaths.size()+configPaths.size()>LiveSourceIdentity.MAX_FILES)
            throw new IOException("Selected source closure exceeds its file limit");
        Path packageSource=LiveSourceIdentity.canonicalDirectory(context.packageRoot(),"Registered Package root");
        Path configSource=LiveSourceIdentity.canonicalDirectory(context.globalConfigRoot(),"Configured Global Config root");
        Path parent=LiveSourceIdentity.canonicalDirectory(stagingParent,"Private staging parent");
        Path staged=null;
        try {
            staged=Files.createTempDirectory(parent,".att-live-source-",privateStagingDirectoryAttribute());
            createPrivateStagingDirectory(staged);
            Path packageRoot=staged.resolve("package"),configRoot=staged.resolve("config");
            createPrivateStagingDirectory(packageRoot);
            createPrivateStagingDirectory(configRoot);
            long[] totalBytes={0L};
            copySelectedFilesToStaging(packageSource,packageRoot,packagePaths,totalBytes,maxSourceBytes);
            copySelectedFilesToStaging(configSource,configRoot,configPaths,totalBytes,maxSourceBytes);
            LiveSourceIdentity.verifyCaptured(approval,packageRoot,configRoot,clock.instant());
            LiveSourceIdentity.requireNotExpired(approval,clock.instant());
            if (compiledFilePlans != null) {
                try {
                    att.template.FileExpressionResolver.FileExpressionSnapshot.open(packageRoot,compiledFilePlans);
                } catch (Exception stalePlans) {
                    att.template.FileExpressionResolver.FileExpressionPlanException typed=
                            att.template.FileExpressionResolver.FileExpressionPlanException.find(stalePlans);
                    if (typed != null) throw typed;
                    throw new IOException("The approved File-expression plans could not be verified", stalePlans);
                }
                Path plans=staged.resolve("file-plans.bin");
                Files.createFile(plans,privateStagingFileAttribute());
                try (FileChannel channel=FileChannel.open(plans,StandardOpenOption.WRITE)) {
                    ByteBuffer buffer=ByteBuffer.wrap(compiledFilePlans);
                    while (buffer.hasRemaining()) channel.write(buffer);
                    channel.force(true);
                }
            }
            ManagedSourcePromotionStore.forceStagedDirectories(staged);
            ManagedSourcePromotionStore.forceDirectoryStrict(parent);
            return new StagedSourceTrees(staged,true);
        } catch(IOException|RuntimeException failure) {
            if(staged!=null)try { deleteTreeStrict(staged); }
            catch(IOException cleanup) { failure.addSuppressed(cleanup); }
            if(failure instanceof IOException io)throw io;
            throw new IOException("Unable to stage the approved source closure",failure);
        }
    }

    static RevisionSet revisionsFromProvenance(Map<String,Object> provenance) {
        if(provenance==null||!PROVENANCE_VERSION.equals(provenance.get("schemaVersion"))
                ||!(provenance.get("revisions") instanceof Map<?,?> revisions))
            throw new IllegalArgumentException("Source revision provenance is invalid");
        Map<String,Object> values=new LinkedHashMap<>();
        for(Map.Entry<?,?> entry:revisions.entrySet())if(entry.getKey() instanceof String key)values.put(key,entry.getValue());
        return revisionSet(values);
    }

    static String validationFingerprint(Map<String,Object> provenance) {
        Object value=provenance==null?null:provenance.get("validationFingerprint");
        return value instanceof String?(String)value:null;
    }

    synchronized boolean verifyDispatch(String leaseId, String ownerReference, String archivePath,
                                        String archiveSha256,String configRelativePath) {
        LeaseRecord record = leases.get(leaseId);
        return record != null && record.owners != null && record.owners.contains(ownerReference)
                && record.configPath != null && java.util.Objects.equals(record.snapshotArchivePath,archivePath)
                && java.util.Objects.equals(record.snapshotArchiveSha256,archiveSha256)
                && java.util.Objects.equals(record.configPath,configRelativePath)
                && snapshotAvailable(record);
    }

    /** Confirms the compatibility source lease still exists for a Job-owned v4 capture. */
    synchronized boolean verifyJobOwnedDispatch(String leaseId, String ownerReference) {
        LeaseRecord record = leases.get(leaseId);
        return record != null && record.owners != null && record.owners.contains(ownerReference)
                && snapshotAvailable(record);
    }

    synchronized void close() { }

    private boolean available(Registration registration, String domain, RevisionIdentity identity) {
        if (registration == null || !registration.domain.equals(domain) || !registration.identity.revision.equals(identity.revision)) return false;
        try {
            Path root = registration.root.toRealPath();
            return root.equals(registration.root) && !Files.isSymbolicLink(root)
                    && Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)
                    && root.getFileName().toString().equals(identity.revision);
        } catch (IOException unavailable) { return false; }
    }

    private final class LeaseHandle implements SourceLease {
        private final String id;
        private final String owner;
        private volatile boolean closed;
        LeaseHandle(String id, String owner) { this.id = id; this.owner = owner; }
        @Override public String leaseId() { return id; }
        @Override public RevisionSet revisions() {
            synchronized (JobSourceClosureStore.this) {
                LeaseRecord record = leases.get(id);
                if (record == null) throw new IllegalStateException("Source lease is unavailable");
                return revisionSet(record.revisions);
            }
        }
        @Override public VersionedSourceBytes read(String logicalPath) throws IOException {
            synchronized (JobSourceClosureStore.this) {
                LeaseRecord record = requireLease(id, owner);
                String normalized = safeLogicalPath(logicalPath);
                if (record.logicalPaths == null || !record.logicalPaths.contains(normalized))
                    throw new IOException("The source path is outside the approved closure");
                RevisionSet revisions = revisionSet(record.revisions);
                Path verified = verifiedArchiveCopy(record);
                Throwable primaryFailure=null;
                try (ZipFile archive = new ZipFile(verified.toFile())) {
                    ZipEntry entry = archive.getEntry("package/" + normalized);
                    RevisionIdentity identity = revisions.businessSource;
                    if (entry == null) { entry = archive.getEntry("config/" + normalized); identity = revisions.configSource; }
                    if (entry == null || entry.isDirectory()) throw new IOException("The source path is unavailable in the retained revision");
                    if (entry.getSize() > MAX_READ_BYTES) throw new IOException("The retained source file exceeds the read limit");
                    byte[] bytes;
                    try (InputStream input = archive.getInputStream(entry); java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
                        byte[] buffer = new byte[8192]; int count; long total = 0;
                        while ((count = input.read(buffer)) >= 0) {
                            total += count;
                            if (total > MAX_READ_BYTES) throw new IOException("The retained source file exceeds the read limit");
                            output.write(buffer, 0, count);
                        }
                        bytes = output.toByteArray();
                    }
                    return new VersionedSourceBytes(identity, normalized, digest(bytes), bytes);
                } catch(IOException|RuntimeException failure) {
                    primaryFailure=failure;
                    throw failure;
                } finally {
                    try { Files.deleteIfExists(verified); }
                    catch(IOException cleanup) {
                        if(primaryFailure!=null)primaryFailure.addSuppressed(cleanup);
                        else throw cleanup;
                    }
                }
            }
        }
        @Override public SourceLease retain(String ownerReference) throws IOException {
            if (ownerReference == null || ownerReference.isBlank()) throw new IllegalArgumentException("A source lease owner is required");
            synchronized (JobSourceClosureStore.this) {
                LeaseRecord record = requireLease(id, owner);
                if (record.owners.add(ownerReference)) try { persist(record); }
                catch (IOException failure) { record.owners.remove(ownerReference); throw failure; }
                return new LeaseHandle(id, ownerReference);
            }
        }
        @Override public void close() {
            if (closed) return;
            closed = true;
            try { release(id, owner); }
            catch (IOException failure) { logLeaseFailure(id, owner, "source-lease.release", failure); }
        }
    }

    private LeaseRecord requireLease(String id, String owner) throws IOException {
        LeaseRecord record = leases.get(id);
        if (record == null || record.owners == null || !record.owners.contains(owner))
            throw new IOException("The immutable source lease is unavailable");
        return record;
    }

    private boolean snapshotAvailable(LeaseRecord record) {
        try { verifySnapshot(record); return true; }
        catch (Exception unavailable) {
            String owner = record.owners == null || record.owners.isEmpty() ? "unavailable" : record.owners.iterator().next();
            logLeaseFailure(record.id, owner, "source-snapshot.verify", unavailable);
            return false;
        }
    }

    void logOwnerFailure(String owner, String stage, Throwable failure) {
        String id = "unavailable";
        for (LeaseRecord record : leases.values())
            if (record.owners != null && record.owners.contains(owner)) { id = record.id; break; }
        logLeaseFailure(id, owner, stage, failure);
    }

    private void logLeaseFailure(String leaseId, String owner, String stage, Throwable failure) {
        if (failure == null) return;
        String correlation = owner != null && owner.matches("[A-Za-z0-9._:-]{1,160}") ? owner : "unavailable";
        String lease = leaseId != null && leaseId.matches("[A-Za-z0-9._:-]{1,160}") ? leaseId : "unavailable";
        String phase = stage != null && stage.matches("[A-Za-z0-9_.-]{1,100}") ? stage : "unknown";
        java.io.StringWriter buffer = new java.io.StringWriter();
        failure.printStackTrace(new java.io.PrintWriter(buffer));
        String trace = att.security.SecretProtection.text(buffer.toString());
        LeaseRecord record = leases.get(leaseId);
        if (record != null) {
            for (String root : new String[] { record.packageRoot, record.configRoot }) {
                if (root == null) continue;
                try { trace = att.core.PathPresentation.displayDiagnosticText(trace, java.nio.file.Paths.get(root)); }
                catch (RuntimeException ignoredInvalidRoot) { }
            }
        }
        trace = trace.replace("\r\n", "\n").replace('\r', '\n');
        if (trace.length() > 12000) trace = trace.substring(0, 12000) + "\n... source lease trace truncated ...";
        java.util.logging.Logger.getLogger(JobSourceClosureStore.class.getName()).warning(
                "ATT protected failure ownerReference=" + correlation + " leaseId=" + lease
                        + " stage=" + phase + "\nstackTrace:\n" + trace);
    }

    private void verifySnapshot(LeaseRecord record) throws IOException {
        if (record.configPath == null || record.logicalPaths == null || record.logicalPaths.isEmpty()
                || record.snapshotArchiveSha256 == null || record.packageTreeDigest == null || record.configTreeDigest == null
                || record.packageExecutableDigest == null || record.configExecutableDigest == null
                || record.compiledFilePlansSha256 == null || !record.compiledFilePlansSha256.matches("[a-f0-9]{64}"))
            throw new StaleSourceException();
        Path verified = null;
        Throwable primaryFailure = null;
        try {
            verified = verifiedArchiveCopy(record);
            try (ZipFile archive = new ZipFile(verified.toFile())) {
                JsonNode manifest = readSnapshotManifest(archive);
                if (!snapshotManifestMatches(record, manifest)) throw new StaleSourceException();
                String configEntry = "config/" + record.configPath;
                if (archive.getEntry(configEntry) == null) throw new StaleSourceException();
                ZipEntry plans=archive.getEntry("file-plans.bin");
                if(plans==null||plans.isDirectory()||plans.getSize()<=0||plans.getSize()>128L*1024L*1024L
                        ||!record.compiledFilePlansSha256.equals(digestEntry(archive,plans)))throw new StaleSourceException();
            }
        } catch (java.util.zip.ZipException invalidArchive) {
            primaryFailure=invalidArchive;
            throw new StaleSourceException(invalidArchive);
        } catch (IOException | RuntimeException unavailable) {
            primaryFailure = unavailable;
            throw unavailable;
        } finally {
            if (verified != null) try { Files.deleteIfExists(verified); }
            catch (IOException cleanup) { if (primaryFailure != null) primaryFailure.addSuppressed(cleanup); else throw cleanup; }
        }
    }

    private Path verifiedArchiveCopy(LeaseRecord record) throws IOException {
        Path expected = snapshotsDirectory.resolve(record.id + ".zip").toAbsolutePath().normalize();
        if (record.snapshotArchivePath == null || !expected.toString().equals(record.snapshotArchivePath))
            throw new StaleSourceException();
        Path source = expected;
        if (Files.isSymbolicLink(source) || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)
                || Files.size(source) > MAX_SNAPSHOT_BYTES) throw new StaleSourceException();
        Path copy = snapshotsDirectory.resolve(".verify-" + UUID.randomUUID().toString().replace("-", "") + ".zip");
        try {
            Files.copy(source, copy, StandardCopyOption.COPY_ATTRIBUTES);
            try { Files.setPosixFilePermissions(copy, EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)); }
            catch (UnsupportedOperationException ignored) { }
            if (!record.snapshotArchiveSha256.equals(digestFile(copy))) throw new StaleSourceException();
            return copy;
        } catch (Exception failure) {
            try { Files.deleteIfExists(copy); }
            catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            if (failure instanceof IOException io) throw io;
            throw new IOException("The immutable source snapshot is unavailable", failure);
        }
    }

    private Path materializeSnapshot(LeaseRecord record) throws IOException {
        Path destination = materializedDirectory.resolve(record.id);
        if (materializedMatches(record, destination)) return destination;
        deleteTreeStrict(destination);
        Path temporary = materializedDirectory.resolve("." + record.id + ".tmp-" + UUID.randomUUID().toString().replace("-", ""));
        createPrivateDirectory(temporary);
        Path verified = null;
        Throwable primaryFailure = null;
        try {
            verified = verifiedArchiveCopy(record);
            try (ZipFile archive = new ZipFile(verified.toFile())) {
                JsonNode manifest = readSnapshotManifest(archive);
                if (!snapshotManifestMatches(record, manifest)) throw new StaleSourceException();
                extractSnapshotTree(archive, temporary, "package", manifest.path("packageSymlinks"),manifest.path("packageExecutableFiles"));
                extractSnapshotTree(archive, temporary, "config", manifest.path("configSymlinks"),manifest.path("configExecutableFiles"));
                Path packageRoot = temporary.resolve("package"), configRoot = temporary.resolve("config");
                if (!record.packageTreeDigest.equals(SourceRevisionStore.treeDigest(packageRoot))
                        || !record.configTreeDigest.equals(SourceRevisionStore.treeDigest(configRoot))
                        || !record.packageExecutableDigest.equals(executableDigestTree(packageRoot))
                        || !record.configExecutableDigest.equals(executableDigestTree(configRoot))) throw new StaleSourceException();
                Path config = configRoot.resolve(record.configPath).normalize();
                if (!config.startsWith(configRoot) || !Files.isRegularFile(config, LinkOption.NOFOLLOW_LINKS)
                        || Files.isSymbolicLink(config)) throw new StaleSourceException();
            }
            try { Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE); }
            catch (java.nio.file.AtomicMoveNotSupportedException unsupported) { Files.move(temporary, destination); }
            forceDirectory(materializedDirectory);
            return destination;
        } catch (IOException failure) {
            primaryFailure = failure;
            try { deleteTreeStrict(temporary); }
            catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        } catch (Exception unavailable) {
            IOException wrapped = new IOException("The immutable source snapshot could not be restored", unavailable);
            primaryFailure = wrapped;
            try { deleteTreeStrict(temporary); }
            catch (IOException cleanup) { wrapped.addSuppressed(cleanup); }
            throw wrapped;
        } finally {
            if (verified != null) try { Files.deleteIfExists(verified); }
            catch (IOException cleanup) { if (primaryFailure != null) primaryFailure.addSuppressed(cleanup); else throw cleanup; }
        }
    }

    private boolean materializedMatches(LeaseRecord record, Path destination) {
        try {
            Path packageRoot = destination.resolve("package"), configRoot = destination.resolve("config");
            Path config = configRoot.resolve(record.configPath).normalize();
            return !Files.isSymbolicLink(destination) && Files.isDirectory(packageRoot, LinkOption.NOFOLLOW_LINKS)
                    && Files.isDirectory(configRoot, LinkOption.NOFOLLOW_LINKS)
                    && record.packageTreeDigest.equals(SourceRevisionStore.treeDigest(packageRoot))
                    && record.configTreeDigest.equals(SourceRevisionStore.treeDigest(configRoot))
                    && record.packageExecutableDigest.equals(executableDigestTree(packageRoot))
                    && record.configExecutableDigest.equals(executableDigestTree(configRoot))
                    && config.startsWith(configRoot) && Files.isRegularFile(config, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isSymbolicLink(config);
        } catch (Exception unavailable) { return false; }
    }

    JsonNode readSnapshotManifest(ZipFile archive) throws IOException {
        ZipEntry entry = archive.getEntry("manifest.json");
        if (entry == null || entry.isDirectory() || entry.getSize() < 0
                || entry.getSize() > SourceSnapshotLimits.MAX_METADATA_BYTES) throw new StaleSourceException();
        try (InputStream input = archive.getInputStream(entry)) {
            byte[] bytes = input.readNBytes(SourceSnapshotLimits.MAX_METADATA_BYTES + 1);
            if (bytes.length > SourceSnapshotLimits.MAX_METADATA_BYTES) throw new StaleSourceException();
            JsonNode manifest;
            try { manifest = ServerRuntime.JSON.readTree(bytes); }
            catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
                throw new StaleSourceException(invalid);
            }
            if (manifest == null || !SNAPSHOT_VERSION.equals(manifest.path("schemaVersion").asText())) throw new StaleSourceException();
            return manifest;
        }
    }

    private boolean snapshotManifestMatches(LeaseRecord record, JsonNode manifest) {
        RevisionSet revisions;
        try { revisions = revisionSet(record.revisions); } catch (RuntimeException invalid) { return false; }
        return record.packageId.equals(manifest.path("packageId").asText())
                && record.configPath.equals(manifest.path("configurationPath").asText())
                && java.util.Objects.equals(record.compiledFilePlansSha256,manifest.path("compiledFilePlansSha256").asText(null))
                && record.packageTreeDigest.equals(manifest.path("packageTreeDigest").asText())
                && record.configTreeDigest.equals(manifest.path("configTreeDigest").asText())
                && java.util.Objects.equals(record.packageExecutableDigest,manifest.path("packageExecutableDigest").asText(null))
                && java.util.Objects.equals(record.configExecutableDigest,manifest.path("configExecutableDigest").asText(null))
                && java.util.Objects.equals(record.packageExecutableDigest,executableDigestManifest(manifest.path("packageExecutableFiles")))
                && java.util.Objects.equals(record.configExecutableDigest,executableDigestManifest(manifest.path("configExecutableFiles")))
                && (!manifest.has("packageLogicalPaths") || manifestPathsMatch(manifest.path("packageLogicalPaths"),record.packageLogicalPaths))
                && (!manifest.has("configLogicalPaths") || manifestPathsMatch(manifest.path("configLogicalPaths"),record.configLogicalPaths))
                && revisions.packageSourceRevision.revision.equals(manifest.path("packageSourceRevision")
                        .asText(manifest.path("packageRevision").asText()))
                && revisions.packageSourceRevision.revision.equals(manifest.path("packageRevision").asText(
                        manifest.path("packageSourceRevision").asText()))
                && revisions.configSource.revision.equals(manifest.path("configRevision").asText())
                && (revisions.executionRevisionDigest==null
                    ?manifest.path("executionRevisionDigest").isMissingNode()||manifest.path("executionRevisionDigest").isNull()
                    :revisions.executionRevisionDigest.revision.equals(manifest.path("executionRevisionDigest").asText()));
    }

    private static boolean manifestPathsMatch(JsonNode paths,List<String> expected) {
        if(paths==null||!paths.isArray()||expected==null||paths.size()!=expected.size())return false;
        for(int index=0;index<expected.size();index++)
            if(!paths.get(index).isTextual()||!expected.get(index).equals(paths.get(index).asText()))return false;
        return true;
    }

    private void extractSnapshotTree(ZipFile archive, Path destination, String tree, JsonNode symlinks,
                                    JsonNode executableFiles) throws IOException {
        Path root = destination.resolve(tree);
        createPrivateDirectory(root);
        java.util.Enumeration<? extends ZipEntry> entries = archive.entries();
        long total = 0; Set<String> seen = new LinkedHashSet<>();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            String name = entry.getName();
            if (!name.startsWith(tree + "/")) continue;
            String relative = name.substring(tree.length() + 1);
            if (relative.isEmpty()) continue;
            String safe = safeLogicalPath(relative);
            if (!seen.add(safe)) throw new StaleSourceException();
            Path target = root.resolve(safe).normalize();
            if (!target.startsWith(root)) throw new StaleSourceException();
            if (entry.isDirectory()) { createPrivateDirectory(target); continue; }
            if (entry.getSize() < 0 || entry.getSize() > MAX_SNAPSHOT_BYTES) throw new StaleSourceException();
            total += entry.getSize();
            if (total > MAX_SNAPSHOT_BYTES) throw new StaleSourceException();
            createPrivateDirectory(target.getParent());
            try (InputStream input = archive.getInputStream(entry); OutputStream output = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                byte[] buffer = new byte[8192]; int count; long copied = 0;
                while ((count = input.read(buffer)) >= 0) {
                    copied += count;
                    if (copied > MAX_SNAPSHOT_BYTES) throw new StaleSourceException();
                    output.write(buffer, 0, count);
                }
                if (entry.getSize() != copied) throw new StaleSourceException();
            }
        }
        restoreExecutableFiles(root, executableFiles);
        if (symlinks != null && symlinks.isObject()) {
            var fields = symlinks.fields();
            while (fields.hasNext()) {
                var link = fields.next();
                String relative = safeLogicalPath(link.getKey());
                String targetText = link.getValue().asText();
                Path target = Path.of(targetText);
                if (target.isAbsolute() || target.toString().isBlank()) throw new StaleSourceException();
                Path linkPath = root.resolve(relative).normalize(), resolved = linkPath.getParent().resolve(target).normalize();
                if (!linkPath.startsWith(root) || !resolved.startsWith(root) || Files.exists(linkPath, LinkOption.NOFOLLOW_LINKS)) throw new StaleSourceException();
                createPrivateDirectory(linkPath.getParent());
                Files.createSymbolicLink(linkPath, target);
            }
        }
    }

    private static final class CapturedEntry {
        final String path;
        final String type;
        final String fingerprint;
        final boolean executable;
        CapturedEntry(String path, String type, String fingerprint,boolean executable) {
            this.path=path;this.type=type;this.fingerprint=fingerprint;this.executable=executable;
        }
    }

    private static final class CapturedFileRead {
        final String fingerprint;
        final boolean executable;
        final long modeFingerprint;

        CapturedFileRead(String fingerprint,boolean executable,long modeFingerprint) {
            this.fingerprint=fingerprint;
            this.executable=executable;
            this.modeFingerprint=modeFingerprint;
        }
    }

    private static String digestEntry(ZipFile archive,ZipEntry entry) throws IOException {
        MessageDigest digest=sha256();
        try(InputStream input=archive.getInputStream(entry)) {
            byte[] buffer=new byte[8192];int read;long total=0;
            while((read=input.read(buffer))>=0) {
                total+=read;if(total>128L*1024L*1024L)throw new StaleSourceException();
                digest.update(buffer,0,read);
            }
        }
        return java.util.HexFormat.of().formatHex(digest.digest());
    }

    private void createSnapshotArchive(LeaseRecord record,byte[] compiledFilePlans) throws IOException {
        Path packageRoot=Path.of(record.packageRoot),configRoot=Path.of(record.configRoot);
        try {
            List<CapturedEntry> packageEntries=new ArrayList<>(),configEntries=new ArrayList<>();
            Map<String,String> packageLinks=new LinkedHashMap<>(),configLinks=new LinkedHashMap<>();
            long[] total={0};
            Set<String> packagePaths=selectedSnapshotPaths(record.packageLogicalPaths);
            Set<String> configPaths=selectedSnapshotPaths(record.configLogicalPaths);
            Path archive=snapshotsDirectory.resolve(record.id+".zip");
            if(Files.isSymbolicLink(archive))throw new IOException("The source snapshot archive path is unsafe");
            Path temporary=snapshotsDirectory.resolve("."+record.id+".tmp-"+UUID.randomUUID().toString().replace("-",""));
            try {
                try(OutputStream file=Files.newOutputStream(temporary,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);
                    ZipOutputStream zip=new ZipOutputStream(file,StandardCharsets.UTF_8)) {
                    captureTree(zip,packageRoot,"package",packageEntries,packageLinks,total,packagePaths);
                    captureTree(zip,configRoot,"config",configEntries,configLinks,total,configPaths);
                    Set<String> capturedPackagePaths=new LinkedHashSet<>(),capturedConfigPaths=new LinkedHashSet<>();
                    for(CapturedEntry entry:packageEntries)capturedPackagePaths.add(entry.path);
                    for(CapturedEntry entry:configEntries)capturedConfigPaths.add(entry.path);
                    if(!capturedPackagePaths.containsAll(packagePaths))
                        throw new MissingSnapshotSourceException(firstMissing(packagePaths, capturedPackagePaths));
                    if(!capturedConfigPaths.containsAll(configPaths))
                        throw new MissingSnapshotSourceException(firstMissing(configPaths, capturedConfigPaths));
                    verifyCapturedTree(packageRoot,packageEntries);
                    verifyCapturedTree(configRoot,configEntries);
                    String packageDigest=treeDigest(packageEntries),configDigest=treeDigest(configEntries);
                    String packageModes=executableDigestEntries(packageEntries),configModes=executableDigestEntries(configEntries);
                    if(compiledFilePlans!=null)try {
                        att.template.FileExpressionResolver.FileExpressionSnapshot.open(packageRoot,compiledFilePlans);
                    } catch(Exception stalePlans) {
                        att.template.FileExpressionResolver.FileExpressionPlanException typed=
                                att.template.FileExpressionResolver.FileExpressionPlanException.find(stalePlans);
                        if(typed!=null) throw typed;
                        throw new IOException("The compiled File-expression snapshot could not be restored",stalePlans);
                    }
                    if(compiledFilePlans!=null) {
                        if(compiledFilePlans.length==0||compiledFilePlans.length>128L*1024L*1024L)
                            throw new IOException("The compiled File-expression snapshot is oversized");
                        ZipEntry plans=new ZipEntry("file-plans.bin");plans.setTime(0L);zip.putNextEntry(plans);
                        zip.write(compiledFilePlans);zip.closeEntry();
                    }
                    Map<String,Object> manifest=new LinkedHashMap<>();
                    manifest.put("schemaVersion",SNAPSHOT_VERSION);manifest.put("packageId",record.packageId);
                    if(compiledFilePlans!=null)
                        manifest.put("compiledFilePlansFormat",
                                att.template.FileExpressionResolver.FileExpressionSnapshot.payloadFormat(compiledFilePlans));
                    RevisionSet revisions=revisionSet(record.revisions);
                    manifest.put("packageSourceRevision",revisions.packageSourceRevision.revision);
                    manifest.put("packageRevision",revisions.packageSourceRevision.revision);manifest.put("configRevision",revisions.configSource.revision);
                    if(revisions.executionRevisionDigest!=null)
                        manifest.put("executionRevisionDigest",revisions.executionRevisionDigest.revision);
                    manifest.put("configurationPath",record.configPath);manifest.put("packageTreeDigest",packageDigest);
                    manifest.put("configTreeDigest",configDigest);manifest.put("logicalPaths",record.logicalPaths);
                    manifest.put("packageLogicalPaths",record.packageLogicalPaths);
                    manifest.put("configLogicalPaths",record.configLogicalPaths);
                    manifest.put("packageExecutableFiles",executablePaths(packageEntries));
                    manifest.put("configExecutableFiles",executablePaths(configEntries));
                    manifest.put("packageExecutableDigest",packageModes);manifest.put("configExecutableDigest",configModes);
                    manifest.put("dependencies",record.dependencies==null?List.of():record.dependencies);
                    manifest.put("compiledFilePlansSha256",compiledFilePlans==null?null:digest(compiledFilePlans));
                    manifest.put("packageSymlinks",packageLinks);manifest.put("configSymlinks",configLinks);
                    byte[] manifestBytes=serializeSnapshotManifest(manifest);
                    ZipEntry manifestEntry=new ZipEntry("manifest.json");manifestEntry.setTime(0L);zip.putNextEntry(manifestEntry);
                    zip.write(manifestBytes);zip.closeEntry();
                    zip.finish();
                    record.packageTreeDigest=packageDigest;record.configTreeDigest=configDigest;
                    record.packageExecutableDigest=packageModes;record.configExecutableDigest=configModes;
                }
                if(Files.size(temporary)>MAX_SNAPSHOT_BYTES)throw new IOException("The immutable source snapshot exceeds the size limit");
                try { Files.setPosixFilePermissions(temporary,EnumSet.of(PosixFilePermission.OWNER_READ,PosixFilePermission.OWNER_WRITE)); }
                catch(UnsupportedOperationException ignored) { }
                try { Files.move(temporary,archive,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING); }
                catch(java.nio.file.AtomicMoveNotSupportedException unsupported) { Files.move(temporary,archive,StandardCopyOption.REPLACE_EXISTING); }
                record.snapshotArchivePath=archive.toString();record.snapshotArchiveSha256=digestFile(archive);
                forceDirectory(snapshotsDirectory);
            } catch(Exception failure) {
                try { Files.deleteIfExists(temporary); }
                catch(IOException cleanup) { failure.addSuppressed(cleanup); }
                if(failure instanceof IOException io)throw io;
                throw new IOException("Unable to capture immutable source bytes",failure);
            }
        } catch(Exception failure) {
            if(failure instanceof IOException io)throw io;
            throw new IOException("Unable to capture immutable source bytes",failure);
        }
    }

    private static Set<String> selectedSnapshotPaths(List<String> paths) throws IOException {
        if(paths==null)throw new StaleSourceException();
        Set<String> selected=new LinkedHashSet<>();
        for(String path:paths)selected.add(safeLogicalPath(path));
        return selected;
    }

    static byte[] serializeSnapshotManifest(Map<String,Object> manifest) throws IOException {
        byte[] bytes=ServerRuntime.JSON.writeValueAsBytes(manifest);
        if(bytes.length>SourceSnapshotLimits.MAX_METADATA_BYTES)
            throw new SnapshotSizeLimitException("ATT-SOURCE-SNAPSHOT-MANIFEST-LIMIT",
                    "The immutable source snapshot manifest exceeds its metadata limit");
        return bytes;
    }

    private static void captureTree(ZipOutputStream zip,Path root,String prefix,List<CapturedEntry> captured,
                                    Map<String,String> symlinks,long[] total,Set<String> selectedPaths) throws IOException {
        if(Files.isSymbolicLink(root)||!Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS))throw new StaleSourceException();
        List<String> entries=new ArrayList<>(selectedPaths);
        Collections.sort(entries);
        for(String relative:entries) {
            Path file=root.resolve(relative).normalize();
            if(!file.startsWith(root))throw new StaleSourceException();
            if(!Files.exists(file,LinkOption.NOFOLLOW_LINKS))throw new MissingSnapshotSourceException(relative);
            if(!Files.isSymbolicLink(file)&&!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))
                throw new IOException("A selected source dependency is not a regular file");
            if(Files.isSymbolicLink(file)) {
                Path target=Files.readSymbolicLink(file);
                if(target.isAbsolute()||!file.getParent().resolve(target).normalize().startsWith(root))throw new StaleSourceException();
                String targetText=target.toString().replace(java.io.File.separatorChar,'/');
                symlinks.put(relative,targetText);captured.add(new CapturedEntry(relative,"L",targetText,false));
                continue;
            }
            ZipEntry entry=new ZipEntry(prefix+"/"+relative);entry.setTime(0L);zip.putNextEntry(entry);
            CapturedFileRead read=streamSelectedFile(file,zip,total,MAX_SNAPSHOT_BYTES,
                    MAX_SNAPSHOT_BYTES,false);
            zip.closeEntry();
            captured.add(new CapturedEntry(relative,"F",read.fingerprint,read.executable));
        }
    }

    private static CapturedFileRead streamSelectedFile(Path file,OutputStream destination,
            long[] total,long maxFileBytes,long maxTotalBytes,boolean verifyFullMode) throws IOException {
        BasicFileAttributes before=Files.readAttributes(file,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        if(before.isSymbolicLink()||!before.isRegularFile()||Files.isSymbolicLink(file))
            throw new IOException("A selected source dependency is not a regular file");
        long declared=before.size();
        if(declared>maxFileBytes||declared>maxTotalBytes-total[0])
            throw new IOException("The immutable source snapshot exceeds the size limit");
        total[0]+=declared;
        boolean executable=Files.isExecutable(file);
        long mode=verifyFullMode?LiveSourceIdentity.modeFingerprint(file):-1L;
        MessageDigest content=sha256();
        long copied=0;
        OpenOption[] options=verifyFullMode?new OpenOption[]{LinkOption.NOFOLLOW_LINKS}:new OpenOption[0];
        try(InputStream input=Files.newInputStream(file,options)) {
            byte[] buffer=new byte[8192];int count;
            while((count=input.read(buffer))>=0) {
                copied+=count;
                if(copied>maxFileBytes||total[0]-declared+copied>maxTotalBytes)
                    throw new IOException("The immutable source snapshot exceeds the size limit");
                content.update(buffer,0,count);
                destination.write(buffer,0,count);
            }
        }
        if(copied!=declared||executable!=Files.isExecutable(file))throw new StaleSourceException();
        if(verifyFullMode) {
            BasicFileAttributes after=Files.readAttributes(file,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            if(after.isSymbolicLink()||!after.isRegularFile()||Files.isSymbolicLink(file)
                    ||after.size()!=before.size()||!after.lastModifiedTime().equals(before.lastModifiedTime())
                    ||before.fileKey()!=null&&after.fileKey()!=null&&!before.fileKey().equals(after.fileKey())
                    ||mode!=LiveSourceIdentity.modeFingerprint(file))
                throw new LiveSourceIdentity.StaleLiveSourceException("Selected source changed while staging");
        }
        total[0]=total[0]-declared+copied;
        return new CapturedFileRead(java.util.HexFormat.of().formatHex(content.digest()),executable,mode);
    }

    private static void copySelectedFilesToStaging(Path sourceRoot,Path destinationRoot,List<String> paths,
                                                   long[] totalBytes,long maxTotalBytes) throws IOException {
        for(String relative:paths) {
            Path source=LiveSourceIdentity.resolveSelectedFile(sourceRoot,relative);
            Path target=destinationRoot.resolve(relative).normalize();
            if(!target.startsWith(destinationRoot)||Files.exists(target,LinkOption.NOFOLLOW_LINKS))
                throw new IOException("The staged source path is unsafe or duplicated");
            createPrivateStagingParents(destinationRoot,target.getParent());
            CapturedFileRead read;
            try(FileChannel output=FileChannel.open(target,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE)) {
                read=streamSelectedFile(source,Channels.newOutputStream(output),totalBytes,
                        LiveSourceIdentity.MAX_FILE_BYTES,maxTotalBytes,true);
                output.force(true);
                LiveSourceIdentity.copyMode(source,target,read.modeFingerprint);
                output.force(true);
            }
        }
    }

    private static void createPrivateStagingParents(Path root,Path parent) throws IOException {
        if(parent==null||!parent.normalize().startsWith(root.normalize()))
            throw new IOException("The staged source parent escapes its private root");
        Path current=root;
        for(Path segment:root.relativize(parent)) {
            current=current.resolve(segment);
            createPrivateStagingDirectory(current);
        }
    }

    private static void createPrivateStagingDirectory(Path path) throws IOException {
        if(Files.exists(path,LinkOption.NOFOLLOW_LINKS)) {
            if(Files.isSymbolicLink(path)||!Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS))
                throw new IOException("The private source staging directory is unsafe");
        } else Files.createDirectory(path,privateStagingDirectoryAttribute());
        verifyPrivateStagingDirectory(path);
    }

    private static FileAttribute<Set<PosixFilePermission>> privateStagingDirectoryAttribute() {
        return PosixFilePermissions.asFileAttribute(EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,PosixFilePermission.OWNER_EXECUTE));
    }

    private static FileAttribute<Set<PosixFilePermission>> privateStagingFileAttribute() {
        return PosixFilePermissions.asFileAttribute(EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE));
    }

    private static void verifyPrivateStagingDirectory(Path path) throws IOException {
        Set<PosixFilePermission> expected=EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,PosixFilePermission.OWNER_EXECUTE);
        try {
            if(!Files.getPosixFilePermissions(path,LinkOption.NOFOLLOW_LINKS).equals(expected))
                throw new IOException("Private source staging permissions could not be enforced");
        } catch(UnsupportedOperationException unsupported) {
            throw new IOException("Private source staging permissions are unavailable",unsupported);
        }
    }

    private static String firstMissing(Set<String> expected, Set<String> captured) {
        for(String path:expected)if(!captured.contains(path))return path;
        return "unknown";
    }

    static final class MissingSnapshotSourceException extends IOException {
        MissingSnapshotSourceException(String logicalPath) {
            super("Selected source dependency is missing: " + logicalPath);
        }
    }

    private static void verifyCapturedTree(Path root,List<CapturedEntry> captured) throws IOException {
        for(CapturedEntry entry:captured) {
            Path file=root.resolve(entry.path).normalize();
            if(!file.startsWith(root))throw new StaleSourceException();
            if("L".equals(entry.type)) {
                if(!Files.isSymbolicLink(file)||!Files.readSymbolicLink(file).toString()
                        .replace(java.io.File.separatorChar,'/').equals(entry.fingerprint))throw new StaleSourceException();
            } else if(Files.isSymbolicLink(file)||!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)
                    ||!entry.fingerprint.equals(digestFile(file))||entry.executable!=Files.isExecutable(file))
                throw new StaleSourceException();
        }
    }

    private static String treeDigest(List<CapturedEntry> entries) {
        MessageDigest digest=sha256();
        for(CapturedEntry entry:entries) {
            digest.update(entry.path.getBytes(StandardCharsets.UTF_8));digest.update((byte)0);
            digest.update(entry.type.getBytes(StandardCharsets.UTF_8));
            digest.update("F".equals(entry.type)?java.util.HexFormat.of().parseHex(entry.fingerprint):entry.fingerprint.getBytes(StandardCharsets.UTF_8));
            digest.update((byte)0xff);
        }
        return java.util.HexFormat.of().formatHex(digest.digest());
    }

    private static List<String> executablePaths(List<CapturedEntry> entries) {
        List<String> paths=new ArrayList<>();
        for(CapturedEntry entry:entries)if("F".equals(entry.type)&&entry.executable)paths.add(entry.path);
        Collections.sort(paths);return List.copyOf(paths);
    }

    private static String executableDigestEntries(List<CapturedEntry> entries) {
        return executableDigestPaths(executablePaths(entries));
    }

    private static String executableDigestTree(Path root) throws IOException {
        List<String> paths=new ArrayList<>();
        Files.walkFileTree(root,new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file,BasicFileAttributes attributes)throws IOException {
                if(attributes.isRegularFile()&&!attributes.isSymbolicLink()&&!Files.isSymbolicLink(file)&&Files.isExecutable(file))
                    paths.add(root.relativize(file).toString().replace(java.io.File.separatorChar,'/'));
                return FileVisitResult.CONTINUE;
            }
        });
        Collections.sort(paths);return executableDigestPaths(paths);
    }

    private static String executableDigestManifest(JsonNode files) {
        if(files==null||!files.isArray())return null;
        List<String> paths=new ArrayList<>();Set<String> seen=new LinkedHashSet<>();
        for(JsonNode value:files) {
            String path=value.isTextual()?value.asText():null;
            if(path==null)return null;
            try { path=safeLogicalPath(path); } catch(IOException invalid) { return null; }
            if(!seen.add(path))return null;paths.add(path);
        }
        List<String> sorted=new ArrayList<>(paths);Collections.sort(sorted);
        if(!sorted.equals(paths))return null;
        return executableDigestPaths(paths);
    }

    private static String executableDigestPaths(List<String> paths) {
        MessageDigest digest=sha256();
        for(String path:paths){digest.update(path.getBytes(StandardCharsets.UTF_8));digest.update((byte)0);}
        return java.util.HexFormat.of().formatHex(digest.digest());
    }

    private static void restoreExecutableFiles(Path root,JsonNode files) throws IOException {
        if(files==null||!files.isArray())throw new StaleSourceException();
        Set<String> seen=new LinkedHashSet<>();
        for(JsonNode value:files) {
            String relative=value.isTextual()?safeLogicalPath(value.asText()):null;
            if(relative==null||!seen.add(relative))throw new StaleSourceException();
            Path target=root.resolve(relative).normalize();
            if(!target.startsWith(root)||Files.isSymbolicLink(target)||!Files.isRegularFile(target,LinkOption.NOFOLLOW_LINKS))
                throw new StaleSourceException();
            try {
                Set<PosixFilePermission> permissions=Files.getPosixFilePermissions(target,LinkOption.NOFOLLOW_LINKS);
                permissions.add(PosixFilePermission.OWNER_EXECUTE);
                Files.setPosixFilePermissions(target,permissions);
            } catch(UnsupportedOperationException unsupported) {
                if(!target.toFile().setExecutable(true,false))throw new StaleSourceException();
            }
            if(!Files.isExecutable(target))throw new StaleSourceException();
        }
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch(Exception unavailable) { throw new IllegalStateException(unavailable); }
    }

    private static String digestFile(Path path) throws IOException {
        MessageDigest digest=sha256();
        try(InputStream input=Files.newInputStream(path)) {
            byte[] buffer=new byte[8192];int count;while((count=input.read(buffer))>=0)digest.update(buffer,0,count);
        }
        return java.util.HexFormat.of().formatHex(digest.digest());
    }

    private void deleteSnapshotFiles(LeaseRecord record) throws IOException {
        if(record==null)return;
        IOException failure=null;
        try { Files.deleteIfExists(snapshotsDirectory.resolve(record.id+".zip")); }
        catch(IOException cleanup) { failure=cleanup; }
        try { deleteTreeStrict(materializedDirectory.resolve(record.id)); }
        catch(IOException cleanup) { if(failure==null)failure=cleanup;else failure.addSuppressed(cleanup); }
        if(failure!=null)throw failure;
    }

    private static void deleteTreeStrict(Path root) throws IOException {
        if(root==null||!Files.exists(root,LinkOption.NOFOLLOW_LINKS))return;
        Files.walkFileTree(root,new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file,BasicFileAttributes attrs)throws IOException { Files.deleteIfExists(file);return FileVisitResult.CONTINUE; }
            @Override public FileVisitResult postVisitDirectory(Path dir,IOException error)throws IOException { if(error!=null)throw error;Files.deleteIfExists(dir);return FileVisitResult.CONTINUE; }
        });
    }

    private static void deleteTree(Path root) {
        if(root==null||!Files.exists(root,LinkOption.NOFOLLOW_LINKS))return;
        try { Files.walkFileTree(root,new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file,BasicFileAttributes attrs)throws IOException { Files.deleteIfExists(file);return FileVisitResult.CONTINUE; }
            @Override public FileVisitResult postVisitDirectory(Path dir,IOException error)throws IOException { if(error!=null)throw error;Files.deleteIfExists(dir);return FileVisitResult.CONTINUE; }
        }); } catch(IOException ignored) { }
    }

    private static String safeLogicalPath(String path) throws IOException {
        if (path == null || path.isBlank() || path.length() > 1024 || path.startsWith("/")
                || path.contains("\\") || path.contains(":") || path.indexOf('\0') >= 0
                || path.chars().anyMatch(Character::isISOControl)) throw new IOException("The logical source path is invalid");
        Path normalized = Path.of(path).normalize();
        if (normalized.isAbsolute() || normalized.startsWith("..") || normalized.toString().isBlank()
                || !normalized.toString().replace('\\', '/').equals(path))
            throw new IOException("The logical source path is invalid");
        return path;
    }

    private void loadLeases() throws IOException {
        try (DirectoryStream<Path> paths = Files.newDirectoryStream(leasesDirectory, "L*.json")) {
            for (Path path : paths) {
                if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                        || Files.size(path) > SourceSnapshotLimits.MAX_METADATA_BYTES) {
                    leaseIndexIncomplete=true;
                    continue;
                }
                try {
                    LeaseRecord record = ServerRuntime.JSON.readValue(path.toFile(), LeaseRecord.class);
                    if (record.id != null && record.id.matches("L[A-F0-9]{32}") && record.owners != null && !record.owners.isEmpty()
                            && record.packageRoot != null && record.configRoot != null && record.revisions != null
                            && path.getFileName().toString().equals(record.id + ".json")) {
                        normalizeLeasePaths(record);
                        leases.put(record.id, record);
                    }
                    else leaseIndexIncomplete=true;
                } catch (Exception invalid) {
                    leaseIndexIncomplete=true;
                    /* Corrupt leases remain unavailable; never resolve them by a mutable source path. */
                }
            }
        }
    }

    private static void normalizeLeasePaths(LeaseRecord record) throws IOException {
        List<String> legacyPaths=record.logicalPaths==null?Collections.<String>emptyList():record.logicalPaths;
        if(record.packageLogicalPaths==null) {
            record.packageLogicalPaths=List.copyOf(legacyPaths);
        }
        if(record.configLogicalPaths==null)
            record.configLogicalPaths=List.copyOf(legacyPaths);
        for(String path:record.packageLogicalPaths)safeLogicalPath(path);
        for(String path:record.configLogicalPaths)safeLogicalPath(path);
        LinkedHashSet<String> allPaths=new LinkedHashSet<>(record.packageLogicalPaths);
        allPaths.addAll(record.configLogicalPaths);
        record.logicalPaths=List.copyOf(allPaths);
    }

    private void loadRetired() throws IOException {
        if (!Files.exists(retiredPath, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isSymbolicLink(retiredPath) || !Files.isRegularFile(retiredPath, LinkOption.NOFOLLOW_LINKS) || Files.size(retiredPath) > 4 * 1024 * 1024)
            throw new IOException("The immutable source retirement index is unsafe");
        JsonNode values = ServerRuntime.JSON.readTree(retiredPath.toFile());
        if (values != null && values.isArray()) for (JsonNode value : values)
            if (value.isTextual() && value.asText().matches("[a-f0-9]{64}")) retired.add(value.asText());
    }

    private void persist(LeaseRecord record) throws IOException {
        byte[] bytes=ServerRuntime.JSON.writeValueAsBytes(record);
        if(bytes.length>SourceSnapshotLimits.MAX_METADATA_BYTES)
            throw new SnapshotSizeLimitException("ATT-SOURCE-LEASE-METADATA-LIMIT",
                    "The immutable source lease metadata exceeds its limit");
        writeAtomic(leasePath(record.id), bytes);
    }

    private Path leasePath(String id) throws IOException {
        if (id == null || !id.matches("L[A-F0-9]{32}")) throw new IOException("Source lease identity is invalid");
        return leasesDirectory.resolve(id + ".json");
    }

    private static RevisionSet revisionSet(Map<String, Object> raw) {
        if (raw == null) throw new IllegalArgumentException("Source revision set is unavailable");
        return new RevisionSet(identity(raw.get("packageRegistration"), RevisionKind.PACKAGE_REGISTRATION),
                identity(raw.get("businessSource"), RevisionKind.BUSINESS_SOURCE),
                identity(raw.get("changeSet"), RevisionKind.CHANGE_SET),
                identity(raw.get("manifest"), RevisionKind.PACKAGE_MANIFEST),
                identity(raw.get("configSource"), RevisionKind.CONFIG_SOURCE),
                identity(raw.get("effectiveConfig"), RevisionKind.EFFECTIVE_CONFIG),
                identity(raw.get("environment"), RevisionKind.ENVIRONMENT),
                identity(raw.get("engineSchema"), RevisionKind.ENGINE_SCHEMA),
                identity(raw.get("scheduleSnapshot"), RevisionKind.SCHEDULE_SNAPSHOT),
                identity(raw.get("packageSourceRevision"), RevisionKind.PACKAGE_SOURCE),
                identity(raw.get("executionRevisionDigest"), RevisionKind.EXECUTION_REVISION));
    }

    private static RevisionIdentity identity(Object raw, RevisionKind expected) {
        if (!(raw instanceof Map<?, ?> value)) return null;
        if (!expected.name().equals(String.valueOf(value.get("kind")))) throw new IllegalArgumentException("Source revision kind is invalid");
        return new RevisionIdentity(expected, text(value.get("scopeId")), text(value.get("qualifier")), text(value.get("revision")));
    }

    private static String text(Object value) { return value instanceof String string ? string : null; }

    private static String revisionKey(RevisionIdentity identity) {
        RevisionKind kind=identity.kind==RevisionKind.BUSINESS_SOURCE?RevisionKind.PACKAGE_SOURCE:identity.kind;
        String value = kind.name() + "\n" + identity.scopeId + "\n"
                + (identity.qualifier == null ? "" : identity.qualifier) + "\n" + identity.revision;
        return digest(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String digest(byte[] bytes) {
        try { return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (Exception unavailable) { throw new IllegalStateException(unavailable); }
    }

    private static void createPrivateDirectory(Path path) throws IOException {
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("The source closure store is unsafe");
        } else Files.createDirectories(path);
        try { Files.setPosixFilePermissions(path, EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)); }
        catch (UnsupportedOperationException ignored) { }
    }

    private static void writeAtomic(Path path, byte[] bytes) throws IOException {
        Path temporary = path.resolveSibling(path.getFileName() + ".tmp-" + UUID.randomUUID().toString().replace("-", ""));
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                channel.write(java.nio.ByteBuffer.wrap(bytes)); channel.force(true);
            }
            try { Files.setPosixFilePermissions(temporary, EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)); }
            catch (UnsupportedOperationException ignored) { }
            try { Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (java.nio.file.AtomicMoveNotSupportedException unsupported) { Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING); }
            forceDirectory(path.getParent());
        } catch (IOException failure) {
            try { Files.deleteIfExists(temporary); }
            catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private static void forceDirectory(Path path) {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) { channel.force(true); }
        catch (Exception ignored) { }
    }
}
