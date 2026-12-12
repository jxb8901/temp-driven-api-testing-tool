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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManagedWorkerSourceResolverTest {
    private static final Instant NOW=Instant.parse("2026-12-11T23:00:00Z");
    private static final Instant EXPIRY=Instant.parse("2026-12-12T00:00:00Z");
    private static final List<String> PACKAGE_PATHS=List.of("templates/use.yaml","tools/runner.sh");
    private static final List<String> CONFIG_PATHS=List.of("config.yaml");

    @TempDir Path temp;

    @Test void resolvesOwnedRootsAfterApprovalExpiryAndRefusesManagedDirectDispatch() throws Exception {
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
        IOException refused=assertThrows(IOException.class,()->ManagedWorkerSourceResolver.prepareDispatch(
                store,handoff,approval,intentDigest,h2,List.of("/bin/echo","synthetic"),output));
        assertTrue(refused.getMessage().contains("Managed-direct Worker dispatch is unavailable"));
        assertTrue(refused.getMessage().contains("trusted Job ownership"));
        assertTrue(refused.getMessage().contains("managed-store confidentiality"));
        assertTrue(refused.getMessage().contains("per-Job output"));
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
                store,ManagedWorkerSourceHandoff.from(candidate),approval,intentDigest,h2,
                List.of("/bin/echo"),sibling));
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
        try(JobSourceClosureStore.StagedSourceTrees staged=JobSourceClosureStore.stageApprovedSourceForVerification(
                approval,fixture.context,store.stagingParent(),fixedClock())) {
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
