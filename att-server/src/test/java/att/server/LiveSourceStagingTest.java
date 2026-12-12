package att.server;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LiveSourceStagingTest {
    private static final Instant NOW=Instant.parse("2026-12-11T23:00:00Z");
    private static final Instant EXPIRY=Instant.parse("2026-12-12T00:00:00Z");
    private static final List<String> PACKAGE_PATHS=List.of("templates/use.yaml","tools/runner.sh");
    private static final List<String> CONFIG_PATHS=List.of("config.yaml");

    @TempDir Path temp;

    @Test void stagesOnlyApprovedFilesPreservesFullModeAndVerifiesTheApproval() throws Exception {
        Fixture fixture=fixture(temp.resolve("normal"));
        Path script=fixture.packageRoot.resolve("tools/runner.sh");
        Set<PosixFilePermission> sourceMode=Set.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,PosixFilePermission.OWNER_EXECUTE,
                PosixFilePermission.GROUP_READ,PosixFilePermission.OTHERS_READ);
        try { Files.setPosixFilePermissions(script,sourceMode); }
        catch(UnsupportedOperationException unsupported) { assumeTrue(false,"Fixture requires POSIX mode support"); }
        Files.writeString(fixture.packageRoot.resolve("unselected.txt"),"do not stage");
        Files.createDirectories(fixture.configRoot.resolve("private"));
        Files.writeString(fixture.configRoot.resolve("private/unused.txt"),"do not stage");

        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture,PACKAGE_PATHS,CONFIG_PATHS,EXPIRY);
        Path stagingParent=Files.createDirectories(temp.resolve("staging-normal"));
        AdvancingClock clock=new AdvancingClock(NOW,Duration.ofSeconds(5));
        Path stagedDirectory;
        try(JobSourceClosureStore.StagedSourceTrees staged=JobSourceClosureStore.stageApprovedSourceForVerification(
                approval,fixture.context,stagingParent,clock)) {
            stagedDirectory=staged.directory;
            assertEquals("name: approved\n",Files.readString(staged.packageRoot.resolve("templates/use.yaml")));
            assertEquals("#!/bin/sh\nexit 0\n",Files.readString(staged.packageRoot.resolve("tools/runner.sh")));
            assertEquals("schemaVersion: att-runtime/v1\nenvironment: SIT\n",
                    Files.readString(staged.configRoot.resolve("config.yaml")));
            assertFalse(Files.exists(staged.packageRoot.resolve("unselected.txt")));
            assertFalse(Files.exists(staged.configRoot.resolve("private/unused.txt")));
            assertEquals(sourceMode,Files.getPosixFilePermissions(staged.packageRoot.resolve("tools/runner.sh")));
            Set<PosixFilePermission> privateDirectoryMode=Set.of(PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,PosixFilePermission.OWNER_EXECUTE);
            assertEquals(privateDirectoryMode,Files.getPosixFilePermissions(staged.directory));
            assertEquals(privateDirectoryMode,Files.getPosixFilePermissions(staged.packageRoot));
            assertDoesNotThrow(()->LiveSourceIdentity.verifyCaptured(approval,staged.packageRoot,
                    staged.configRoot,NOW));
            assertEquals(3,clock.readCount(),"Staging checks the trusted clock before copying, during verification, and before return");
        }
        assertFalse(Files.exists(stagedDirectory),"Closing the disposable capture removes its staging tree");
    }

    @Test void rejectsApprovalThatExpiresDuringCopyAndRemovesFreshStagingTree() throws Exception {
        Fixture fixture=fixture(temp.resolve("expires-during-copy"));
        Instant expiresAt=NOW.plusSeconds(2);
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture,PACKAGE_PATHS,CONFIG_PATHS,expiresAt);
        Path stagingParent=Files.createDirectories(temp.resolve("staging-expires-during-copy"));
        Path unrelated=stagingParent.resolve("keep.txt");
        Files.writeString(unrelated,"leave this sibling alone");
        AdvancingClock clock=new AdvancingClock(NOW,Duration.ofSeconds(1));

        assertThrows(LiveSourceIdentity.StaleLiveSourceException.class,
                ()->JobSourceClosureStore.stageApprovedSourceForVerification(approval,fixture.context,stagingParent,clock));
        assertEquals(3,clock.readCount(),"A fresh expiry check runs after final verification and before return");
        assertEquals("leave this sibling alone",Files.readString(unrelated));
        try(var remaining=Files.list(stagingParent)) { assertEquals(1,remaining.count()); }
    }

    @Test void rejectsChangedApprovedModeAndRemovesPartialStaging() throws Exception {
        Fixture fixture=fixture(temp.resolve("mode-change"));
        Path script=fixture.packageRoot.resolve("tools/runner.sh");
        try { Files.setPosixFilePermissions(script,EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,PosixFilePermission.OWNER_EXECUTE)); }
        catch(UnsupportedOperationException unsupported) { assumeTrue(false,"Fixture requires POSIX mode support"); }
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture,PACKAGE_PATHS,CONFIG_PATHS,EXPIRY);
        Files.setPosixFilePermissions(script,EnumSet.of(PosixFilePermission.OWNER_READ,PosixFilePermission.OWNER_WRITE));
        Path stagingParent=Files.createDirectories(temp.resolve("staging-mode-change"));

        assertThrows(LiveSourceIdentity.StaleLiveSourceException.class,
                ()->JobSourceClosureStore.stageApprovedSourceForVerification(approval,fixture.context,stagingParent,fixedClock()));
        assertDirectoryEmpty(stagingParent);
    }

    @Test void rejectsOversizedSelectedFileBeforeReadingAndRemovesPartialStaging() throws Exception {
        Fixture fixture=fixture(temp.resolve("oversized"));
        Path payload=fixture.packageRoot.resolve("files/oversized.bin");
        Files.createDirectories(payload.getParent());
        Files.write(payload,new byte[]{1});
        List<String> packagePaths=List.of("files/oversized.bin","templates/use.yaml");
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture,packagePaths,CONFIG_PATHS,EXPIRY);
        try(RandomAccessFile file=new RandomAccessFile(payload.toFile(),"rw")) {
            file.setLength(LiveSourceIdentity.MAX_FILE_BYTES+1);
        }
        Path stagingParent=Files.createDirectories(temp.resolve("staging-oversized"));

        assertThrows(IOException.class,
                ()->JobSourceClosureStore.stageApprovedSourceForVerification(approval,fixture.context,stagingParent,fixedClock()));
        assertDirectoryEmpty(stagingParent);
    }

    @Test void rejectsMissingSelectedFileAndRemovesPartialStaging() throws Exception {
        Fixture fixture=fixture(temp.resolve("missing"));
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture,PACKAGE_PATHS,CONFIG_PATHS,EXPIRY);
        Files.delete(fixture.packageRoot.resolve("templates/use.yaml"));
        Path stagingParent=Files.createDirectories(temp.resolve("staging-missing"));

        assertThrows(IOException.class,
                ()->JobSourceClosureStore.stageApprovedSourceForVerification(approval,fixture.context,stagingParent,fixedClock()));
        assertDirectoryEmpty(stagingParent);
    }

    @Test void atomicallyPromotesOneCaptureToPendingDbAndRetainsItAcrossRestartAndQuarantine() throws Exception {
        Fixture fixture=fixture(temp.resolve("promotion-success"));
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture,PACKAGE_PATHS,CONFIG_PATHS,EXPIRY);
        Path managedRoot=temp.resolve("managed-source-store");
        ManagedSourcePromotionStore store=new ManagedSourcePromotionStore(managedRoot);
        Path stagedPath;
        ManagedSourcePromotionStore.FinalizedCandidate candidate;
        try(JobSourceClosureStore.StagedSourceTrees staged=JobSourceClosureStore.stageApprovedSourceForVerification(
                approval,fixture.context,store.stagingParent(),fixedClock())) {
            stagedPath=staged.directory;
            candidate=store.promote("J0123456789ABCDEF",staged,approval,fixture.context,fixedClock());
            assertFalse(Files.exists(stagedPath),"An atomic rename removes the staging name");
            assertTrue(candidate.handle().matches("M[a-f0-9]{32}"));
            assertEquals("J0123456789ABCDEF",candidate.jobId());
            assertEquals(approval.sourceDigest(),candidate.sourceDigest());
            ManagedSourcePromotionStore.ManifestSnapshot manifest=store.inspect(candidate.handle());
            assertEquals(ManagedSourcePromotionStore.State.PENDING_DB,manifest.state());
            assertEquals(candidate.jobId(),manifest.jobId());
            assertEquals(candidate.sourceDigest(),manifest.sourceDigest());
            assertTrue(manifest.managedTreePresent());
            assertEquals(PACKAGE_PATHS,manifest.packageLogicalPaths());
            assertEquals(CONFIG_PATHS,manifest.configLogicalPaths());
        }
        assertFalse(Files.exists(stagedPath),"Closing the old staging handle cannot delete the promoted tree");

        ManagedSourcePromotionStore restarted=new ManagedSourcePromotionStore(managedRoot);
        assertEquals(ManagedSourcePromotionStore.State.PENDING_DB,restarted.inspect(candidate.handle()).state());
        restarted.quarantine(candidate);
        ManagedSourcePromotionStore.ManifestSnapshot quarantined=restarted.inspect(candidate.handle());
        assertEquals(ManagedSourcePromotionStore.State.QUARANTINED,quarantined.state());
        assertTrue(quarantined.managedTreePresent(),"Quarantine retains the candidate for reconciliation");
    }

    @Test void manifestEnumerationReportsCorruptEntryAndPreservesHealthyAndSuspectData() throws Exception {
        Fixture fixture=fixture(temp.resolve("manifest-enumeration"));
        Path managedRoot=temp.resolve("manifest-enumeration-store");
        ManagedSourcePromotionStore store=new ManagedSourcePromotionStore(managedRoot);
        ManagedSourcePromotionStore.FinalizedCandidate suspect=promoteFixture(
                fixture,store,"J0123456789ABCDEF");
        ManagedSourcePromotionStore.FinalizedCandidate healthy=promoteFixture(
                fixture,store,"J1111111111111111");
        Path suspectManifest=managedRoot.resolve("metadata").resolve(suspect.handle()+".json");
        byte[] corruptBytes="{not-json\n".getBytes(StandardCharsets.UTF_8);
        Files.write(suspectManifest,corruptBytes);

        ManagedSourcePromotionStore.ManifestEnumeration enumeration=store.listManifests();

        assertEquals(List.of(healthy.handle()),enumeration.manifests().stream()
                .map(ManagedSourcePromotionStore.ManifestSnapshot::handle).toList());
        assertEquals(1,enumeration.issues().size());
        assertEquals(suspect.handle()+".json",enumeration.issues().get(0).entryName());
        assertEquals(ManagedSourcePromotionStore.ManifestIssueKind.UNREADABLE_OR_INVALID,
                enumeration.issues().get(0).kind());
        assertArrayEquals(corruptBytes,Files.readAllBytes(suspectManifest),
                "Enumeration reports corrupt metadata without modifying or deleting it");
        assertThrows(IOException.class,()->store.inspect(suspect.handle()),
                "An unreadable manifest cannot be inspected as an admissible candidate");
        ManagedSourcePromotionStore.ManifestSnapshot healthyManifest=store.inspect(healthy.handle());
        assertEquals(ManagedSourcePromotionStore.State.PENDING_DB,healthyManifest.state());
        assertTrue(healthyManifest.managedTreePresent());
        assertTrue(Files.isDirectory(managedRoot.resolve("managed").resolve(suspect.handle())),
                "The suspect managed tree is retained for reconciliation");
    }

    @Test void expiryAfterAtomicMoveQuarantinesAndRetainsCandidate() throws Exception {
        Fixture fixture=fixture(temp.resolve("promotion-expiry"));
        Instant expiresAt=NOW.plusSeconds(2);
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture,PACKAGE_PATHS,CONFIG_PATHS,expiresAt);
        ManagedSourcePromotionStore store=new ManagedSourcePromotionStore(temp.resolve("managed-expiry-store"));
        Path stagedPath;
        try(JobSourceClosureStore.StagedSourceTrees staged=JobSourceClosureStore.stageApprovedSourceForVerification(
                approval,fixture.context,store.stagingParent(),fixedClock())) {
            stagedPath=staged.directory;
            assertThrows(LiveSourceIdentity.StaleLiveSourceException.class,
                    ()->store.promote("J0123456789ABCDEF",staged,approval,fixture.context,
                            new AdvancingClock(NOW,Duration.ofSeconds(1))));
        }
        assertFalse(Files.exists(stagedPath),"The staging name has moved even though final approval expired");
        ManagedSourcePromotionStore.ManifestEnumeration enumeration=store.listManifests();
        assertTrue(enumeration.issues().isEmpty());
        List<ManagedSourcePromotionStore.ManifestSnapshot> manifests=enumeration.manifests();
        assertEquals(1,manifests.size());
        assertEquals(ManagedSourcePromotionStore.State.QUARANTINED,manifests.get(0).state());
        assertEquals(approval.sourceDigest(),manifests.get(0).sourceDigest());
        assertTrue(manifests.get(0).managedTreePresent(),"Failed final approval keeps the moved tree for review");
    }

    @Test void refusesPromotionFromOutsideItsPrivateStagingRoot() throws Exception {
        Fixture fixture=fixture(temp.resolve("promotion-outside"));
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture,PACKAGE_PATHS,CONFIG_PATHS,EXPIRY);
        ManagedSourcePromotionStore store=new ManagedSourcePromotionStore(temp.resolve("managed-outside-store"));
        Path outsideParent=Files.createTempDirectory(temp,"outside-managed-staging-");
        Path stagedPath;
        try(JobSourceClosureStore.StagedSourceTrees staged=JobSourceClosureStore.stageApprovedSourceForVerification(
                approval,fixture.context,outsideParent,fixedClock())) {
            stagedPath=staged.directory;
            assertThrows(IOException.class,()->store.promote("J0123456789ABCDEF",staged,approval,
                    fixture.context,fixedClock()));
            assertTrue(Files.exists(stagedPath),"A rejected candidate remains under its caller-owned staging path");
            assertTrue(store.listManifests().manifests().isEmpty());
            assertTrue(store.listManifests().issues().isEmpty());
        }
        assertFalse(Files.exists(stagedPath),"The caller can still clean its unpromoted candidate");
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

    private ManagedSourcePromotionStore.FinalizedCandidate promoteFixture(Fixture fixture,
            ManagedSourcePromotionStore store,String jobId) throws Exception {
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(
                fixture,PACKAGE_PATHS,CONFIG_PATHS,EXPIRY);
        try(JobSourceClosureStore.StagedSourceTrees staged=JobSourceClosureStore.stageApprovedSourceForVerification(
                approval,fixture.context,store.stagingParent(),fixedClock())) {
            return store.promote(jobId,staged,approval,fixture.context,fixedClock());
        }
    }

    private static LiveSourceIdentity.ValidatedExecutionIdentity approval(Fixture fixture,List<String> packagePaths,
            List<String> configPaths,Instant expiresAt) throws IOException {
        String digest=LiveSourceIdentity.sourceDigest(fixture.context,packagePaths,configPaths);
        ObjectNode definition=ServerRuntime.JSON.createObjectNode();
        definition.put("command","RUN");
        return LiveSourceIdentity.bind(fixture.context,"operator",definition,expiresAt,
                packagePaths,configPaths,digest,digest);
    }

    private static void assertDirectoryEmpty(Path directory) throws IOException {
        try(var children=Files.list(directory)) { assertFalse(children.findAny().isPresent()); }
    }

    private static Clock fixedClock() { return Clock.fixed(NOW,ZoneOffset.UTC); }

    private static final class AdvancingClock extends Clock {
        private Instant next;
        private final Duration step;
        private final ZoneId zone;
        private int reads;

        AdvancingClock(Instant first,Duration step) { this(first,step,ZoneOffset.UTC); }

        private AdvancingClock(Instant first,Duration step,ZoneId zone) {
            this.next=first;
            this.step=step;
            this.zone=zone;
        }

        @Override public ZoneId getZone() { return zone; }

        @Override public Clock withZone(ZoneId zone) { return new AdvancingClock(next,step,zone); }

        @Override public Instant instant() {
            Instant value=next;
            next=next.plus(step);
            reads++;
            return value;
        }

        int readCount() { return reads; }
    }

    private record Fixture(Path packageRoot,Path configRoot,Path config,ResolvedLiveSourceContext context) { }
}
