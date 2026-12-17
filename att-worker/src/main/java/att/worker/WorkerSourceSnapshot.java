package att.worker;

import att.server.api.WorkerRequest;
import att.server.api.source.SourceSnapshotLimits;
import att.template.FileExpressionResolver;
import att.exec.JobSourceInventory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.FileSystems;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Verifies an acceptance-time archive and opens the Server-materialized source tree. */
final class WorkerSourceSnapshot implements AutoCloseable {
    static final String VERSION = "att-worker-source-snapshot/v2";
    private static final long MAX_ARCHIVE_BYTES = 512L * 1024L * 1024L;
    private static final long MAX_MANIFEST_BYTES = SourceSnapshotLimits.MAX_METADATA_BYTES;
    private static final ObjectMapper JSON = new ObjectMapper();

    final Path directory;
    final Path packageRoot;
    final Path configRoot;
    final Path configPath;
    final String packageId;
    final JsonNode manifest;
    private final String executionTreeFingerprint;
    private final AutoCloseable planRegistration;
    private final boolean managed;
    private final boolean jobOwned;
    private final String approvedSourceDigest;
    private final String managedPlansDigest;
    private volatile WatchService mutationWatcher;
    private volatile Thread mutationMonitor;
    private volatile Thread guardedExecutionThread;
    private volatile boolean changedDuringExecution;
    private volatile boolean closed;

    WorkerSourceSnapshot(Path directory, Path packageRoot, Path configRoot, Path configPath,
                                 String packageId, JsonNode manifest,String executionTreeFingerprint,
                                 AutoCloseable planRegistration, boolean managed,
                                 String approvedSourceDigest,
                                 String managedPlansDigest) {
        this(directory,packageRoot,configRoot,configPath,packageId,manifest,executionTreeFingerprint,
                planRegistration,managed,approvedSourceDigest,managedPlansDigest,false);
    }

    WorkerSourceSnapshot(Path directory, Path packageRoot, Path configRoot, Path configPath,
                                 String packageId, JsonNode manifest,String executionTreeFingerprint,
                                 AutoCloseable planRegistration, boolean managed,
                                 String approvedSourceDigest,
                                 String managedPlansDigest, boolean jobOwned) {
        this.directory=directory;this.packageRoot=packageRoot;this.configRoot=configRoot;
        this.configPath=configPath;this.packageId=packageId;this.manifest=manifest;
        this.executionTreeFingerprint=executionTreeFingerprint;this.planRegistration=planRegistration;
        this.managed=managed;this.jobOwned=jobOwned;this.approvedSourceDigest=approvedSourceDigest;
        this.managedPlansDigest=managedPlansDigest;
    }

    static WorkerSourceSnapshot stage(WorkerRequest request) throws IOException {
        if (WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL.equals(request.protocolVersion))
            return stageJobOwned(request);
        if (request.managedSourceHandle != null || request.managedSourceDigest != null
                || request.managedFilePlansSha256 != null)
            return stageManaged(request);
        boolean any=request.sourceSnapshotArchivePath!=null||request.sourceSnapshotArchiveSha256!=null
                ||request.sourceSnapshotConfigPath!=null||request.sourceSnapshotDirectory!=null;
        if(!any)return null;
        if(request.sourceSnapshotArchivePath==null||request.sourceSnapshotArchiveSha256==null
                ||request.sourceSnapshotDirectory==null||request.sourceSnapshotConfigPath==null
                ||!request.sourceSnapshotArchiveSha256.matches("[a-f0-9]{64}"))
            throw new IOException("The accepted source snapshot request is incomplete");
        Path archive=Paths.get(request.sourceSnapshotArchivePath).toAbsolutePath().normalize();
        if(Files.isSymbolicLink(archive)||!Files.isRegularFile(archive,LinkOption.NOFOLLOW_LINKS)
                ||Files.size(archive)>MAX_ARCHIVE_BYTES)throw new IOException("The accepted source snapshot archive is unavailable");
        archive=archive.toRealPath();
        Path directory=Paths.get(request.sourceSnapshotDirectory).toAbsolutePath().normalize();
        if(Files.isSymbolicLink(directory)||!Files.isDirectory(directory,LinkOption.NOFOLLOW_LINKS))
            throw new IOException("The accepted source snapshot directory is unavailable");
        directory=directory.toRealPath();
        Path packageRoot=directory.resolve("package"),configRoot=directory.resolve("config");
        if(Files.isSymbolicLink(packageRoot)||Files.isSymbolicLink(configRoot)
                ||!Files.isDirectory(packageRoot,LinkOption.NOFOLLOW_LINKS)
                ||!Files.isDirectory(configRoot,LinkOption.NOFOLLOW_LINKS))
            throw new IOException("The accepted source snapshot trees are unavailable");
        AutoCloseable planRegistration=null;
        try {
            if(!request.sourceSnapshotArchiveSha256.equals(digestFile(archive)))
                throw new IOException("The accepted source snapshot archive failed its integrity check");
            JsonNode manifest;String packageId;
            try(ZipFile zip=new ZipFile(archive.toFile())) {
                manifest=readManifest(zip);
                packageId=manifest.path("packageId").asText(null);
                if(packageId==null||!packageId.equals(request.registeredPackageId))
                    throw new IOException("The accepted source snapshot belongs to a different Package");
                String acceptedExecutionRevision=manifest.path("executionRevisionDigest").asText(null);
                if(acceptedExecutionRevision!=null
                        &&(request.expectedExecutionRevisionDigest==null
                        ||!acceptedExecutionRevision.equals(request.expectedExecutionRevisionDigest)))
                    throw new IOException("The accepted source snapshot execution revision does not match the Worker request");
                if(!request.sourceSnapshotConfigPath.equals(manifest.path("configurationPath").asText(null)))
                    throw new IOException("The accepted source snapshot Config path does not match the request");
            }
            if(!manifest.path("packageTreeDigest").asText("").equals(treeDigest(packageRoot))
                    ||!manifest.path("configTreeDigest").asText("").equals(treeDigest(configRoot))
                    ||!manifest.path("packageExecutableDigest").asText("").equals(executableDigestTree(packageRoot))
                    ||!manifest.path("configExecutableDigest").asText("").equals(executableDigestTree(configRoot)))
                throw new IOException("The accepted source snapshot tree failed its integrity check");
            String relative=safeLogicalPath(request.sourceSnapshotConfigPath);
            Path configPath=configRoot.resolve(relative).normalize();
            if(!configPath.startsWith(configRoot)||Files.isSymbolicLink(configPath)
                    ||!Files.isRegularFile(configPath,LinkOption.NOFOLLOW_LINKS))
                throw new IOException("The accepted Worker Config file is unavailable in the source snapshot");
            verifyDependencies(packageRoot,configRoot,manifest.path("dependencies"));
            byte[] compiledPlans;
            try(ZipFile zip=new ZipFile(archive.toFile())) { compiledPlans=readCompiledFilePlans(zip,manifest); }
            FileExpressionResolver.FileExpressionSnapshot restoredPlans=
                    FileExpressionResolver.FileExpressionSnapshot.open(packageRoot,compiledPlans);
            planRegistration=FileExpressionResolver.registerApprovedSnapshot(packageRoot,restoredPlans);
            String executionTreeFingerprint=executionTreeFingerprint(directory);
            return new WorkerSourceSnapshot(directory,packageRoot,configRoot,configPath,packageId,manifest,
                    executionTreeFingerprint,planRegistration,false,
                    null,null);
        } catch(Exception failure) {
            if(planRegistration!=null)try{planRegistration.close();}catch(Exception cleanup){failure.addSuppressed(cleanup);}
            if(failure instanceof IOException)throw (IOException)failure;
            throw new IOException("Unable to open the accepted source snapshot",failure);
        }
    }

    /** Opens and verifies the complete source tree owned by the current Job. */
    private static WorkerSourceSnapshot stageJobOwned(WorkerRequest request) throws IOException {
        if (request.sourceSnapshotArchivePath != null || request.sourceSnapshotArchiveSha256 != null
                || request.managedSourceHandle != null || request.managedSourceDigest != null
                || request.managedFilePlansSha256 != null
                || request.sourceSnapshotDirectory == null || request.sourceSnapshotConfigPath == null
                || request.expectedExecutionRevisionDigest == null
                || !request.expectedExecutionRevisionDigest.matches("[a-f0-9]{64}")
                || request.registeredPackageId == null || request.registeredPackageId.trim().isEmpty()
                || request.outputDirectory == null || request.jobId == null || request.jobId.trim().isEmpty())
            throw new IOException("The Job-owned source request is incomplete");

        Path suppliedDirectory = Paths.get(request.sourceSnapshotDirectory).toAbsolutePath().normalize();
        if (Files.isSymbolicLink(suppliedDirectory)
                || !Files.isDirectory(suppliedDirectory, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("The Job-owned source tree is unavailable");
        Path directory = suppliedDirectory.toRealPath();
        Path suppliedOutput = Paths.get(request.outputDirectory).toAbsolutePath().normalize();
        if (Files.isSymbolicLink(suppliedOutput)
                || !Files.isDirectory(suppliedOutput, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("The Job-owned source output directory is unavailable");
        Path output = suppliedOutput.toRealPath();
        Path jobDirectory = directory.getParent();
        if (jobDirectory == null || !"source".equals(directory.getFileName().toString())
                || !request.jobId.equals(jobDirectory.getFileName().toString())
                || !"output".equals(output.getFileName().toString())
                || !output.getParent().equals(jobDirectory)
                || Files.isSymbolicLink(jobDirectory)
                || !Files.isDirectory(jobDirectory, LinkOption.NOFOLLOW_LINKS)
                || !jobDirectory.toRealPath().equals(jobDirectory))
            throw new IOException("The source and output trees are not owned by the same Job");

        Path packageRoot = directory.resolve("package");
        Path configRoot = directory.resolve("config");
        if (Files.isSymbolicLink(packageRoot) || Files.isSymbolicLink(configRoot)
                || !Files.isDirectory(packageRoot, LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(configRoot, LinkOption.NOFOLLOW_LINKS)
                || !packageRoot.toRealPath().equals(packageRoot)
                || !configRoot.toRealPath().equals(configRoot))
            throw new IOException("The Job-owned source namespaces are unavailable");

        String configRelativePath = safeLogicalPath(request.sourceSnapshotConfigPath);
        Path configPath = configRoot.resolve(configRelativePath).normalize();
        if (!configPath.startsWith(configRoot) || Files.isSymbolicLink(configPath)
                || !Files.isRegularFile(configPath, LinkOption.NOFOLLOW_LINKS)
                || !configPath.toRealPath().equals(configPath))
            throw new IOException("The Job-owned Worker Config file is unavailable");

        try {
            String actualDigest = jobSourceDigest(packageRoot, configRoot);
            if (!request.expectedExecutionRevisionDigest.equals(actualDigest))
                throw new IOException("The Job-owned source tree failed its identity check");
            JsonNode manifest = JSON.createObjectNode().put("packageId", request.registeredPackageId)
                    .put("sourceInventoryDigest", actualDigest);
            return new WorkerSourceSnapshot(directory, packageRoot, configRoot, configPath,
                    request.registeredPackageId, manifest, executionTreeFingerprint(directory),
                    null, false, actualDigest, null, true);
        } catch (IOException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw new IOException("The Job-owned source tree could not be verified", failure);
        }
    }

    static String jobSourceDigest(Path packageRoot, Path configRoot) throws IOException {
        List<JobSourceInventory.Root> roots = new ArrayList<JobSourceInventory.Root>();
        roots.add(new JobSourceInventory.Root("package", packageRoot, Collections.<Path>emptyList()));
        roots.add(new JobSourceInventory.Root("config", configRoot, Collections.<Path>emptyList()));
        return JobSourceInventory.inspect(roots).digest();
    }

    /** Opens the exact durably owned tree selected by the Server; it never copies or extracts source. */
    private static WorkerSourceSnapshot stageManaged(WorkerRequest request) throws IOException {
        if (request.managedSourceHandle == null || !request.managedSourceHandle.matches("M[a-f0-9]{32}")
                || request.managedSourceDigest == null || !request.managedSourceDigest.matches("[a-f0-9]{64}")
                || request.managedFilePlansSha256 == null || !request.managedFilePlansSha256.matches("[a-f0-9]{64}"))
            throw new IOException("The managed Worker source request is incomplete");
        if (request.expectedExecutionRevisionDigest == null
                || !request.expectedExecutionRevisionDigest.matches("[a-f0-9]{64}"))
            throw new IOException("Managed source execution requires an approved execution revision");
        if (request.packageRoot == null || request.config == null)
            throw new IOException("The managed Worker Package and Config paths are unavailable");
        Path suppliedPackage=Paths.get(request.packageRoot).toAbsolutePath().normalize();
        if (!"package".equals(String.valueOf(suppliedPackage.getFileName())))
            throw new IOException("The Worker Package root is not the owned managed Package directory");
        Path directory=suppliedPackage.getParent();
        if (directory == null || !request.managedSourceHandle.equals(String.valueOf(directory.getFileName())))
            throw new IOException("The Worker source path does not match its managed source handle");
        directory=directory.toRealPath();
        if (Files.isSymbolicLink(directory)||!Files.isDirectory(directory,LinkOption.NOFOLLOW_LINKS))
            throw new IOException("The owned managed-source tree is unavailable");
        Path packageRoot=directory.resolve("package"),configRoot=directory.resolve("config");
        if (Files.isSymbolicLink(packageRoot)||Files.isSymbolicLink(configRoot)
                ||!Files.isDirectory(packageRoot,LinkOption.NOFOLLOW_LINKS)
                ||!Files.isDirectory(configRoot,LinkOption.NOFOLLOW_LINKS))
            throw new IOException("The owned managed Package or Config tree is unavailable");
        if (!suppliedPackage.toRealPath().equals(packageRoot.toRealPath()))
            throw new IOException("The Worker Package root does not match the owned managed tree");
        Path plans=directory.resolve("file-plans.bin");
        if (Files.isSymbolicLink(plans)||!Files.isRegularFile(plans,LinkOption.NOFOLLOW_LINKS)
                ||Files.size(plans)<=0||Files.size(plans)>128L*1024L*1024L)
            throw new IOException("The approved File-expression plans are unavailable");
        List<String> names=new ArrayList<String>();
        try (java.util.stream.Stream<Path> children=Files.list(directory)) {
            children.limit(4).forEach(path->names.add(path.getFileName().toString()));
        }
        Collections.sort(names);
        if (!java.util.Arrays.asList("config","file-plans.bin","package").equals(names))
            throw new IOException("The owned managed-source tree contains an unexpected entry");
        byte[] compiledPlans;
        try(InputStream input=Files.newInputStream(plans,LinkOption.NOFOLLOW_LINKS)) {
            compiledPlans=readBounded(input,128L*1024L*1024L);
        }
        String plansDigest=digest(compiledPlans);
        if (!request.managedFilePlansSha256.equals(plansDigest))
            throw new IOException("The approved File-expression plans failed their integrity check");
        String packageId=request.registeredPackageId;
        if (packageId==null||packageId.trim().isEmpty())
            throw new IOException("The managed Worker source has no trusted Package identity");
        Path configPath=request.config==null?null:Paths.get(request.config).toAbsolutePath().normalize();
        if (configPath==null||!configPath.startsWith(configRoot.toAbsolutePath().normalize())
                ||Files.isSymbolicLink(configPath)||!Files.isRegularFile(configPath,LinkOption.NOFOLLOW_LINKS))
            throw new IOException("The Worker Config file is unavailable in the managed tree");
        Path outputDirectory=request.outputDirectory==null?null:Paths.get(request.outputDirectory).toAbsolutePath().normalize();
        if (outputDirectory==null||Files.isSymbolicLink(outputDirectory)
                ||!Files.isDirectory(outputDirectory,LinkOption.NOFOLLOW_LINKS)
                ||overlaps(directory.toRealPath(),outputDirectory.toRealPath()))
            throw new IOException("The Worker output directory is unavailable or overlaps its owned source tree");
        att.exec.ManagedSourceDigest.verify(packageId,packageRoot,configRoot,configPath,request.managedSourceDigest);
        AutoCloseable planRegistration=null;
        try {
            FileExpressionResolver.FileExpressionSnapshot restored=
                    FileExpressionResolver.FileExpressionSnapshot.open(packageRoot,compiledPlans);
            planRegistration=FileExpressionResolver.registerApprovedSnapshot(packageRoot,restored);
            JsonNode manifest=JSON.createObjectNode().put("packageId",packageId);
            String executionFingerprint=executionTreeFingerprint(directory);
            return new WorkerSourceSnapshot(directory,packageRoot,configRoot,configPath,packageId,manifest,
                    executionFingerprint,planRegistration,true,request.managedSourceDigest,plansDigest);
        } catch (Exception failure) {
            if (planRegistration!=null) try { planRegistration.close(); }
            catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            if (failure instanceof IOException) throw (IOException) failure;
            throw new IOException("Unable to open the mounted managed source",failure);
        }
    }

    private static JsonNode readManifest(ZipFile zip) throws IOException {
        ZipEntry entry=zip.getEntry("manifest.json");
        if(entry==null||entry.isDirectory()||entry.getSize()<0||entry.getSize()>MAX_MANIFEST_BYTES)
            throw new IOException("The accepted source snapshot manifest is unavailable");
        try(InputStream input=zip.getInputStream(entry)) {
            byte[] bytes=readBounded(input,MAX_MANIFEST_BYTES);
            JsonNode manifest=JSON.readTree(bytes);
            if(manifest==null||!VERSION.equals(manifest.path("schemaVersion").asText())
                    ||!manifest.path("packageTreeDigest").asText("").matches("[a-f0-9]{64}")
                    ||!manifest.path("configTreeDigest").asText("").matches("[a-f0-9]{64}")
                    ||!manifest.path("packageExecutableDigest").asText("").matches("[a-f0-9]{64}")
                    ||!manifest.path("configExecutableDigest").asText("").matches("[a-f0-9]{64}")
                    ||(manifest.hasNonNull("executionRevisionDigest")
                    &&!manifest.path("executionRevisionDigest").asText("").matches("[a-f0-9]{64}"))
                    ||!manifest.path("packageExecutableDigest").asText().equals(executableDigestManifest(manifest.path("packageExecutableFiles")))
                    ||!manifest.path("configExecutableDigest").asText().equals(executableDigestManifest(manifest.path("configExecutableFiles"))))
                throw new IOException("The accepted source snapshot manifest is invalid");
            return manifest;
        }
    }

    private static void verifyDependencies(Path packageRoot,Path configRoot,JsonNode dependencies) throws IOException {
        if(dependencies==null||!dependencies.isArray())throw new IOException("The accepted source dependency closure is unavailable");
        for(JsonNode dependency:dependencies) {
            String path=dependency.path("canonicalPath").asText(null);
            String fingerprint=dependency.path("sourceFingerprint").asText(null);
            if(path==null||fingerprint==null)continue;
            String relative=safeLogicalPath(path);Path packageFile=packageRoot.resolve(relative).normalize();
            Path configFile=configRoot.resolve(relative).normalize();
            boolean matched=false;
            if(packageFile.startsWith(packageRoot)&&Files.isRegularFile(packageFile,LinkOption.NOFOLLOW_LINKS)
                    &&!Files.isSymbolicLink(packageFile))matched=fingerprint.equals(digestFile(packageFile));
            if(!matched&&configFile.startsWith(configRoot)&&Files.isRegularFile(configFile,LinkOption.NOFOLLOW_LINKS)
                    &&!Files.isSymbolicLink(configFile))matched=fingerprint.equals(digestFile(configFile));
            if(!matched)throw new IOException("An approved source dependency is unavailable or changed");
        }
    }

    private static byte[] readCompiledFilePlans(ZipFile zip,JsonNode manifest) throws IOException {
        ZipEntry entry=zip.getEntry("file-plans.bin");
        String expected=manifest.path("compiledFilePlansSha256").asText(null);
        if(entry==null||entry.isDirectory()||entry.getSize()<=0||entry.getSize()>128L*1024L*1024L
                ||expected==null||!expected.matches("[a-f0-9]{64}"))
            throw FileExpressionResolver.FileExpressionPlanException.io("ATT-FILE-PLAN-MISSING",null,null,null,
                    "FILE_PLAN_OPEN","The accepted compiled File-expression plans are unavailable");
        String declaredFormat=manifest.path("compiledFilePlansFormat").asText(null);
        if(declaredFormat!=null
                &&!FileExpressionResolver.APPROVED_REFS_FORMAT.equals(declaredFormat)
                &&!FileExpressionResolver.LEGACY_AST_FORMAT.equals(declaredFormat))
            throw FileExpressionResolver.FileExpressionPlanException.io("ATT-FILE-PLAN-METADATA-INVALID",null,null,null,
                    "FILE_PLAN_OPEN","Unsupported compiled File-expression plans format: "+declaredFormat);
        try(InputStream input=zip.getInputStream(entry)) {
            byte[] bytes=readBounded(input,128L*1024L*1024L);
            if(!expected.equals(digest(bytes)))
                throw FileExpressionResolver.FileExpressionPlanException.io("ATT-FILE-PLAN-SOURCE-INTEGRITY",null,null,null,
                        "FILE_PLAN_OPEN","The accepted compiled File-expression plans failed their integrity check");
            String actualFormat=FileExpressionResolver.FileExpressionSnapshot.payloadFormat(bytes);
            if(FileExpressionResolver.UNKNOWN_PAYLOAD_FORMAT.equals(actualFormat))
                throw FileExpressionResolver.FileExpressionPlanException.io("ATT-FILE-PLAN-METADATA-INVALID",null,null,null,
                        "FILE_PLAN_OPEN","Unsupported compiled File-expression payload format");
            if(declaredFormat!=null&&!declaredFormat.equals(actualFormat))
                throw FileExpressionResolver.FileExpressionPlanException.io("ATT-FILE-PLAN-METADATA-INVALID",null,null,null,
                        "FILE_PLAN_OPEN","compiledFilePlansFormat does not match file-plans.bin payload");
            return bytes;
        }
    }

    private static String treeDigest(Path root) throws IOException {
        final java.util.List<Path> entries=new ArrayList<Path>();
        Files.walkFileTree(root,new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file,BasicFileAttributes attributes)throws IOException {
                if(attributes.isSymbolicLink()||Files.isSymbolicLink(file)||attributes.isRegularFile()) {entries.add(file);return FileVisitResult.CONTINUE;}
                throw new IOException("The source snapshot contains an unsupported entry");
            }
        });
        Collections.sort(entries,new Comparator<Path>() {
            @Override public int compare(Path left,Path right) {
                return root.relativize(left).toString().replace(java.io.File.separatorChar,'/')
                        .compareTo(root.relativize(right).toString().replace(java.io.File.separatorChar,'/'));
            }
        });
        MessageDigest digest=sha256();
        for(Path entry:entries) {
            String relative=root.relativize(entry).toString().replace(java.io.File.separatorChar,'/');
            digest.update(relative.getBytes(StandardCharsets.UTF_8));digest.update((byte)0);
            if(Files.isSymbolicLink(entry)) {
                Path target=Files.readSymbolicLink(entry);
                if(target.isAbsolute()||!entry.getParent().resolve(target).normalize().startsWith(root))throw new IOException("The source snapshot contains an external symbolic link");
                digest.update((byte)'L');digest.update(target.toString().getBytes(StandardCharsets.UTF_8));
            } else {
                digest.update((byte)'F');digest.update(hexBytes(digestFile(entry)));
            }
            digest.update((byte)0xff);
        }
        return hex(digest.digest());
    }

    void verifyUnchanged() throws IOException {
        if(managed) {
            att.exec.ManagedSourceDigest.verify(packageId,packageRoot,configRoot,configPath,approvedSourceDigest);
            Path plans=directory.resolve("file-plans.bin");
            if(changedDuringExecution||!Files.isRegularFile(plans,LinkOption.NOFOLLOW_LINKS)
                    ||Files.size(plans)>128L*1024L*1024L
                    ||!managedPlansDigest.equals(digestFile(plans))
                    ||!executionTreeFingerprint.equals(executionTreeFingerprint(directory)))
                throw sourceChanged();
            return;
        }
        if(jobOwned) {
            if(changedDuringExecution
                    ||!approvedSourceDigest.equals(jobSourceDigest(packageRoot,configRoot))
                    ||!executionTreeFingerprint.equals(executionTreeFingerprint(directory)))
                throw sourceChanged();
            return;
        }
        if(changedDuringExecution
                ||!manifest.path("packageTreeDigest").asText().equals(treeDigest(packageRoot))
                ||!manifest.path("configTreeDigest").asText().equals(treeDigest(configRoot))
                ||!manifest.path("packageExecutableDigest").asText().equals(executableDigestTree(packageRoot))
                ||!manifest.path("configExecutableDigest").asText().equals(executableDigestTree(configRoot))
                ||!executionTreeFingerprint.equals(executionTreeFingerprint(directory)))
            throw sourceChanged();
    }

    /** Returns true when the verified archive carries the canonical accepted execution identity. */
    boolean verifyExecutionRevision(String expected) throws IOException {
        if(managed) {
            if(expected==null||!expected.matches("[a-f0-9]{64}")||approvedSourceDigest==null
                    ||!java.security.MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                            approvedSourceDigest.getBytes(StandardCharsets.US_ASCII)))
                throw new IOException("The managed Worker source digest does not match the approved execution identity");
            return true;
        }
        if(jobOwned) {
            if(expected==null||!expected.matches("[a-f0-9]{64}")||approvedSourceDigest==null
                    ||!java.security.MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                            approvedSourceDigest.getBytes(StandardCharsets.US_ASCII)))
                throw new IOException("The Job-owned Worker source digest does not match the approved execution identity");
            return true;
        }
        String accepted=manifest.path("executionRevisionDigest").asText(null);
        if(accepted==null)return false; // Older v1 archives are checked from their restored tree.
        if(expected==null||!expected.matches("[a-f0-9]{64}")||!accepted.equals(expected))
            throw new IOException("The accepted source snapshot execution revision does not match the Worker request");
        return true;
    }

    /** Watch the private source trees for the entire execution and interrupt active external Tools on change. */
    void guardExecution(Thread executionThread) throws IOException {
        if(executionThread==null)throw new IllegalArgumentException("Worker execution thread is required");
        WatchService watcher=FileSystems.getDefault().newWatchService();
        try {
            if(managed||jobOwned)registerDirectories(directory,watcher);
            else {
                registerDirectories(packageRoot,watcher);
                registerDirectories(configRoot,watcher);
            }
        } catch(IOException|RuntimeException failure) {
            try { watcher.close(); } catch(IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
        guardedExecutionThread=executionThread;
        mutationWatcher=watcher;
        Thread monitor=new Thread(()->monitorMutations(watcher),"att-worker-source-integrity");
        monitor.setDaemon(true);
        mutationMonitor=monitor;
        monitor.start();
    }

    private static void registerDirectories(Path root,WatchService watcher) throws IOException {
        Files.walkFileTree(root,new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path directory,BasicFileAttributes attributes)throws IOException {
                directory.register(watcher,StandardWatchEventKinds.ENTRY_CREATE,
                        StandardWatchEventKinds.ENTRY_DELETE,StandardWatchEventKinds.ENTRY_MODIFY);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private void monitorMutations(WatchService watcher) {
        try {
            while(!closed) {
                WatchKey key=watcher.take();
                boolean changed=false;
                for(WatchEvent<?> event:key.pollEvents()) {
                    if(event.kind()==StandardWatchEventKinds.OVERFLOW
                            ||event.kind()==StandardWatchEventKinds.ENTRY_CREATE
                            ||event.kind()==StandardWatchEventKinds.ENTRY_DELETE
                            ||event.kind()==StandardWatchEventKinds.ENTRY_MODIFY)changed=true;
                }
                if(changed||!key.reset()) {
                    changedDuringExecution=true;
                    Thread execution=guardedExecutionThread;
                    if(execution!=null)execution.interrupt();
                    return;
                }
            }
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch(java.nio.file.ClosedWatchServiceException closedWatcher) {
            // Worker cleanup closed the watcher after the execution ended.
        }
    }

    static final class SourceChangedException extends IOException {
        SourceChangedException() { super("The accepted source snapshot changed during Worker execution"); }
        SourceChangedException(Throwable cause) {
            super("The accepted source snapshot changed during Worker execution", cause);
        }
    }

    private static SourceChangedException sourceChanged() { return new SourceChangedException(); }
    static SourceChangedException sourceChanged(Throwable original) {
        return new SourceChangedException(original);
    }

    boolean changedDuringExecution() { return changedDuringExecution; }
    String sourceRole() { return jobOwned ? "JOB" : "MATERIALIZED"; }

    /** Detects transient same-identity writes even if the original content and mode are restored. */
    static String executionTreeFingerprint(Path root) throws IOException {
        final List<String> entries=new ArrayList<String>();
        Files.walkFileTree(root,new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path directory,BasicFileAttributes attributes)throws IOException {
                entries.add(executionEntry(root,directory,"D",attributes));return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file,BasicFileAttributes attributes)throws IOException {
                String type=attributes.isSymbolicLink()?"L":attributes.isRegularFile()?"F":"O";
                entries.add(executionEntry(root,file,type,attributes));return FileVisitResult.CONTINUE;
            }
        });
        Collections.sort(entries);MessageDigest digest=sha256();
        for(String entry:entries){digest.update(entry.getBytes(StandardCharsets.UTF_8));digest.update((byte)0);}
        return hex(digest.digest());
    }

    private static String executionEntry(Path root,Path path,String type,BasicFileAttributes attributes) {
        String relative=root.relativize(path).toString().replace(java.io.File.separatorChar,'/');
        String changeTime="";
        try { changeTime=String.valueOf(Files.getAttribute(path,"unix:ctime",LinkOption.NOFOLLOW_LINKS)); }
        catch(UnsupportedOperationException|IllegalArgumentException|IOException unsupported) { }
        String permissions="";
        try { permissions=Files.getPosixFilePermissions(path,LinkOption.NOFOLLOW_LINKS).toString(); }
        catch(UnsupportedOperationException|IOException unsupported) { }
        return relative+"\u0000"+type+"\u0000"+String.valueOf(attributes.fileKey())+"\u0000"+attributes.size()
                +"\u0000"+attributes.lastModifiedTime().toMillis()+"\u0000"+attributes.creationTime().toMillis()
                +"\u0000"+changeTime+"\u0000"+permissions;
    }

    private static String executableDigestTree(Path root) throws IOException {
        final java.util.List<String> paths=new ArrayList<String>();
        Files.walkFileTree(root,new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file,BasicFileAttributes attributes)throws IOException {
                if(attributes.isRegularFile()&&!attributes.isSymbolicLink()&&!Files.isSymbolicLink(file)&&Files.isExecutable(file))
                    paths.add(root.relativize(file).toString().replace(java.io.File.separatorChar,'/'));
                return FileVisitResult.CONTINUE;
            }
        });
        Collections.sort(paths);return executableDigest(paths);
    }

    private static String executableDigestManifest(JsonNode files) {
        if(files==null||!files.isArray())return null;
        java.util.List<String> paths=new ArrayList<String>();Set<String> seen=new HashSet<String>();
        try {
            for(JsonNode value:files) {
                String path=value.isTextual()?safeLogicalPath(value.asText()):null;
                if(path==null||!seen.add(path))return null;
                paths.add(path);
            }
        } catch(IOException invalid) { return null; }
        java.util.List<String> sorted=new ArrayList<String>(paths);Collections.sort(sorted);
        return sorted.equals(paths)?executableDigest(paths):null;
    }

    private static String executableDigest(java.util.List<String> paths) {
        MessageDigest digest=sha256();
        for(String path:paths){digest.update(path.getBytes(StandardCharsets.UTF_8));digest.update((byte)0);}
        return hex(digest.digest());
    }

    private static String safeLogicalPath(String value) throws IOException {
        if(value==null||value.length()==0||value.length()>1024||value.startsWith("/")||value.indexOf('\\')>=0
                ||value.indexOf(':')>=0||value.indexOf('\0')>=0)throw new IOException("The source snapshot contains an invalid logical path");
        Path path=Paths.get(value).normalize();
        if(path.isAbsolute()||path.startsWith("..")||path.toString().length()==0
                ||!path.toString().replace(java.io.File.separatorChar,'/').equals(value))throw new IOException("The source snapshot contains an invalid logical path");
        return value;
    }

    private static boolean overlaps(Path left,Path right) {
        return left.startsWith(right)||right.startsWith(left);
    }

    private static byte[] readBounded(InputStream input,long limit) throws IOException {
        java.io.ByteArrayOutputStream output=new java.io.ByteArrayOutputStream();byte[] buffer=new byte[8192];int read;long total=0;
        while((read=input.read(buffer))>=0){total+=read;if(total>limit)throw new IOException("The source snapshot manifest is oversized");output.write(buffer,0,read);}
        return output.toByteArray();
    }

    private static String digestFile(Path path) throws IOException {
        MessageDigest digest=sha256();
        try(InputStream input=Files.newInputStream(path)) {
            byte[] buffer=new byte[8192];int read;while((read=input.read(buffer))>=0)digest.update(buffer,0,read);
        }
        return hex(digest.digest());
    }

    private static String digest(byte[] bytes) { return hex(sha256().digest(bytes)); }

    private static MessageDigest sha256() {
        try{return MessageDigest.getInstance("SHA-256");}catch(Exception unavailable){throw new IllegalStateException(unavailable);}
    }
    private static String hex(byte[] bytes) {
        StringBuilder result=new StringBuilder(bytes.length*2);for(byte value:bytes)result.append(String.format("%02x",value&255));return result.toString();
    }
    private static byte[] hexBytes(String value) {
        byte[] result=new byte[value.length()/2];for(int i=0;i<result.length;i++)result[i]=(byte)Integer.parseInt(value.substring(i*2,i*2+2),16);return result;
    }

    @Override public void close() throws IOException {
        closed=true;
        IOException failure=null;
        WatchService watcher=mutationWatcher;mutationWatcher=null;
        if(watcher!=null)try{watcher.close();}catch(IOException cleanup){failure=cleanup;}
        Thread monitor=mutationMonitor;mutationMonitor=null;
        if(monitor!=null)monitor.interrupt();
        if(planRegistration!=null)try{planRegistration.close();}catch(Exception cleanup) {
            IOException wrapped=cleanup instanceof IOException?(IOException)cleanup:new IOException("Approved File-expression plans could not be released",cleanup);
            if(failure==null)failure=wrapped;else failure.addSuppressed(wrapped);
        }
        if(failure!=null)throw failure;
    }
}
