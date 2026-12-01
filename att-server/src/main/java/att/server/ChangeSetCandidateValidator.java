package att.server;

import att.server.api.source.SourceManagementContracts;
import att.server.api.source.SourceManagementContracts.CandidateValidation;
import att.server.api.source.SourceManagementContracts.RevisionIdentity;
import att.server.api.source.SourceManagementContracts.RevisionKind;
import att.server.api.source.SourceManagementContracts.RevisionSet;
import att.server.api.WorkerRequest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.util.EnumSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Materializes a bounded, private whole-candidate tree for the production Engine validators. */
final class ChangeSetCandidateValidator implements ChangeSetPublisher.CandidateValidator, ChangeSetPublisher.SnapshotGenerator {
    private static final long MAX_MATERIALIZED_BYTES = 512L * 1024L * 1024L;
    private final OperationExecutor operationExecutor;
    private final Map<byte[],att.server.api.internal.WorkerInspectionArtifact.Lease> generatedSnapshotLeases =
            Collections.synchronizedMap(new IdentityHashMap<>());

    ChangeSetCandidateValidator(OperationExecutor operationExecutor) {
        this.operationExecutor=java.util.Objects.requireNonNull(operationExecutor);
    }

    @Override public ChangeSetPublisher.ValidationResult validate(ChangeSetPublisher.Candidate candidate) throws Exception {
        if (candidate == null) return ChangeSetPublisher.ValidationResult.rejected("ATT-CHANGESET-VALIDATION-UNAVAILABLE");
        Path workspace = privateDirectory();
        try {
            String candidateFingerprint = fingerprint(candidate);
            RevisionSet revisions = revisions(candidate, candidateFingerprint);
            if (ChangeSetPublisher.PACKAGE_SOURCE.equals(candidate.domain())) {
                Path packageRoot = Files.createDirectory(workspace.resolve("package"));
                Path runtimeRoot = Files.createDirectory(workspace.resolve("runtime"));
                materializeDirectories(candidate.root(), packageRoot);
                materialize(candidate.files(), candidate::read, packageRoot);
                materialize(candidate.centralFiles(), candidate::readCentral, runtimeRoot);
                Path config = runtimeRoot.resolve("config/config.yaml");
                CandidateValidation result;
                try(OperationResponse response=operationExecutor.execute(packageRoot,config,
                        operationRequest("candidate-package",candidate.scopeId(),null,revisions,candidateFingerprint,
                                null,null))) {
                    result=operationResult(response,CandidateValidation.class);
                }
                verifyCandidateValidation(result,ChangeSetPublisher.PACKAGE_SOURCE,
                        candidate.scopeId(),candidateFingerprint,revisions);
                return result.executionEligible ? ChangeSetPublisher.ValidationResult.accepted(candidateFingerprint,result.revisions)
                        : ChangeSetPublisher.ValidationResult.rejected(validationCode(result));
            }
            if (ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG.equals(candidate.domain())) {
                Path runtimeRoot = Files.createDirectory(workspace.resolve("runtime"));
                materialize(candidate.files(), candidate::read, runtimeRoot);
                byte[] baselineBytes = candidate.readBaseCentral("config/config.yaml");
                if (baselineBytes == null) return ChangeSetPublisher.ValidationResult.rejected("ATT-CONFIG-BASELINE-UNAVAILABLE");
                Path baseline = workspace.resolve("baseline/config.yaml");
                Files.createDirectories(baseline.getParent());
                Files.write(baseline, baselineBytes);
                Path config=runtimeRoot.resolve("config/config.yaml");
                CandidateValidation result;
                try(OperationResponse response=operationExecutor.execute(runtimeRoot,config,
                        operationRequest("candidate-central",candidate.scopeId(),null,revisions,candidateFingerprint,
                                baseline,null))) {
                    result=operationResult(response,CandidateValidation.class);
                }
                verifyCandidateValidation(result,ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,
                        candidate.scopeId(),candidateFingerprint,revisions);
                return result.executionEligible ? ChangeSetPublisher.ValidationResult.accepted(candidateFingerprint,result.revisions)
                        : ChangeSetPublisher.ValidationResult.rejected(validationCode(result));
            }
            return ChangeSetPublisher.ValidationResult.rejected("ATT-CHANGESET-DOMAIN-UNSUPPORTED");
        } finally {
            deleteTree(workspace);
        }
    }

    @Override public byte[] generate(ChangeSetPublisher.Candidate candidate, String workbookPath) throws Exception {
        if (candidate == null || !ChangeSetPublisher.PACKAGE_SOURCE.equals(candidate.domain()))
            throw new IllegalArgumentException("Testcase snapshot generation requires a Package candidate");
        Path workspace = privateDirectory();
        boolean workspaceDeleted=false;
        try {
            Path packageRoot = Files.createDirectory(workspace.resolve("package"));
            Path runtimeRoot = Files.createDirectory(workspace.resolve("runtime"));
            materializeDirectories(candidate.root(), packageRoot);
            materialize(candidate.files(), candidate::read, packageRoot);
            materialize(candidate.centralFiles(), candidate::readCentral, runtimeRoot);
            Path config = runtimeRoot.resolve("config/config.yaml");
            Path workbook = packageRoot.resolve(Path.of(workbookPath)).normalize();
            if (!workbook.startsWith(packageRoot)) throw new IOException("Workbook path escapes the candidate Package");
            byte[] snapshot;
            att.server.api.internal.WorkerInspectionArtifact.Lease lease=null;
            try(OperationResponse response=operationExecutor.execute(packageRoot,config,
                    operationRequest("testcase-snapshot",candidate.scopeId(),null,null,null,null,workbookPath))) {
                Map<?,?> metadata=ServerRuntime.JSON.readValue(response.result,Map.class);
                snapshot=response.takePayload();
                if(metadata==null||!"att-source-snapshot/v1".equals(metadata.get("schemaVersion"))
                        ||!workbookPath.equals(metadata.get("workbookPath"))||snapshot==null||snapshot.length==0
                        ||snapshot.length>ChangeSetPublisher.MAX_FILE_BYTES
                        ||!(metadata.get("snapshotBytes") instanceof Number)
                        ||((Number)metadata.get("snapshotBytes")).longValue()!=snapshot.length
                        ||!sha256(snapshot).equals(metadata.get("snapshotSha256")))
                    throw new IOException("Worker testcase snapshot identity is invalid");
                lease=response.takeLease();
            }
            boolean handedOff=false;
            try {
                deleteTree(workspace);
                workspaceDeleted=true;
                if(lease!=null)generatedSnapshotLeases.put(snapshot,lease);
                handedOff=true;
                return snapshot;
            } finally {
                if(!handedOff) {
                    generatedSnapshotLeases.remove(snapshot);
                    if(lease!=null)lease.close();
                }
            }
        } finally {
            if(!workspaceDeleted)deleteTree(workspace);
        }
    }

    @Override public void release(byte[] snapshot) {
        att.server.api.internal.WorkerInspectionArtifact.Lease lease=generatedSnapshotLeases.remove(snapshot);
        if(lease!=null)lease.close();
    }

    private static WorkerRequest operationRequest(String operation,String packageId,String environment,
            RevisionSet revisions,String fingerprint,Path baseline,String workbookPath) {
        WorkerRequest request=new WorkerRequest();
        request.protocolVersion=WorkerRequest.PROTOCOL_V1;
        request.jobId="I"+java.util.UUID.randomUUID().toString().replace("-","");
        request.command="inspect";
        request.inspectionAction="source-operation";
        request.sourceOperation=operation;
        request.registeredPackageId=packageId;
        request.sourceOperationPackageId=packageId;
        request.sourceOperationEnvironment=environment;
        request.sourceOperationRevisions=revisions;
        request.sourceOperationValidationFingerprint=fingerprint;
        request.sourceOperationExpectedSchemaRegistryDigest=revisions==null||revisions.engineSchema==null
                ?null:revisions.engineSchema.revision;
        request.sourceOperationExpectedManifestDigest=revisions==null||revisions.manifest==null
                ?null:revisions.manifest.revision;
        request.sourceOperationExpectedEffectiveFingerprint=revisions==null||revisions.effectiveConfig==null
                ?null:revisions.effectiveConfig.revision;
        request.sourceOperationBaselineConfigPath=baseline==null?null:baseline.toAbsolutePath().normalize().toString();
        request.sourceOperationWorkbookPath=workbookPath;
        return request;
    }

    private static <T> T operationResult(OperationResponse response,Class<T> resultType) throws Exception {
        if(response==null||response.result==null)throw new IOException("Worker source operation returned no result");
        return ServerRuntime.JSON.readValue(response.result,resultType);
    }

    private static void verifyCandidateValidation(CandidateValidation result,String domain,
            String scope,String fingerprint,RevisionSet expected) throws IOException {
        if(result==null||result.domain==null||!domain.equals(result.domain.name())
                ||!scope.equals(result.scopeId)||!fingerprint.equals(result.validationFingerprint)
                ||result.revisions==null||!sameIdentity(expected.changeSet,result.revisions.changeSet)
                ||!sameIdentity(expected.configSource,result.revisions.configSource)
                ||!sameIdentity(expected.engineSchema,result.revisions.engineSchema)
                ||!sameIdentity(expected.packageSourceRevision,result.revisions.packageSourceRevision))
            throw new IOException("Worker candidate validation returned an inconsistent source identity");
    }

    private static boolean sameIdentity(RevisionIdentity expected,RevisionIdentity actual) {
        return expected==null?actual==null:actual!=null&&expected.kind==actual.kind
                &&java.util.Objects.equals(expected.scopeId,actual.scopeId)
                &&java.util.Objects.equals(expected.qualifier,actual.qualifier)
                &&java.util.Objects.equals(expected.revision,actual.revision);
    }

    private static String sha256(byte[] bytes) throws IOException {
        try {
            byte[] hash=MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder value=new StringBuilder(hash.length*2);
            for(byte item:hash)value.append(String.format(java.util.Locale.ROOT,"%02x",item&0xff));
            return value.toString();
        } catch(Exception unavailable) { throw new IOException("SHA-256 is unavailable",unavailable); }
    }

    private static String validationCode(CandidateValidation result) {
        for (SourceManagementContracts.ValidationDiagnostic diagnostic : result.diagnostics)
            if (diagnostic.severity == SourceManagementContracts.Severity.ERROR) return diagnostic.code;
        return result.state == SourceManagementContracts.ValidationState.INCOMPLETE
                ? "ATT-SOURCE-VALIDATION-INCOMPLETE" : "ATT-SOURCE-CANDIDATE-INVALID";
    }

    private static RevisionSet revisions(ChangeSetPublisher.Candidate candidate, String fingerprint) throws Exception {
        RevisionIdentity registration = candidate.registryRevision() == null ? null
                : RevisionIdentity.of(RevisionKind.PACKAGE_REGISTRATION, "package-registry", candidate.registryRevision());
        RevisionIdentity changeSet = RevisionIdentity.of(RevisionKind.CHANGE_SET, candidate.scopeId(), fingerprint);
        RevisionIdentity config = candidate.configRevision() == null ? null
                : RevisionIdentity.of(RevisionKind.CONFIG_SOURCE, "central-runtime-config", candidate.configRevision());
        RevisionIdentity schema = candidate.schemaRevision() == null ? null
                : RevisionIdentity.of(RevisionKind.ENGINE_SCHEMA, "installed-engine", candidate.schemaRevision());
        RevisionIdentity packageSource = candidate.packageSourceRevision() == null ? null
                : RevisionIdentity.of(RevisionKind.PACKAGE_SOURCE, candidate.scopeId(), candidate.packageSourceRevision());
        return new RevisionSet(registration, null, changeSet, null, config, null, null, schema, null,
                packageSource, null);
    }

    private static String fingerprint(ChangeSetPublisher.Candidate candidate) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update(candidate.domain().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        digest.update((byte) 0);
        digest.update(candidate.scopeId().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        digest.update((byte) 0);
        Set<String> paths = new TreeSet<String>();
        paths.addAll(candidate.files());
        if (ChangeSetPublisher.PACKAGE_SOURCE.equals(candidate.domain())) {
            for (String path : candidate.centralFiles()) paths.add("central/" + path);
        }
        for (String path : paths) {
            boolean central = path.startsWith("central/");
            String logical = central ? path.substring("central/".length()) : path;
            byte[] bytes = central ? candidate.readCentral(logical) : candidate.read(logical);
            if (bytes == null) continue;
            digest.update(path.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(bytes);
            digest.update((byte) 0);
        }
        return hex(digest.digest());
    }

    private static void materialize(Set<String> logicalPaths, Reader reader, Path root) throws Exception {
        long total = 0L;
        if (logicalPaths.size() > ChangeSetPublisher.MAX_REVISION_FILES)
            throw new IOException("Candidate file count exceeds the validation limit");
        for (String logical : new TreeSet<String>(logicalPaths)) {
            Path relative = Path.of(logical).normalize();
            if (relative.isAbsolute() || relative.getNameCount() == 0 || relative.startsWith("..")
                    || !relative.toString().replace('\\', '/').equals(logical))
                throw new IOException("Candidate contains a non-canonical logical path");
            byte[] bytes = reader.read(logical);
            if (bytes == null) throw new IOException("Candidate source closure is incomplete");
            if (bytes.length > ChangeSetPublisher.MAX_REVISION_FILE_BYTES)
                throw new IOException("Candidate file exceeds the validation limit");
            total = Math.addExact(total, bytes.length);
            if (total > MAX_MATERIALIZED_BYTES) throw new IOException("Candidate closure exceeds the validation limit");
            Path target = root.resolve(relative).normalize();
            if (!target.startsWith(root)) throw new IOException("Candidate path escapes its validation root");
            Files.createDirectories(target.getParent());
            Files.write(target, bytes);
        }
    }

    /** Preserve empty Package directories: the immutable candidate overlays files, not directory entries. */
    private static void materializeDirectories(Path source, Path destination) throws IOException {
        Path canonical=source.toRealPath();
        final int[] entries={0};
        Files.walkFileTree(canonical,new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path directory,BasicFileAttributes attributes) throws IOException {
                if(attributes.isSymbolicLink()||Files.isSymbolicLink(directory))
                    throw new IOException("Candidate Package contains an unsafe directory link");
                if(++entries[0]>ChangeSetPublisher.MAX_REVISION_FILES*3)
                    throw new IOException("Candidate Package exceeds the validation directory limit");
                Path target=destination.resolve(canonical.relativize(directory)).normalize();
                if(!target.startsWith(destination))throw new IOException("Candidate Package directory escapes its validation root");
                Files.createDirectories(target);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file,BasicFileAttributes attributes) throws IOException {
                if(attributes.isSymbolicLink()||Files.isSymbolicLink(file))
                    throw new IOException("Candidate Package contains an unsafe file link");
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFileFailed(Path file,IOException failure) throws IOException {throw failure;}
        });
    }

    private static Path privateDirectory() throws IOException {
        Path directory = Files.createTempDirectory("att-source-candidate-");
        try { Files.setPosixFilePermissions(directory, EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)); }
        catch (UnsupportedOperationException ignored) { }
        return directory;
    }

    private static void deleteTree(Path root) throws IOException {
        if (root == null || !Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.deleteIfExists(file); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
                if (failure != null) throw failure;
                Files.deleteIfExists(directory); return FileVisitResult.CONTINUE;
            }
        });
    }

    private static String hex(byte[] value) {
        StringBuilder result = new StringBuilder(value.length * 2);
        for (byte item : value) result.append(String.format("%02x", item & 255));
        return result.toString();
    }

    @FunctionalInterface interface OperationExecutor {
        OperationResponse execute(Path packageRoot,Path configFile,WorkerRequest request) throws Exception;
    }

    static final class OperationResponse implements AutoCloseable {
        final byte[] result;
        private byte[] payload;
        private att.server.api.internal.WorkerInspectionArtifact.Lease transferLease;
        OperationResponse(byte[] result,byte[] payload,
                att.server.api.internal.WorkerInspectionArtifact.Lease transferLease) {
            this.result=result;
            this.payload=payload;
            this.transferLease=transferLease;
        }
        OperationResponse(byte[] result,byte[] payload) { this(result,payload,null); }
        byte[] takePayload() { byte[] value=payload;payload=null;return value; }
        att.server.api.internal.WorkerInspectionArtifact.Lease takeLease() {
            att.server.api.internal.WorkerInspectionArtifact.Lease value=transferLease;transferLease=null;return value;
        }
        @Override public void close() {
            payload=null;
            if(transferLease!=null)transferLease.close();
            transferLease=null;
        }
    }

    @FunctionalInterface private interface Reader { byte[] read(String logicalPath) throws IOException; }
}
