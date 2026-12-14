package att.server;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManagedWorkerSourceResolverTest {
    private static final Instant NOW=Instant.parse("2026-12-11T23:00:00Z");
    private static final Instant EXPIRY=Instant.parse("2026-12-12T00:00:00Z");
    private static final List<String> PACKAGE_PATHS=List.of("templates/use.yaml","tools/runner.sh");
    private static final List<String> CONFIG_PATHS=List.of("config.yaml");

    @TempDir Path temp;

    @Test void resolvesOwnedRootsAfterApprovalExpiryAndPreparesManagedDispatch() throws Exception {
        Fixture fixture=fixture(temp.resolve("owned-resolver"));
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture);
        ManagedSourcePromotionStore store=new ManagedSourcePromotionStore(temp.resolve("owned-store"));
        ManagedSourcePromotionStore.FinalizedCandidate candidate=promote(fixture,store,approval);
        String intentDigest="d".repeat(64);
        ManagedSourcePromotionStore.DurableOwnershipPort h2=boundAfterFirstRead();
        store.acknowledgeOwnership(candidate,approval,fixture.context,intentDigest,fixedClock(),h2);
        ManagedWorkerSourceHandoff handoff=ManagedWorkerSourceHandoff.from(candidate);

        Files.writeString(fixture.packageRoot.resolve("templates/use.yaml"),"name: changed live source\n");
        ManagedWorkerSourceResolver.ResolvedManagedWorkerSource resolved=ManagedWorkerSourceResolver.resolve(
                store,handoff,approval,intentDigest,h2);

        assertEquals(store.storeRoot().resolve("managed").resolve(candidate.handle()).toRealPath(),
                resolved.managedTree());
        assertEquals(resolved.managedTree().resolve("package"),resolved.packageRoot());
        assertEquals(resolved.managedTree().resolve("config"),resolved.configRoot());
        assertEquals("name: approved\n",Files.readString(resolved.packageRoot().resolve("templates/use.yaml")));
        assertEquals("schemaVersion: att-runtime/v1\nenvironment: SIT\n",Files.readString(resolved.configPath()));

        Path output=Files.createDirectories(temp.resolve("owned-output"));
        att.server.api.WorkerRequest request=request(candidate);
        // Absent revision is populated from the durable source digest, but only
        // after the isolated command builds successfully.
        request.setExpectedExecutionRevisionDigest(null);
        request.sourceSnapshotArchivePath="/legacy/archive.zip";
        if (!System.getProperty("os.name","").toLowerCase(java.util.Locale.ROOT).contains("linux")) {
            // Managed dispatch fails closed where no confidential OS boundary exists yet,
            // and the request must not be half-populated as a v3 envelope.
            assertThrows(IOException.class,()->ManagedWorkerSourceResolver.prepareDispatch(
                    store,handoff,approval,intentDigest,h2,request,
                    List.of("/bin/echo","synthetic"),output,protectedRoots(fixture)));
            assertEquals(null,request.managedSourceHandle);
            assertEquals(null,request.expectedExecutionRevisionDigest);
            return;
        }
        ManagedWorkerSourceResolver.PreparedManagedDispatch prepared=
                ManagedWorkerSourceResolver.prepareDispatch(
                        store,handoff,approval,intentDigest,h2,request,
                        List.of("/bin/echo","synthetic"),output,protectedRoots(fixture));
        List<String> command=prepared.command();
        assertTrue(command.get(0).endsWith("bwrap"),command.toString());
        assertTrue(command.contains("--tmpfs")&&command.contains("/"),command.toString());
        assertFalse(command.contains("--ro-bind")&&command.indexOf("--ro-bind")<command.indexOf("--tmpfs"),
                command.toString());
        // lastIndexOf: the mount destination also appears as the preceding --dir argument.
        int sourceMount=command.lastIndexOf("/att-managed-source");
        assertTrue(sourceMount>1&&"--ro-bind".equals(command.get(sourceMount-2))
                &&resolved.managedTree().toString().equals(command.get(sourceMount-1)),command.toString());
        int outputMount=command.lastIndexOf("/att-output");
        assertTrue(outputMount>1&&"--bind".equals(command.get(outputMount-2))
                &&output.toRealPath().toString().equals(command.get(outputMount-1)),command.toString());
        assertTrue(command.contains("-Datt.worker.managed-source.isolated=os-read-only-v1"),command.toString());
        assertTrue(command.contains("-Datt.worker.managed-source.root=/att-managed-source"),command.toString());
        assertEquals(att.server.api.WorkerRequest.MANAGED_SOURCE_PROTOCOL,request.protocolVersion);
        assertEquals(candidate.handle(),request.managedSourceHandle);
        assertEquals(candidate.sourceDigest(),request.managedSourceDigest);
        assertEquals(candidate.filePlansSha256(),request.managedFilePlansSha256);
        // Managed v3 revision is the approved mounted source digest, in both fields.
        assertEquals(candidate.sourceDigest(),request.expectedExecutionRevisionDigest);
        assertEquals(candidate.sourceDigest(),request.expectedRevisionDigest);
        assertEquals("/att-managed-source/package",request.packageRoot);
        assertEquals("/att-managed-source/config/config.yaml",request.config);
        assertEquals("/att-output",request.outputDirectory);
        assertEquals("pkg",request.registeredPackageId);
        assertEquals(null,request.sourceSnapshotArchivePath);
    }

    @Test void dispatchRejectsRevisionOtherThanOwnedClosureDigest() throws Exception {
        Fixture fixture=fixture(temp.resolve("dispatch-gates"));
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture);
        ManagedSourcePromotionStore store=new ManagedSourcePromotionStore(temp.resolve("dispatch-gates-store"));
        ManagedSourcePromotionStore.FinalizedCandidate candidate=promote(fixture,store,approval);
        String intentDigest="d".repeat(64);
        ManagedSourcePromotionStore.DurableOwnershipPort h2=boundAfterFirstRead();
        store.acknowledgeOwnership(candidate,approval,fixture.context,intentDigest,fixedClock(),h2);
        Path output=Files.createDirectories(temp.resolve("dispatch-gates-output"));

        // The legacy Package index revision is not the managed v3 revision: a request
        // carrying it is rejected rather than silently overwritten with the source digest.
        att.server.api.WorkerRequest legacyRevision=request(candidate);
        legacyRevision.setExpectedExecutionRevisionDigest("a".repeat(64));
        IOException revisionFailure=assertThrows(IOException.class,
                ()->ManagedWorkerSourceResolver.prepareDispatch(store,
                        ManagedWorkerSourceHandoff.from(candidate),approval,intentDigest,h2,legacyRevision,
                        List.of("/bin/echo"),output,protectedRoots(fixture)));
        assertEquals("Managed Worker request identity does not match durable ownership",
                revisionFailure.getMessage());
        assertEquals(null,legacyRevision.managedSourceHandle);
        assertEquals("a".repeat(64),legacyRevision.expectedExecutionRevisionDigest);

        att.server.api.WorkerRequest legacyAlias=request(candidate);
        legacyAlias.setExpectedExecutionRevisionDigest(null);
        legacyAlias.expectedRevisionDigest="a".repeat(64);
        IOException aliasFailure=assertThrows(IOException.class,
                ()->ManagedWorkerSourceResolver.prepareDispatch(store,
                        ManagedWorkerSourceHandoff.from(candidate),approval,intentDigest,h2,legacyAlias,
                        List.of("/bin/echo"),output,protectedRoots(fixture)));
        assertEquals("Managed Worker request identity does not match durable ownership",
                aliasFailure.getMessage());
        assertEquals(null,legacyAlias.managedSourceHandle);

        att.server.api.WorkerRequest otherJob=request(candidate);
        otherJob.jobId="J0123456789ABCDE0";
        IOException jobFailure=assertThrows(IOException.class,
                ()->ManagedWorkerSourceResolver.prepareDispatch(store,
                        ManagedWorkerSourceHandoff.from(candidate),approval,intentDigest,h2,otherJob,
                        List.of("/bin/echo"),output,protectedRoots(fixture)));
        assertEquals("Managed Worker handoff does not belong to this Job",jobFailure.getMessage());

        att.server.api.WorkerRequest forged=request(candidate);
        forged.managedFilePlansSha256="e".repeat(64);
        IOException identityFailure=assertThrows(IOException.class,
                ()->ManagedWorkerSourceResolver.prepareDispatch(store,
                        ManagedWorkerSourceHandoff.from(candidate),approval,intentDigest,h2,forged,
                        List.of("/bin/echo"),output,protectedRoots(fixture)));
        assertEquals("Managed Worker request identity does not match durable ownership",
                identityFailure.getMessage());
        assertEquals("e".repeat(64),forged.managedFilePlansSha256);
    }

    @Test void recordedAbsentFilePlansCannotDispatch() throws Exception {
        Fixture fixture=fixture(temp.resolve("absent-dispatch"));
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture);
        ManagedSourcePromotionStore store=new ManagedSourcePromotionStore(temp.resolve("absent-dispatch-store"));
        ManagedSourcePromotionStore.FinalizedCandidate candidate;
        try(JobSourceClosureStore.StagedSourceTrees staged=JobSourceClosureStore.stageApprovedSourceForVerification(
                approval,fixture.context,store.stagingParent(),null,fixedClock())) {
            candidate=store.promote("J0123456789ABCDEF",staged,approval,fixture.context,fixedClock());
        }
        String intentDigest="d".repeat(64);
        ManagedSourcePromotionStore.DurableOwnershipPort h2=boundAfterFirstRead();
        store.acknowledgeOwnership(candidate,approval,fixture.context,intentDigest,fixedClock(),h2);
        Path output=Files.createDirectories(temp.resolve("absent-dispatch-output"));
        att.server.api.WorkerRequest request=request(candidate);

        IOException failure=assertThrows(IOException.class,
                ()->ManagedWorkerSourceResolver.prepareDispatch(store,
                        ManagedWorkerSourceHandoff.from(candidate),approval,intentDigest,h2,request,
                        List.of("/bin/echo"),output,protectedRoots(fixture)));
        assertEquals("Managed Worker dispatch requires approved compiled file plans",failure.getMessage());
        assertEquals(null,request.managedSourceHandle);
    }

    @Test void pendingDbCaptureCannotBeResolvedOrDispatched() throws Exception {
        Fixture fixture=fixture(temp.resolve("pending-resolver"));
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture);
        ManagedSourcePromotionStore store=new ManagedSourcePromotionStore(temp.resolve("pending-store"));
        ManagedSourcePromotionStore.FinalizedCandidate candidate=promote(fixture,store,approval);
        ManagedWorkerSourceHandoff handoff=ManagedWorkerSourceHandoff.from(candidate);

        IOException failure=assertThrows(IOException.class,()->ManagedWorkerSourceResolver.resolve(
                store,handoff,approval,"d".repeat(64),boundAfterFirstRead()));
        assertEquals("Managed-source ownership is not durably acknowledged",failure.getMessage());
        assertEquals(ManagedSourcePromotionStore.State.PENDING_DB,store.inspect(candidate.handle()).state());
    }

    @Test void realH2OwnedJobResolvesWithoutLiveSourceFallback() throws Exception {
        Fixture fixture=fixture(temp.resolve("h2-resolver"));
        ObjectNode definition=runDefinition();
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture,definition);
        ManagedSourcePromotionStore store=new ManagedSourcePromotionStore(temp.resolve("h2-store"));
        ManagedSourcePromotionStore.FinalizedCandidate candidate=promote(fixture,store,approval);
        try(JobStore jobs=jobStore(temp.resolve("h2-data"))) {
            Job job=ownedJob(candidate.jobId(),approval,definition);
            String intentDigest=JobStore.prepareSourceOwnershipAdmission(job,summaryJson()).digest();
            ManagedSourceJobOwnershipAdapter h2=new ManagedSourceJobOwnershipAdapter(
                    jobs,job,summaryJson(),approval);
            store.acknowledgeOwnership(candidate,approval,fixture.context,intentDigest,fixedClock(),h2);

            Files.writeString(fixture.packageRoot.resolve("templates/use.yaml"),"name: live drift\n");
            ManagedWorkerSourceResolver.ResolvedManagedWorkerSource resolved=ManagedWorkerSourceResolver.resolve(
                    store,ManagedWorkerSourceHandoff.from(candidate),approval,intentDigest,h2);
            assertEquals("name: approved\n",Files.readString(resolved.packageRoot().resolve("templates/use.yaml")));
            var ownership=jobs.sourceOwnership(candidate.jobId());
            assertEquals(JobSourceSnapshotOwnership.LookupState.BOUND,ownership.state());
            assertEquals(ManagedSourcePromotionStore.State.OWNED,store.inspect(candidate.handle()).state());
            var durable=ownership.binding().source();
            assertEquals(durable.handle(),resolved.handoff().handle());
            assertEquals(durable.sourceDigest(),resolved.handoff().sourceDigest());
            att.exec.ManagedSourceDigest.verify(approval.packageId(),resolved.packageRoot(),resolved.configRoot(),
                    resolved.configPath(),durable.sourceDigest());
            assertThrows(IOException.class,()->att.exec.ManagedSourceDigest.verify(approval.packageId(),
                    fixture.packageRoot,resolved.configRoot(),resolved.configPath(),durable.sourceDigest()));
        }
    }

    @Test void outputInsideTheManagedStoreIsRejectedBeforeIsolationPlanning() throws Exception {
        Fixture fixture=fixture(temp.resolve("store-output"));
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture);
        ManagedSourcePromotionStore store=new ManagedSourcePromotionStore(temp.resolve("store-output-root"));
        ManagedSourcePromotionStore.FinalizedCandidate candidate=promote(fixture,store,approval);
        String intentDigest="d".repeat(64);
        ManagedSourcePromotionStore.DurableOwnershipPort h2=boundAfterFirstRead();
        store.acknowledgeOwnership(candidate,approval,fixture.context,intentDigest,fixedClock(),h2);
        Path sibling=Files.createDirectories(store.storeRoot().resolve("managed").resolve("other-job-output"));

        IOException failure=assertThrows(IOException.class,()->ManagedWorkerSourceResolver.prepareDispatch(
                store,ManagedWorkerSourceHandoff.from(candidate),approval,intentDigest,h2,request(candidate),
                List.of("/bin/echo"),sibling,protectedRoots(fixture)));
        assertEquals("Worker output overlaps the managed store or owned source tree",failure.getMessage());
    }

    @Test void tamperedOwnedCaptureFailsClosedWithoutUsingLiveRoots() throws Exception {
        Fixture fixture=fixture(temp.resolve("tampered-resolver"));
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture);
        ManagedSourcePromotionStore store=new ManagedSourcePromotionStore(temp.resolve("tampered-store"));
        ManagedSourcePromotionStore.FinalizedCandidate candidate=promote(fixture,store,approval);
        String intentDigest="d".repeat(64);
        ManagedSourcePromotionStore.DurableOwnershipPort h2=boundAfterFirstRead();
        store.acknowledgeOwnership(candidate,approval,fixture.context,intentDigest,fixedClock(),h2);
        Files.writeString(store.ownedManagedTree(candidate.handle()).resolve("package/templates/use.yaml"),
                "tampered accepted capture\n");

        assertThrows(IOException.class,()->ManagedWorkerSourceResolver.resolve(
                store,ManagedWorkerSourceHandoff.from(candidate),approval,intentDigest,h2));
        assertEquals("name: approved\n",Files.readString(fixture.packageRoot.resolve("templates/use.yaml")));
    }

    private static att.server.api.WorkerRequest request(
            ManagedSourcePromotionStore.FinalizedCandidate candidate) {
        att.server.api.WorkerRequest request=new att.server.api.WorkerRequest();
        request.jobId=candidate.jobId();
        request.command="run";
        // As assembled by ownedCaseRunRequest: managed v3 revision is the source digest.
        request.setExpectedExecutionRevisionDigest(candidate.sourceDigest());
        return request;
    }

    private att.exec.SourceSnapshotIsolation.ProtectedRoots protectedRoots(Fixture fixture) {
        return new att.exec.SourceSnapshotIsolation.ProtectedRoots(
                temp,List.of(fixture.packageRoot.getParent()),fixture.configRoot,temp);
    }

    private Fixture fixture(Path root) throws IOException {
        Path packageRoot=Files.createDirectories(root.resolve("package"));
        Files.createDirectories(packageRoot.resolve("templates"));
        Files.writeString(packageRoot.resolve("templates/use.yaml"),"name: approved\n");
        Files.createDirectories(packageRoot.resolve("tools"));
        Files.writeString(packageRoot.resolve("tools/runner.sh"),"#!/bin/sh\nexit 0\n");
        Path configRoot=Files.createDirectories(root.resolve("config"));
        Path config=configRoot.resolve("config.yaml");
        Files.writeString(config,"schemaVersion: att-runtime/v1\nenvironment: SIT\n");
        ResolvedLiveSourceContext context=new ResolvedLiveSourceContext("pkg",packageRoot,"registry-1",9,
                configRoot,config,"SIT",null,"4.7.0","commit-a","schema-a");
        return new Fixture(packageRoot,configRoot,config,context);
    }

    private ManagedSourcePromotionStore.FinalizedCandidate promote(Fixture fixture,
            ManagedSourcePromotionStore store,LiveSourceIdentity.ValidatedExecutionIdentity approval)
            throws Exception {
        byte[] plans=att.template.FileExpressionResolver.FileExpressionSnapshot.empty(fixture.packageRoot)
                .encodeApprovedReferences();
        try(JobSourceClosureStore.StagedSourceTrees staged=JobSourceClosureStore.stageApprovedSourceForVerification(
                approval,fixture.context,store.stagingParent(),plans,fixedClock())) {
            return store.promote("J0123456789ABCDEF",staged,approval,fixture.context,fixedClock());
        }
    }

    private static ManagedSourcePromotionStore.DurableOwnershipPort boundAfterFirstRead() {
        AtomicInteger readCalls=new AtomicInteger();
        return new ManagedSourcePromotionStore.DurableOwnershipPort() {
            @Override public ManagedSourcePromotionStore.DurableOwnershipLookup lookup(
                    ManagedSourcePromotionStore.OwnershipIntent intent) {
                if(readCalls.getAndIncrement()==0)
                    return new ManagedSourcePromotionStore.DurableOwnershipLookup(
                            ManagedSourcePromotionStore.DurableOwnershipState.ABSENT_CONFIRMED,null);
                return boundLookup(intent);
            }
            @Override public ManagedSourcePromotionStore.DurableOwnershipLookup commitIfAbsentAndReadBound(
                    ManagedSourcePromotionStore.OwnershipIntent intent) {
                return boundLookup(intent);
            }
        };
    }

    private static ManagedSourcePromotionStore.DurableOwnershipLookup boundLookup(
            ManagedSourcePromotionStore.OwnershipIntent intent) {
        return new ManagedSourcePromotionStore.DurableOwnershipLookup(
                ManagedSourcePromotionStore.DurableOwnershipState.BOUND,
                new ManagedSourcePromotionStore.DurableOwnershipProof(intent.jobId(),intent.handle(),
                        intent.sourceDigest(),intent.admissionIntentDigest(),intent.executionFingerprint(),
                        intent.definitionDigest(),intent.filePlansSha256(),intent.filePlansSize()));
    }

    private JobStore jobStore(Path data) throws Exception {
        Path packages=Files.createDirectories(temp.resolve("job-packages-"+data.getFileName()));
        Path file=temp.resolve("server-"+data.getFileName()+".yaml");
        Files.writeString(file,"server:\n  dataDir: '"+data+"'\nworkers: {}\npackages:\n  allowedRoots: ['"+packages+"']\n  entries: {p: '"+packages+"'}\n");
        return new JobStore(ServerConfig.load(file));
    }

    private static Job ownedJob(String jobId,LiveSourceIdentity.ValidatedExecutionIdentity approval,
                                ObjectNode definition) throws Exception {
        att.server.api.WorkerRequest request=new att.server.api.WorkerRequest();
        request.command="run";
        request.environment=approval.environment();
        request.caseIds=java.util.List.of("suite.C1");
        Job job=new Job(jobId,"run","pkg",approval.principal(),request,
                new JobEvents(Files.createTempFile("managed-worker-events-",".jsonl"),32));
        job.executionSpec=new JobExecutionSpec(definition,"a".repeat(64),null).json();
        return job;
    }

    private static ObjectNode runDefinition() {
        ObjectNode definition=ServerRuntime.JSON.createObjectNode();
        definition.put("schemaVersion",RunDefinition.VERSION);
        definition.put("executionType","run");
        definition.put("packageId","pkg");
        definition.putObject("selection").putArray("caseIds").add("suite.C1");
        return definition;
    }

    private static String summaryJson() { return "{\"environment\":\"SIT\"}"; }

    private static LiveSourceIdentity.ValidatedExecutionIdentity approval(Fixture fixture) throws IOException {
        ObjectNode definition=ServerRuntime.JSON.createObjectNode();
        definition.put("command","RUN");
        return approval(fixture,definition);
    }

    private static LiveSourceIdentity.ValidatedExecutionIdentity approval(Fixture fixture,ObjectNode definition)
            throws IOException {
        String digest=LiveSourceIdentity.sourceDigest(fixture.context,PACKAGE_PATHS,CONFIG_PATHS);
        return LiveSourceIdentity.bind(fixture.context,"operator",definition,EXPIRY,
                PACKAGE_PATHS,CONFIG_PATHS,digest,digest);
    }

    private static Clock fixedClock() { return Clock.fixed(NOW,ZoneOffset.UTC); }

    private record Fixture(Path packageRoot,Path configRoot,Path config,ResolvedLiveSourceContext context) { }
}
