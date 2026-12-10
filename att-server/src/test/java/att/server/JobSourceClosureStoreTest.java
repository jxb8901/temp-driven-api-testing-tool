package att.server;

import att.server.api.source.SourceManagementContracts;
import att.server.api.source.SourceManagementContracts.RevisionIdentity;
import att.server.api.source.SourceManagementContracts.RevisionKind;
import att.server.api.source.SourceManagementContracts.RevisionSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class JobSourceClosureStoreTest {
    private static final String PACKAGE_ID="p";
    private static final String CONFIG_SCOPE="central-runtime-config";
    @TempDir Path temp;

    @Test void snapshotArchiveContainsOnlySelectedPathsAndSkipsUnrelatedInvalidNames() throws Exception {
        Path data=Files.createDirectories(temp.resolve("selected-snapshot-data"));
        Path packageRoot=sourceTree("R20000000000000000000000000000001","Selected Package",true);
        Path configRoot=sourceTree("R20000000000000000000000000000002","Selected Config",false);
        write(configRoot,"templates/use.yaml","Selected Config collision");
        write(configRoot,"testdata/cases.yaml","Unrelated Config collision");
        if(!System.getProperty("os.name","").toLowerCase(java.util.Locale.ROOT).contains("win"))
            Files.writeString(packageRoot.resolve("unrelated-report:baseline.txt"),"unrelated");
        RevisionSet revisions=revisions(packageRoot,configRoot);
        JobSourceClosureStore store=new JobSourceClosureStore(data);
        store.registerSnapshot(revisions.businessSource,ChangeSetPublisher.PACKAGE_SOURCE,packageRoot);
        store.registerSnapshot(revisions.configSource,ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,configRoot);
        var lease=store.acquire(new SourceManagementContracts.SourceLeaseRequest(PACKAGE_ID,"SIT",revisions,
                List.of("templates/use.yaml"),List.of("templates/use.yaml"),"job:J0000000000000007"),configRoot.resolve("config.yaml"),List.of(),
                att.template.FileExpressionResolver.FileExpressionSnapshot.empty(packageRoot).encodeApprovedReferences());
        JobSourceClosureStore.SourceSnapshot snapshot=store.snapshotForOwner("job:J0000000000000007");
        try(ZipFile archive=new ZipFile(snapshot.archivePath.toFile())) {
            assertNotNull(archive.getEntry("package/templates/use.yaml"));
            assertNotNull(archive.getEntry("config/templates/use.yaml"),"A selected Config dependency can share a logical path with a Package file");
            assertNull(archive.getEntry("config/testdata/cases.yaml"),"A Package-only selected path must not copy a same-named Config file");
            assertNotNull(archive.getEntry("config/config.yaml"));
            assertNull(archive.getEntry("package/testdata/cases.yaml"));
            assertNull(archive.getEntry("package/files/query.sql"));
            assertNull(archive.getEntry("package/unrelated-report:baseline.txt"));
        }
        assertFalse(Files.exists(snapshot.packageRoot.resolve("testdata/cases.yaml")));
        assertEquals("Selected Package",new String(lease.read("templates/use.yaml").bytes(),StandardCharsets.UTF_8));
        assertEquals("Selected Config collision",new String(Files.readAllBytes(snapshot.configRoot.resolve("templates/use.yaml")),StandardCharsets.UTF_8));
    }

    @Test void missingSelectedSnapshotDependencyIsAnAdmissionFailureNotAStaleRevision() throws Exception {
        Path data=Files.createDirectories(temp.resolve("missing-selected-data"));
        Path packageRoot=sourceTree("R25000000000000000000000000000001","Selected Package",true);
        Path configRoot=sourceTree("R25000000000000000000000000000002","Selected Config",false);
        RevisionSet revisions=revisions(packageRoot,configRoot);
        JobSourceClosureStore store=new JobSourceClosureStore(data);
        store.registerSnapshot(revisions.businessSource,ChangeSetPublisher.PACKAGE_SOURCE,packageRoot);
        store.registerSnapshot(revisions.configSource,ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,configRoot);
        var request=new SourceManagementContracts.SourceLeaseRequest(PACKAGE_ID,"SIT",revisions,
                List.of("templates/missing.yaml"),List.of(),"job:J0000000000000009");

        java.io.IOException missing=assertThrows(java.io.IOException.class,()->store.acquire(request,
                configRoot.resolve("config.yaml"),List.of(),
                att.template.FileExpressionResolver.FileExpressionSnapshot.empty(packageRoot).encodeApprovedReferences()));

        assertFalse(missing instanceof SourceManagementContracts.StaleSourceException,missing.toString());
        Exception mapped=ServerRuntime.sourceSnapshotAdmissionFailure("req-missing",missing);
        assertInstanceOf(ServerRuntime.SubmissionFailureException.class,mapped);
        assertEquals("ATT-SERVER-SOURCE-SNAPSHOT-FAILED",((ServerRuntime.SubmissionFailureException)mapped).code);
        assertSame(missing,mapped.getCause());
        assertTrue(missing.getMessage().contains("templates/missing.yaml"));
    }

    @Test void snapshotAndLeaseMetadataWritersEnforceTheSharedLimitBeforePublishing() throws Exception {
        Path data=Files.createDirectories(temp.resolve("metadata-limit-data"));
        Path packageRoot=sourceTree("R21000000000000000000000000000001","Limited Package",true);
        Path configRoot=sourceTree("R21000000000000000000000000000002","Limited Config",false);
        RevisionSet revisions=revisions(packageRoot,configRoot);
        JobSourceClosureStore store=new JobSourceClosureStore(data);
        store.registerSnapshot(revisions.businessSource,ChangeSetPublisher.PACKAGE_SOURCE,packageRoot);
        store.registerSnapshot(revisions.configSource,ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,configRoot);
        var request=new SourceManagementContracts.SourceLeaseRequest(PACKAGE_ID,"SIT",revisions,
                List.of("templates/use.yaml"),"job:J0000000000000008");
        byte[] plans=att.template.FileExpressionResolver.FileExpressionSnapshot.empty(packageRoot).encodeApprovedReferences();
        List<Map<String,Object>> oversized=List.of(Map.of("description","x".repeat(
                att.server.api.source.SourceSnapshotLimits.MAX_METADATA_BYTES+1)));
        assertThrows(JobSourceClosureStore.SnapshotSizeLimitException.class,
                ()->store.acquire(request,configRoot.resolve("config.yaml"),oversized,plans));
        try(var files=Files.list(data.resolve("job-source-closures/snapshots"))) {
            assertTrue(files.findAny().isEmpty(),"An oversized manifest must not publish an archive or leave a partial file");
        }

        var lease=store.acquire(request,configRoot.resolve("config.yaml"),List.of(),plans);
        Path leaseRecord=data.resolve("job-source-closures/leases").resolve(lease.leaseId()+".json");
        byte[] before=Files.readAllBytes(leaseRecord);
        String oversizedOwner="owner-"+"x".repeat(att.server.api.source.SourceSnapshotLimits.MAX_METADATA_BYTES);
        assertThrows(JobSourceClosureStore.SnapshotSizeLimitException.class,()->lease.retain(oversizedOwner));
        assertArrayEquals(before,Files.readAllBytes(leaseRecord),"An oversized owner must not replace durable lease metadata");
        assertTrue(store.hasOwner("job:J0000000000000008"));
    }

    @Test void snapshotManifestWriterAndReaderAcceptTheExactSharedByteLimit() throws Exception {
        int limit=att.server.api.source.SourceSnapshotLimits.MAX_METADATA_BYTES;
        Map<String,Object> manifest=new java.util.LinkedHashMap<>();
        manifest.put("schemaVersion","att-worker-source-snapshot/v2");
        manifest.put("padding","");
        int paddingBytes=limit-ServerRuntime.JSON.writeValueAsBytes(manifest).length;
        manifest.put("padding","x".repeat(paddingBytes));
        byte[] exact=JobSourceClosureStore.serializeSnapshotManifest(manifest);
        assertEquals(limit,exact.length,"The writer measures serialized UTF-8 bytes at the supported boundary");

        Path archivePath=temp.resolve("exact-manifest.zip");
        try(ZipOutputStream archive=new ZipOutputStream(Files.newOutputStream(archivePath),StandardCharsets.UTF_8)) {
            archive.putNextEntry(new ZipEntry("manifest.json"));archive.write(exact);archive.closeEntry();
        }
        JobSourceClosureStore store=new JobSourceClosureStore(Files.createDirectories(temp.resolve("manifest-reader-data")));
        try(ZipFile archive=new ZipFile(archivePath.toFile())) {
            assertEquals(paddingBytes,store.readSnapshotManifest(archive).path("padding").asText().length());
        }

        Map<String,Object> oversized=new java.util.LinkedHashMap<>(manifest);
        oversized.put("padding","x".repeat(paddingBytes+1));
        assertThrows(JobSourceClosureStore.SnapshotSizeLimitException.class,
                ()->JobSourceClosureStore.serializeSnapshotManifest(oversized));
        byte[] oversizedBytes=ServerRuntime.JSON.writeValueAsBytes(oversized);
        Path oversizedArchive=temp.resolve("oversized-manifest.zip");
        try(ZipOutputStream archive=new ZipOutputStream(Files.newOutputStream(oversizedArchive),StandardCharsets.UTF_8)) {
            archive.putNextEntry(new ZipEntry("manifest.json"));archive.write(oversizedBytes);archive.closeEntry();
        }
        try(ZipFile archive=new ZipFile(oversizedArchive.toFile())) {
            assertThrows(SourceManagementContracts.StaleSourceException.class,()->store.readSnapshotManifest(archive));
        }
    }

    @Test void failedWorkerSnapshotBindingPreservesThePreviouslyPublishedArchiveAndLease() throws Exception {
        Path data=Files.createDirectories(temp.resolve("bind-rollback-data"));
        Path packageRoot=sourceTree("R22000000000000000000000000000001","Rollback Package",true);
        Path configRoot=sourceTree("R22000000000000000000000000000002","Rollback Config",false);
        RevisionSet revisions=revisions(packageRoot,configRoot);
        JobSourceClosureStore store=new JobSourceClosureStore(data);
        store.registerSnapshot(revisions.businessSource,ChangeSetPublisher.PACKAGE_SOURCE,packageRoot);
        store.registerSnapshot(revisions.configSource,ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,configRoot);
        var lease=store.acquire(new SourceManagementContracts.SourceLeaseRequest(PACKAGE_ID,"SIT",revisions,
                List.of("templates/use.yaml"),"job:J0000000000000009"));
        Path archive=data.resolve("job-source-closures/snapshots").resolve(lease.leaseId()+".zip");
        Path metadata=data.resolve("job-source-closures/leases").resolve(lease.leaseId()+".json");
        byte[] oldArchive=Files.readAllBytes(archive),oldMetadata=Files.readAllBytes(metadata);
        List<Map<String,Object>> oversized=List.of(Map.of("description","x".repeat(
                att.server.api.source.SourceSnapshotLimits.MAX_METADATA_BYTES+1)));

        assertThrows(JobSourceClosureStore.SnapshotSizeLimitException.class,
                ()->store.bindWorkerConfiguration(lease.leaseId(),configRoot.resolve("config.yaml"),oversized,
                        att.template.FileExpressionResolver.FileExpressionSnapshot.empty(packageRoot).encodeApprovedReferences()));

        assertArrayEquals(oldArchive,Files.readAllBytes(archive),"A failed bind leaves the earlier archive intact");
        assertArrayEquals(oldMetadata,Files.readAllBytes(metadata),"A failed bind leaves the earlier lease record intact");
        try(var files=Files.list(archive.getParent())) {
            assertEquals(1L,files.count(),"A failed bind removes its temporary and rollback files");
        }
    }

    @Test void retainedPackageAndConfigTreesFenceDispatchAndSurviveStoreRestart() throws Exception {
        Path data=Files.createDirectories(temp.resolve("data"));
        Path packageA=sourceTree("R00000000000000000000000000000001","Package A",true);
        Path configA=sourceTree("R00000000000000000000000000000002","Config A",false);
        Path packageB=sourceTree("R00000000000000000000000000000003","Package B",true);
        Path configB=sourceTree("R00000000000000000000000000000004","Config B",false);
        RevisionSet revisions=revisions(packageA,configA);
        JobSourceClosureStore first=new JobSourceClosureStore(data);
        first.registerSnapshot(revisions.businessSource,ChangeSetPublisher.PACKAGE_SOURCE,packageA);
        first.registerSnapshot(revisions.configSource,ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,configA);
        var request = new SourceManagementContracts.SourceLeaseRequest(PACKAGE_ID, "SIT", revisions,
                List.of("templates/use.yaml", "testdata/cases.yaml", "files/query.sql"), "job:J0000000000000001");
        Path approvedConfig = configA.resolve("config.yaml");
        byte[] plans = att.template.FileExpressionResolver.FileExpressionSnapshot.empty(packageA).encodeApprovedReferences();
        assertThrows(SourceManagementContracts.StaleSourceException.class,
                () -> first.acquire(request, configB.resolve("config.yaml"), List.of(), plans));
        assertFalse(first.hasOwner("job:J0000000000000001"));
        SourceManagementContracts.SourceLease lease = first.acquire(request, approvedConfig, List.of(), plans);
        JobSourceClosureStore.SourceSnapshot accepted=first.snapshotForOwner("job:J0000000000000001");
        // Executable-mode metadata is now mandatory: never reuse the legacy v1
        // identifier for archives that older Workers cannot safely interpret.
        try(java.util.zip.ZipFile archive=new java.util.zip.ZipFile(accepted.archivePath.toFile())) {
            java.util.zip.ZipEntry manifestEntry=archive.getEntry("manifest.json");
            assertNotNull(manifestEntry);
            try(var content=archive.getInputStream(manifestEntry)) {
                assertEquals("att-worker-source-snapshot/v2",
                        ServerRuntime.JSON.readTree(content).path("schemaVersion").asText());
            }
        }


        assertEquals("Package A",new String(lease.read("templates/use.yaml").bytes(),StandardCharsets.UTF_8));
        assertEquals("Package A",new String(lease.read("testdata/cases.yaml").bytes(),StandardCharsets.UTF_8));
        assertEquals("Package A",new String(lease.read("files/query.sql").bytes(),StandardCharsets.UTF_8));
        assertTrue(first.verifyDispatch(lease.leaseId(),"job:J0000000000000001",accepted.archivePath.toString(),accepted.archiveSha256,accepted.configRelativePath));
        assertFalse(first.verifyDispatch(lease.leaseId(),"job:J0000000000000001",accepted.archivePath.toString(),"0".repeat(64),accepted.configRelativePath));

        JobSourceClosureStore restarted=new JobSourceClosureStore(data);
        JobSourceClosureStore.SourceSnapshot recovered=restarted.snapshotForOwner("job:J0000000000000001");
        assertEquals(lease.leaseId(),recovered.leaseId);
        assertEquals(revisions.packageSourceRevision.revision,recovered.revisions.packageSourceRevision.revision);
        assertEquals(revisions.businessSource.revision,recovered.revisions.businessSource.revision,
                "The legacy businessSource alias survives persisted closure restoration");
        assertEquals(revisions.executionRevisionDigest.revision,recovered.revisions.executionRevisionDigest.revision,
                "The execution-bound revision survives persisted closure restoration");
        assertTrue(restarted.verifyDispatch(recovered.leaseId,"job:J0000000000000001",recovered.archivePath.toString(),recovered.archiveSha256,recovered.configRelativePath));
        assertEquals("Config A",new String(Files.readAllBytes(recovered.workerConfigPath),StandardCharsets.UTF_8));
        assertEquals("Package B",Files.readString(packageB.resolve("templates/use.yaml")));
        assertEquals("Config B",Files.readString(configB.resolve("config.yaml")));
    }

    @Test void retirementRejectsNewLeasesButKeepsExistingOwnerReadableUntilRelease() throws Exception {
        Path data=Files.createDirectories(temp.resolve("data"));
        Path packageRoot=sourceTree("R10000000000000000000000000000001","Pinned Package",true);
        Path configRoot=sourceTree("R10000000000000000000000000000002","Pinned Config",false);
        RevisionSet revisions=revisions(packageRoot,configRoot);
        JobSourceClosureStore store=new JobSourceClosureStore(data);
        store.registerSnapshot(revisions.businessSource,ChangeSetPublisher.PACKAGE_SOURCE,packageRoot);
        store.registerSnapshot(revisions.configSource,ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,configRoot);
        var lease=store.acquire(new SourceManagementContracts.SourceLeaseRequest(PACKAGE_ID,"SIT",revisions,List.of("templates/use.yaml","config.yaml"),"schedule:S00000000000000000000000000000001:1"));
        store.bindWorkerConfiguration(lease.leaseId(),configRoot.resolve("config.yaml"));

        store.retire(revisions.businessSource);
        assertThrows(SourceManagementContracts.StaleSourceException.class,()->store.acquire(
                new SourceManagementContracts.SourceLeaseRequest(PACKAGE_ID,"SIT",revisions,List.of(),"job:J0000000000000002")));
        assertEquals("Pinned Package",new String(lease.read("templates/use.yaml").bytes(),StandardCharsets.UTF_8));
        assertTrue(store.hasOwner("schedule:S00000000000000000000000000000001:1"));
        store.releaseOwner("schedule:S00000000000000000000000000000001:1");
        assertFalse(store.hasOwner("schedule:S00000000000000000000000000000001:1"));
        assertTrue(Files.exists(packageRoot.resolve("templates/use.yaml")),"Retirement does not delete bytes owned by immutable revisions");
    }

    @Test void durableJobAndScheduleLeasesPinPackageAndCentralHistoryRevisionsAcrossRestart() throws Exception {
        Path data=Files.createDirectories(temp.resolve("lease-retention-data"));
        Path packageRoot=sourceTree("R11000000000000000000000000000001","Pinned Package",true);
        Path configRoot=sourceTree("R11000000000000000000000000000002","Pinned Config",false);
        RevisionSet revisions=revisions(packageRoot,configRoot);
        JobSourceClosureStore store=new JobSourceClosureStore(data);
        store.registerSnapshot(revisions.packageSourceRevision,ChangeSetPublisher.PACKAGE_SOURCE,packageRoot);
        store.registerSnapshot(revisions.configSource,ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,configRoot);
        var job=store.acquire(new SourceManagementContracts.SourceLeaseRequest(PACKAGE_ID,"SIT",revisions,
                List.of("templates/use.yaml","config.yaml"),"job:J0000000000000006"));
        var schedule=store.acquire(new SourceManagementContracts.SourceLeaseRequest(PACKAGE_ID,"SIT",revisions,
                List.of("templates/use.yaml","config.yaml"),"schedule:S00000000000000000000000000000006:1"));

        JobSourceClosureStore restarted=new JobSourceClosureStore(data);
        assertEquals(Set.of(packageRoot.getFileName().toString()),restarted.retainedSourceRevisionIds(
                ChangeSetPublisher.PACKAGE_SOURCE,PACKAGE_ID),"A durable Job lease pins its Package source revision");
        assertEquals(Set.of(configRoot.getFileName().toString()),restarted.retainedSourceRevisionIds(
                ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,CONFIG_SCOPE),"A durable Schedule lease pins its Central Config revision");

        Files.write(data.resolve("job-source-closures/leases").resolve(job.leaseId()+".json"),"{invalid".getBytes(StandardCharsets.UTF_8));
        JobSourceClosureStore incomplete=new JobSourceClosureStore(data);
        assertThrows(java.io.IOException.class,()->incomplete.retainedSourceRevisionIds(
                ChangeSetPublisher.PACKAGE_SOURCE,PACKAGE_ID),"An incomplete durable lease index must stop destructive retention");
        assertNotNull(schedule.leaseId());
    }

    @Test void incompleteLeaseWriteBlocksRevisionCollectionAcrossRestart() throws Exception {
        Path data=Files.createDirectories(temp.resolve("interrupted-lease-data"));
        new JobSourceClosureStore(data);
        Path pending=data.resolve("job-source-closures/leases/L00000000000000000000000000000001.json.tmp-interrupted");
        Files.writeString(pending,"{\"owners\":[\"job:J0000000000000001\"]}");
        JobSourceClosureStore restarted=new JobSourceClosureStore(data);
        assertThrows(java.io.IOException.class,()->restarted.retainedSourceRevisionIds(
                ChangeSetPublisher.PACKAGE_SOURCE,PACKAGE_ID));
        Files.delete(pending);
        assertEquals(Set.of(),restarted.retainedSourceRevisionIds(ChangeSetPublisher.PACKAGE_SOURCE,PACKAGE_ID));
    }

    @Test void failedReferenceReleaseKeepsRevisionOwnershipForRecovery() throws Exception {
        Path data=Files.createDirectories(temp.resolve("failed-reference-release"));
        Path packageRoot=sourceTree("R12000000000000000000000000000001","Package",true);
        Path configRoot=sourceTree("R12000000000000000000000000000002","Config",false);
        RevisionSet revisions=revisions(packageRoot,configRoot);
        JobSourceClosureStore store=new JobSourceClosureStore(data);
        var lease=store.acquireRevisionPair(revisions.packageSourceRevision,packageRoot,revisions.configSource,configRoot,"draft:test");
        Path metadata=data.resolve("job-source-closures/leases").resolve(lease.leaseId()+".json");
        Path backup=metadata.resolveSibling("backup");
        Files.move(metadata,backup);
        Files.createDirectory(metadata);
        Files.writeString(metadata.resolve("block"),"x");
        assertThrows(java.io.IOException.class,()->store.release(lease.leaseId(),"draft:test"));
        Files.delete(metadata.resolve("block"));Files.delete(metadata);Files.move(backup,metadata);
        assertTrue(store.retainedSourceRevisionIds(ChangeSetPublisher.PACKAGE_SOURCE,PACKAGE_ID)
                .contains(packageRoot.getFileName().toString()));
        store.releaseOwner("draft:test");
        assertTrue(store.retainedSourceRevisionIds(ChangeSetPublisher.PACKAGE_SOURCE,PACKAGE_ID).isEmpty());
    }

    @Test void crashedProcessTemporaryOwnersRecoverWithoutReleasingJobOrLiveOwners() throws Exception {
        Path data=Files.createDirectories(temp.resolve("process-recovery")).toRealPath();
        Path pkg=sourceTree("R13000000000000000000000000000001","Package",true);
        Path config=sourceTree("R13000000000000000000000000000002","Config",false);
        Path busyPackage=sourceTree("R13000000000000000000000000000003","In-flight Package",true);
        Path ready=temp.resolve("child-ready");
        String cp=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
        Process child=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),"-cp",cp,
                "att.server.SourceRevisionProbe","--temporary-owner",data.toString(),pkg.toString(),config.toString(),ready.toString(),busyPackage.toString())
                .redirectErrorStream(true).start();
        try {
            long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
            while(!Files.exists(ready)&&child.isAlive()&&System.nanoTime()<deadline)Thread.sleep(10);
            assertTrue(Files.exists(ready),"child failed to persist references");
            List<String> ids=Files.readAllLines(ready);String leaseId=ids.get(0);
            Path leasePath=data.resolve("job-source-closures/leases").resolve(leaseId+".json");
            Path busyPath=data.resolve("job-source-closures/leases").resolve(ids.get(1)+".json");
            JobSourceClosureStore liveObserver=new JobSourceClosureStore(data);
            liveObserver.startTemporarySession();
            assertTrue(Files.exists(leasePath),"a held session lock protects live owners");
            RevisionSet legacyRevisions=revisions(pkg,config);
            var legacy=liveObserver.acquireRevisionPair(legacyRevisions.packageSourceRevision,pkg,
                    legacyRevisions.configSource,config,"draft:legacy");
            Path legacyPath=data.resolve("job-source-closures/leases").resolve(legacy.leaseId()+".json");
            child.destroyForcibly();assertTrue(child.waitFor(10,java.util.concurrent.TimeUnit.SECONDS));
            JobSourceClosureStore restarted=new JobSourceClosureStore(data);
            restarted.startTemporarySession();
            assertFalse(Files.exists(leasePath),"only the dead session's temporary record is eligible");
            assertTrue(Files.exists(busyPath),"an interrupted admission may have surviving Workers");
            assertTrue(restarted.retainedSourceRevisionIds(ChangeSetPublisher.PACKAGE_SOURCE,PACKAGE_ID)
                    .contains(busyPackage.getFileName().toString()),"the ambiguous admission is the only owner of this revision");
            assertTrue(Files.exists(legacyPath),"an unverifiable legacy owner must be retained");
            assertTrue(restarted.hasOwner("job:J0000000000000099"),"the retained Job archive remains readable after recovery");
            assertTrue(restarted.retainedSourceRevisionIds(ChangeSetPublisher.PACKAGE_SOURCE,PACKAGE_ID)
                    .contains(pkg.getFileName().toString()),"durable Job owner continues to protect its revision");
            JobSourceClosureStore again=new JobSourceClosureStore(data);again.startTemporarySession();
            assertTrue(again.retainedSourceRevisionIds(ChangeSetPublisher.PACKAGE_SOURCE,PACKAGE_ID)
                    .contains(pkg.getFileName().toString()),"recovery is idempotent");
        } finally {child.destroyForcibly();}
    }

    @Test void leaseReadsStayInsideTheApprovedLogicalPathClosure() throws Exception {
        Path data=Files.createDirectories(temp.resolve("data"));
        Path packageRoot=sourceTree("R20000000000000000000000000000001","Pinned Package",true);
        Path configRoot=sourceTree("R20000000000000000000000000000002","Pinned Config",false);
        RevisionSet revisions=revisions(packageRoot,configRoot);
        JobSourceClosureStore store=new JobSourceClosureStore(data);
        store.registerSnapshot(revisions.businessSource,ChangeSetPublisher.PACKAGE_SOURCE,packageRoot);
        store.registerSnapshot(revisions.configSource,ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,configRoot);
        var lease=store.acquire(new SourceManagementContracts.SourceLeaseRequest(PACKAGE_ID,"SIT",revisions,
                List.of("templates/use.yaml"),"job:J0000000000000003"));

        assertEquals("Pinned Package",new String(lease.read("templates/use.yaml").bytes(),StandardCharsets.UTF_8));
        assertThrows(java.io.IOException.class,()->lease.read("files/query.sql"));
    }

    @Test void retainedArchiveKeepsAcceptedBytesAfterOwnerMutatesOrRemovesSourceTrees() throws Exception {
        Path data=Files.createDirectories(temp.resolve("data"));
        Path packageRoot=sourceTree("R30000000000000000000000000000001","Accepted Package",true);
        Path configRoot=sourceTree("R30000000000000000000000000000002","Accepted Config",false);
        RevisionSet revisions=revisions(packageRoot,configRoot);String owner="job:J0000000000000004";
        JobSourceClosureStore store=new JobSourceClosureStore(data);
        store.registerSnapshot(revisions.businessSource,ChangeSetPublisher.PACKAGE_SOURCE,packageRoot);
        store.registerSnapshot(revisions.configSource,ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,configRoot);
        var lease=store.acquire(new SourceManagementContracts.SourceLeaseRequest(PACKAGE_ID,"SIT",revisions,
                List.of("templates/use.yaml","testdata/cases.yaml","files/query.sql","config.yaml"),owner));
        store.bindWorkerConfiguration(lease.leaseId(),configRoot.resolve("config.yaml"));

        Files.writeString(packageRoot.resolve("templates/use.yaml"),"Owner mutation B");
        Files.writeString(configRoot.resolve("config.yaml"),"Owner mutation B");
        Files.delete(packageRoot.resolve("testdata/cases.yaml"));
        assertEquals("Accepted Package",new String(lease.read("templates/use.yaml").bytes(),StandardCharsets.UTF_8));
        assertEquals("Accepted Config",new String(lease.read("config.yaml").bytes(),StandardCharsets.UTF_8));

        JobSourceClosureStore.SourceSnapshot accepted=store.snapshotForOwner(owner);
        assertEquals("Accepted Package",Files.readString(accepted.packageRoot.resolve("templates/use.yaml")));
        assertEquals("Accepted Config",Files.readString(accepted.workerConfigPath));
        Files.delete(packageRoot.resolve("files/query.sql"));
        JobSourceClosureStore restarted=new JobSourceClosureStore(data);
        assertTrue(restarted.hasOwner(owner));
        JobSourceClosureStore.SourceSnapshot restored=restarted.snapshotForOwner(owner);
        assertEquals("Accepted Package",Files.readString(restored.packageRoot.resolve("templates/use.yaml")));
        assertEquals("Accepted Config",Files.readString(restored.workerConfigPath));
    }

    @Test void retainedSnapshotRestoresExecutablePackageFilesBeforeAndAfterRestart() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeFalse(System.getProperty("os.name","").toLowerCase(java.util.Locale.ROOT).contains("win"));
        Path data=Files.createDirectories(temp.resolve("executable-data"));
        Path packageRoot=sourceTree("R35000000000000000000000000000001","Accepted Package",true);
        Path configRoot=sourceTree("R35000000000000000000000000000002","Accepted Config",false);
        Path executable=packageRoot.resolve("tools/local-tool.sh");Files.createDirectories(executable.getParent());
        Files.write(executable,"#!/bin/sh\nexit 0\n".getBytes(StandardCharsets.UTF_8));
        Files.setPosixFilePermissions(executable,java.util.EnumSet.of(java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE));
        RevisionSet revisions=revisions(packageRoot,configRoot);String owner="job:J0000000000000005";
        JobSourceClosureStore store=new JobSourceClosureStore(data);
        store.registerSnapshot(revisions.businessSource,ChangeSetPublisher.PACKAGE_SOURCE,packageRoot);
        store.registerSnapshot(revisions.configSource,ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,configRoot);
        var lease=store.acquire(new SourceManagementContracts.SourceLeaseRequest(PACKAGE_ID,"SIT",revisions,
                List.of("templates/use.yaml","tools/local-tool.sh","config.yaml"),owner));
        store.bindWorkerConfiguration(lease.leaseId(),configRoot.resolve("config.yaml"));

        JobSourceClosureStore.SourceSnapshot captured=store.snapshotForOwner(owner);
        Path restoredTool=captured.packageRoot.resolve("tools/local-tool.sh");
        assertTrue(Files.isExecutable(restoredTool),"archive materialization retains the approved executable bit");
        assertEquals("#!/bin/sh\nexit 0\n",Files.readString(restoredTool));

        JobSourceClosureStore restarted=new JobSourceClosureStore(data);
        JobSourceClosureStore.SourceSnapshot recovered=restarted.snapshotForOwner(owner);
        Path recoveredTool=recovered.packageRoot.resolve("tools/local-tool.sh");
        assertTrue(Files.isExecutable(recoveredTool),"restart materialization retains the approved executable bit");
        assertEquals("#!/bin/sh\nexit 0\n",Files.readString(recoveredTool));
    }

    @Test void provenanceRestorationReadsCanonicalRevisionsAndLegacyAliases() {
        RevisionSet revisions=new RevisionSet(
                RevisionIdentity.of(RevisionKind.PACKAGE_REGISTRATION,PACKAGE_ID,"registry-1"),
                RevisionIdentity.of(RevisionKind.BUSINESS_SOURCE,PACKAGE_ID,"R50000000000000000000000000000001"),
                null,null,null,null,null,null,null,
                RevisionIdentity.of(RevisionKind.PACKAGE_SOURCE,PACKAGE_ID,"R50000000000000000000000000000001"),
                RevisionIdentity.of(RevisionKind.EXECUTION_REVISION,"p@SIT","a".repeat(64)));
        Map<String,Object> raw=ServerRuntime.JSON.convertValue(revisions,Map.class);
        RevisionSet restored=JobSourceClosureStore.revisionsFromProvenance(Map.of(
                "schemaVersion",JobSourceClosureStore.PROVENANCE_VERSION,"revisions",raw));
        assertEquals(RevisionKind.PACKAGE_SOURCE,restored.packageSourceRevision.kind);
        assertEquals(RevisionKind.BUSINESS_SOURCE,restored.businessSource.kind);
        assertEquals(revisions.packageSourceRevision.revision,restored.businessSource.revision);
        assertEquals(RevisionKind.EXECUTION_REVISION,restored.executionRevisionDigest.kind);
        assertEquals(revisions.executionRevisionDigest.revision,restored.executionRevisionDigest.revision);

        Map<String,Object> legacy=new java.util.LinkedHashMap<>(raw);
        legacy.remove("packageSourceRevision");legacy.remove("executionRevisionDigest");
        RevisionSet restoredLegacy=JobSourceClosureStore.revisionsFromProvenance(Map.of(
                "schemaVersion",JobSourceClosureStore.PROVENANCE_VERSION,"revisions",legacy));
        assertEquals(revisions.businessSource.revision,restoredLegacy.packageSourceRevision.revision,
                "An old businessSource-only record is upgraded to the canonical Package source identity");
        assertNull(restoredLegacy.executionRevisionDigest,"Old provenance remains readable without an execution identity");
    }

    @Test void missingOrCorruptSnapshotIsUnavailableAfterRestartAndCanBeRestored() throws Exception {
        Path data=Files.createDirectories(temp.resolve("data"));
        Path packageRoot=sourceTree("R40000000000000000000000000000001","Retained Package",true);
        Path configRoot=sourceTree("R40000000000000000000000000000002","Retained Config",false);
        RevisionSet revisions=revisions(packageRoot,configRoot);String owner="schedule:S00000000000000000000000000000004:1";
        JobSourceClosureStore store=new JobSourceClosureStore(data);
        store.registerSnapshot(revisions.businessSource,ChangeSetPublisher.PACKAGE_SOURCE,packageRoot);
        store.registerSnapshot(revisions.configSource,ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,configRoot);
        var lease=store.acquire(new SourceManagementContracts.SourceLeaseRequest(PACKAGE_ID,"SIT",revisions,
                List.of("templates/use.yaml","config.yaml"),owner));
        store.bindWorkerConfiguration(lease.leaseId(),configRoot.resolve("config.yaml"));
        JobSourceClosureStore.SourceSnapshot snapshot=store.snapshotForOwner(owner);
        Path backup=temp.resolve("snapshot.zip.bak");Files.copy(snapshot.archivePath,backup);
        Path leaseRecord=data.resolve("job-source-closures/leases").resolve(snapshot.leaseId+".json");
        byte[] originalLeaseRecord=Files.readAllBytes(leaseRecord);

        Files.delete(snapshot.archivePath);
        JobSourceClosureStore missing=new JobSourceClosureStore(data);
        assertFalse(missing.hasOwner(owner));
        assertThrows(SourceManagementContracts.StaleSourceException.class,()->missing.snapshotForOwner(owner));
        assertFalse(missing.verifyDispatch(lease.leaseId(),owner,snapshot.archivePath.toString(),snapshot.archiveSha256,snapshot.configRelativePath));

        Files.copy(backup,snapshot.archivePath,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        JobSourceClosureStore restoredMissing=new JobSourceClosureStore(data);
        assertTrue(restoredMissing.hasOwner(owner));
        assertEquals("Retained Package",Files.readString(restoredMissing.snapshotForOwner(owner).packageRoot.resolve("templates/use.yaml")));

        Files.write(snapshot.archivePath,new byte[]{1,2,3});
        JobSourceClosureStore corrupted=new JobSourceClosureStore(data);
        assertFalse(corrupted.hasOwner(owner));
        assertThrows(SourceManagementContracts.StaleSourceException.class,()->corrupted.snapshotForOwner(owner));
        assertFalse(corrupted.verifyDispatch(lease.leaseId(),owner,snapshot.archivePath.toString(),snapshot.archiveSha256,snapshot.configRelativePath));

        Files.copy(backup,snapshot.archivePath,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        JobSourceClosureStore restored=new JobSourceClosureStore(data);
        assertTrue(restored.hasOwner(owner));
        assertEquals("Retained Package",Files.readString(restored.snapshotForOwner(owner).packageRoot.resolve("templates/use.yaml")));

        Path materializedRoot=data.resolve("job-source-closures/materialized").resolve(snapshot.leaseId);
        deleteTree(materializedRoot);
        rewriteArchiveEntry(snapshot.archivePath,"package/templates/use.yaml","damaged after checksum validation");
        updateLeaseArchiveDigest(leaseRecord,snapshot.archivePath);
        JobSourceClosureStore failedRestore=new JobSourceClosureStore(data);
        assertTrue(failedRestore.hasOwner(owner),"The archive envelope and manifest are valid, so restoration reaches tree verification");
        assertThrows(SourceManagementContracts.StaleSourceException.class,()->failedRestore.snapshotForOwner(owner));
        assertFalse(Files.exists(materializedRoot),"A failed restore must not expose a partially extracted source tree");
        try(var remaining=Files.list(materializedRoot.getParent())) {
            assertTrue(remaining.findAny().isEmpty(),"A failed restore must remove its temporary extraction directory");
        }

        Files.copy(backup,snapshot.archivePath,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Files.write(leaseRecord,originalLeaseRecord);
        JobSourceClosureStore recovered=new JobSourceClosureStore(data);
        assertTrue(recovered.hasOwner(owner));
        assertEquals("Retained Package",Files.readString(recovered.snapshotForOwner(owner).packageRoot.resolve("templates/use.yaml")));
    }

    @Test void publicationRefreshesOnlyItsPackageAndConfigActivationWaitsForTheCoordinator() {
        java.util.List<SourceManagementContracts.InvalidationScope> invalidated=new java.util.ArrayList<>();
        SourcePublicationLifecycle lifecycle=new SourcePublicationLifecycle(invalidated::add);
        RevisionIdentity packageRevision=RevisionIdentity.of(RevisionKind.BUSINESS_SOURCE,"p","R00000000000000000000000000000001");
        RevisionSet before=new RevisionSet(null,packageRevision,null,null,null,null,null,null,null);
        RevisionSet after=new RevisionSet(null,RevisionIdentity.of(RevisionKind.BUSINESS_SOURCE,"p","R00000000000000000000000000000002"),null,null,null,null,null,null,null);
        lifecycle.committed(new SourceManagementContracts.PublicationEvent(SourceManagementContracts.Domain.PACKAGE_SOURCE,"p","request-1",before,after,List.of("files/query.sql")));
        assertEquals(1,lifecycle.generation("p",null));
        assertEquals(0,lifecycle.generation("q",null));
        assertEquals("p",invalidated.get(0).packageId);
        assertNull(invalidated.get(0).environment);

        lifecycle.invalidate(new SourceManagementContracts.InvalidationScope("p","SIT",List.of("EFFECTIVE_CONFIGURATION")));
        assertEquals(2,lifecycle.generation("p","SIT"));
        assertEquals(1,lifecycle.generation("p","UAT"));

        RevisionIdentity configRevision=RevisionIdentity.of(RevisionKind.CONFIG_SOURCE,CONFIG_SCOPE,"R00000000000000000000000000000003");
        RevisionSet configAfter=new RevisionSet(null,null,null,null,configRevision,null,null,null,null);
        int scopesBefore=lifecycleGenerationCount(invalidated);
        lifecycle.committed(new SourceManagementContracts.PublicationEvent(SourceManagementContracts.Domain.CENTRAL_RUNTIME_CONFIG,
                CONFIG_SCOPE,"request-2",RevisionSet.empty(),configAfter,List.of("config.yaml")));
        assertEquals(scopesBefore,lifecycleGenerationCount(invalidated),"Central Config publication leaves impact analysis to the activation coordinator");
        assertEquals(SourceManagementContracts.ActivationState.UNAVAILABLE,lifecycle.activationStatus(CONFIG_SCOPE).state);
    }

    private static int lifecycleGenerationCount(List<?> values) { return values.size(); }

    private Path sourceTree(String revision,String value,boolean packageTree) throws Exception {
        Path root=Files.createDirectories(temp.resolve(revision));
        if(packageTree) {
            write(root,"templates/use.yaml",value);
            write(root,"testdata/cases.yaml",value);
            write(root,"files/query.sql",value);
        } else write(root,"config.yaml",value);
        return root;
    }

    private static void write(Path root,String relative,String value) throws Exception {
        Path file=root.resolve(relative);Files.createDirectories(file.getParent());Files.writeString(file,value,StandardCharsets.UTF_8);
    }

    private static void rewriteArchiveEntry(Path archivePath,String targetPath,String replacement) throws Exception {
        Path rewritten=archivePath.resolveSibling("tampered-snapshot.tmp.zip");
        try(ZipFile source=new ZipFile(archivePath.toFile());OutputStream output=Files.newOutputStream(rewritten);
            ZipOutputStream target=new ZipOutputStream(output)) {
            var entries=source.entries();
            while(entries.hasMoreElements()) {
                ZipEntry entry=entries.nextElement();byte[] bytes;
                if(targetPath.equals(entry.getName()))bytes=replacement.getBytes(StandardCharsets.UTF_8);
                else try(InputStream input=source.getInputStream(entry)){bytes=input.readAllBytes();}
                ZipEntry copied=new ZipEntry(entry.getName());if(entry.getTime()>=0)copied.setTime(entry.getTime());
                target.putNextEntry(copied);target.write(bytes);target.closeEntry();
            }
        }
        Files.move(rewritten,archivePath,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    private static void updateLeaseArchiveDigest(Path leaseRecord,Path archivePath) throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode record=(com.fasterxml.jackson.databind.node.ObjectNode)ServerRuntime.JSON.readTree(leaseRecord.toFile());
        record.put("snapshotArchiveSha256",java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(archivePath))));
        Files.write(leaseRecord,ServerRuntime.JSON.writeValueAsBytes(record));
    }

    private static void deleteTree(Path root) throws Exception {
        if(!Files.exists(root,java.nio.file.LinkOption.NOFOLLOW_LINKS))return;
        try(var paths=Files.walk(root)) {
            for(Path path:paths.sorted(java.util.Comparator.reverseOrder()).toList())Files.deleteIfExists(path);
        }
    }

    private static RevisionSet revisions(Path packageRoot,Path configRoot) {
        return new RevisionSet(
                RevisionIdentity.of(RevisionKind.PACKAGE_REGISTRATION,PACKAGE_ID,"registry-1"),
                RevisionIdentity.of(RevisionKind.BUSINESS_SOURCE,PACKAGE_ID,packageRoot.getFileName().toString()),
                null,
                RevisionIdentity.of(RevisionKind.PACKAGE_MANIFEST,PACKAGE_ID,"a".repeat(64)),
                RevisionIdentity.of(RevisionKind.CONFIG_SOURCE,CONFIG_SCOPE,configRoot.getFileName().toString()),
                RevisionIdentity.of(RevisionKind.EFFECTIVE_CONFIG,"p@SIT","b".repeat(64)),
                new RevisionIdentity(RevisionKind.ENVIRONMENT,"SIT",PACKAGE_ID,"b".repeat(64)),
                RevisionIdentity.of(RevisionKind.ENGINE_SCHEMA,"embedded-engine-schema","c".repeat(64)),
                null,
                RevisionIdentity.of(RevisionKind.PACKAGE_SOURCE,PACKAGE_ID,packageRoot.getFileName().toString()),
                RevisionIdentity.of(RevisionKind.EXECUTION_REVISION,"p@SIT","d".repeat(64)));
    }
}
