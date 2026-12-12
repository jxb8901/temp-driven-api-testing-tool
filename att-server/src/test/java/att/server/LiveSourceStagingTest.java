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
import java.util.concurrent.atomic.AtomicInteger;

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

    @Test void readsLegacyPendingManifestAndUpgradesItWithoutInventingOwnership() throws Exception {
        Fixture fixture=fixture(temp.resolve("legacy-pending-manifest"));
        Path managedRoot=temp.resolve("legacy-pending-store");
        ManagedSourcePromotionStore store=new ManagedSourcePromotionStore(managedRoot);
        ManagedSourcePromotionStore.FinalizedCandidate candidate=promoteFixture(
                fixture,store,"J0123456789ABCDEF");
        Path manifestPath=managedRoot.resolve("metadata").resolve(candidate.handle()+".json");
        ObjectNode legacy=(ObjectNode)ServerRuntime.JSON.readTree(Files.readAllBytes(manifestPath));
        legacy.put("schemaVersion","att-managed-source-promotion/v1");
        legacy.remove("admissionIntentDigest");
        Files.write(manifestPath,ServerRuntime.JSON.writeValueAsBytes(legacy));

        assertEquals(ManagedSourcePromotionStore.State.PENDING_DB,store.inspect(candidate.handle()).state());
        store.quarantine(candidate);
        ManagedSourcePromotionStore.ManifestSnapshot quarantined=store.inspect(candidate.handle());
        assertEquals(ManagedSourcePromotionStore.State.QUARANTINED,quarantined.state());
        assertTrue(quarantined.admissionIntentDigest()==null);
        ObjectNode upgraded=(ObjectNode)ServerRuntime.JSON.readTree(Files.readAllBytes(manifestPath));
        assertEquals(ManagedSourcePromotionStore.MANIFEST_VERSION,upgraded.path("schemaVersion").asText());
        assertTrue(Files.isDirectory(managedRoot.resolve("managed").resolve(candidate.handle())),
                "Legacy pending data remains retained during metadata upgrade");
    }

    @Test void ownedIntegrityUsesExactBoundIdentityAndRemainsVerifiableAfterApprovalExpiry() throws Exception {
        Fixture fixture=fixture(temp.resolve("owned-integrity-after-expiry"));
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture,PACKAGE_PATHS,CONFIG_PATHS,EXPIRY);
        Path managedRoot=temp.resolve("owned-integrity-store");
        ManagedSourcePromotionStore store=new ManagedSourcePromotionStore(managedRoot);
        ManagedSourcePromotionStore.FinalizedCandidate candidate=promoteFixture(
                fixture,store,"J0123456789ABCDEF");
        String intentDigest="d".repeat(64);
        AtomicInteger commitCalls=new AtomicInteger();
        AtomicInteger readCalls=new AtomicInteger();
        ManagedSourcePromotionStore.DurableOwnershipPort h2=new ManagedSourcePromotionStore.DurableOwnershipPort() {
            @Override public ManagedSourcePromotionStore.DurableOwnershipLookup lookup(
                    ManagedSourcePromotionStore.OwnershipIntent intent) {
                if(readCalls.incrementAndGet()==1)
                    return new ManagedSourcePromotionStore.DurableOwnershipLookup(
                            ManagedSourcePromotionStore.DurableOwnershipState.ABSENT_CONFIRMED,null);
                return boundLookup(intent);
            }
            @Override public ManagedSourcePromotionStore.DurableOwnershipLookup commitIfAbsentAndReadBound(
                    ManagedSourcePromotionStore.OwnershipIntent intent) {
                commitCalls.incrementAndGet();
                return boundLookup(intent);
            }
        };

        ManagedSourcePromotionStore.OwnershipAcknowledgement acknowledgement=store.acknowledgeOwnership(
                candidate,approval,intentDigest,fixedClock(),h2);
        assertEquals(candidate.handle(),acknowledgement.intent().handle());
        ManagedSourcePromotionStore.ManifestSnapshot owned=store.inspect(candidate.handle());
        assertEquals(ManagedSourcePromotionStore.State.OWNED,owned.state());
        assertEquals(intentDigest,owned.admissionIntentDigest());
        assertEquals(1,commitCalls.get());
        assertEquals(1,readCalls.get());

        Files.writeString(fixture.packageRoot.resolve("templates/use.yaml"),"name: changed live source\n");
        assertDoesNotThrow(()->store.verifyOwnedCapture(candidate,approval,intentDigest,h2),
                "An accepted capture remains verifiable after approval expiry and live-source drift");
        assertEquals(2,readCalls.get());
        assertDoesNotThrow(()->store.acknowledgeOwnership(candidate,approval,intentDigest,
                        Clock.fixed(EXPIRY,ZoneOffset.UTC),h2),
                "An existing OWNED row can be read back after approval expiry without a second admission");
        assertEquals(1,commitCalls.get(),"An OWNED retry never repeats the Job admission transaction");
        assertEquals(3,readCalls.get());

        Path capturedFile=managedRoot.resolve("managed").resolve(candidate.handle())
                .resolve("package/templates/use.yaml");
        Files.writeString(capturedFile,"tampered accepted capture\n");
        assertThrows(LiveSourceIdentity.StaleLiveSourceException.class,
                ()->store.verifyOwnedCapture(candidate,approval,intentDigest,h2),
                "Owned verification still enforces captured bytes and modes");
    }

    @Test void expiredPendingCandidateCannotReachH2OwnershipCommit() throws Exception {
        Fixture fixture=fixture(temp.resolve("expired-pending-candidate"));
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture,PACKAGE_PATHS,CONFIG_PATHS,EXPIRY);
        ManagedSourcePromotionStore store=new ManagedSourcePromotionStore(temp.resolve("expired-pending-store"));
        ManagedSourcePromotionStore.FinalizedCandidate candidate=promoteFixture(
                fixture,store,"J0123456789ABCDEF");
        AtomicInteger commitCalls=new AtomicInteger();
        AtomicInteger lookupCalls=new AtomicInteger();
        ManagedSourcePromotionStore.DurableOwnershipPort h2=new ManagedSourcePromotionStore.DurableOwnershipPort() {
            @Override public ManagedSourcePromotionStore.DurableOwnershipLookup lookup(
                    ManagedSourcePromotionStore.OwnershipIntent intent) {
                lookupCalls.incrementAndGet();
                return new ManagedSourcePromotionStore.DurableOwnershipLookup(
                        ManagedSourcePromotionStore.DurableOwnershipState.ABSENT_CONFIRMED,null);
            }
            @Override public ManagedSourcePromotionStore.DurableOwnershipLookup commitIfAbsentAndReadBound(
                    ManagedSourcePromotionStore.OwnershipIntent intent) {
                commitCalls.incrementAndGet();
                return boundLookup(intent);
            }
        };

        assertThrows(LiveSourceIdentity.StaleLiveSourceException.class,
                ()->store.acknowledgeOwnership(candidate,approval,"e".repeat(64),
                        Clock.fixed(EXPIRY,ZoneOffset.UTC),h2));
        assertEquals(1,lookupCalls.get());
        assertEquals(0,commitCalls.get(),"Expired first admission must be rejected before the H2 callback");
        assertEquals(ManagedSourcePromotionStore.State.PENDING_DB,store.inspect(candidate.handle()).state());
    }

    @Test void rejectsH2OwnershipProofForAnotherExecutionDefinition() throws Exception {
        Fixture fixture=fixture(temp.resolve("different-definition-proof"));
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture,PACKAGE_PATHS,CONFIG_PATHS,EXPIRY);
        ManagedSourcePromotionStore store=new ManagedSourcePromotionStore(temp.resolve("different-definition-store"));
        ManagedSourcePromotionStore.FinalizedCandidate candidate=promoteFixture(
                fixture,store,"J0123456789ABCDEF");
        ManagedSourcePromotionStore.DurableOwnershipPort h2=new ManagedSourcePromotionStore.DurableOwnershipPort() {
            @Override public ManagedSourcePromotionStore.DurableOwnershipLookup lookup(
                    ManagedSourcePromotionStore.OwnershipIntent intent) {
                return new ManagedSourcePromotionStore.DurableOwnershipLookup(
                        ManagedSourcePromotionStore.DurableOwnershipState.ABSENT_CONFIRMED,null);
            }
            @Override public ManagedSourcePromotionStore.DurableOwnershipLookup commitIfAbsentAndReadBound(
                    ManagedSourcePromotionStore.OwnershipIntent intent) {
                String wrongDefinition=firstHex(intent.definitionDigest())=='a'
                        ? "b"+intent.definitionDigest().substring(1) : "a"+intent.definitionDigest().substring(1);
                return new ManagedSourcePromotionStore.DurableOwnershipLookup(
                        ManagedSourcePromotionStore.DurableOwnershipState.BOUND,
                        new ManagedSourcePromotionStore.DurableOwnershipProof(intent.jobId(),intent.handle(),
                                intent.sourceDigest(),intent.admissionIntentDigest(),intent.executionFingerprint(),
                                wrongDefinition));
            }
        };

        assertThrows(IOException.class,()->store.acknowledgeOwnership(candidate,approval,"f".repeat(64),
                fixedClock(),h2));
        assertEquals(ManagedSourcePromotionStore.State.PENDING_DB,store.inspect(candidate.handle()).state());
        assertTrue(store.inspect(candidate.handle()).managedTreePresent(),"A mismatched H2 proof never releases its tree");
    }

    @Test void recoversAlreadyBoundH2OwnershipAfterExpiryWithoutRepeatingAdmission() throws Exception {
        Fixture fixture=fixture(temp.resolve("lost-ack-recovery"));
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture,PACKAGE_PATHS,CONFIG_PATHS,EXPIRY);
        ManagedSourcePromotionStore store=new ManagedSourcePromotionStore(temp.resolve("lost-ack-store"));
        ManagedSourcePromotionStore.FinalizedCandidate candidate=promoteFixture(
                fixture,store,"J0123456789ABCDEF");
        AtomicInteger commitCalls=new AtomicInteger();
        ManagedSourcePromotionStore.DurableOwnershipPort h2=new ManagedSourcePromotionStore.DurableOwnershipPort() {
            @Override public ManagedSourcePromotionStore.DurableOwnershipLookup lookup(
                    ManagedSourcePromotionStore.OwnershipIntent intent) {
                return boundLookup(intent); // Simulates an H2 commit before its store acknowledgement was lost.
            }
            @Override public ManagedSourcePromotionStore.DurableOwnershipLookup commitIfAbsentAndReadBound(
                    ManagedSourcePromotionStore.OwnershipIntent intent) {
                commitCalls.incrementAndGet();
                return boundLookup(intent);
            }
        };

        store.acknowledgeOwnership(candidate,approval,"a".repeat(64),
                Clock.fixed(EXPIRY,ZoneOffset.UTC),h2);
        assertEquals(0,commitCalls.get(),"Recovery of exact BOUND ownership must not repeat admission");
        assertEquals(ManagedSourcePromotionStore.State.OWNED,store.inspect(candidate.handle()).state());
    }

    @Test void unknownH2OwnershipStateNeverCreatesOwnedManifest() throws Exception {
        Fixture fixture=fixture(temp.resolve("unknown-h2-state"));
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture,PACKAGE_PATHS,CONFIG_PATHS,EXPIRY);
        ManagedSourcePromotionStore store=new ManagedSourcePromotionStore(temp.resolve("unknown-h2-store"));
        ManagedSourcePromotionStore.FinalizedCandidate candidate=promoteFixture(
                fixture,store,"J0123456789ABCDEF");
        AtomicInteger commitCalls=new AtomicInteger();
        ManagedSourcePromotionStore.DurableOwnershipPort h2=new ManagedSourcePromotionStore.DurableOwnershipPort() {
            @Override public ManagedSourcePromotionStore.DurableOwnershipLookup lookup(
                    ManagedSourcePromotionStore.OwnershipIntent intent) {
                return new ManagedSourcePromotionStore.DurableOwnershipLookup(
                        ManagedSourcePromotionStore.DurableOwnershipState.UNKNOWN,null);
            }
            @Override public ManagedSourcePromotionStore.DurableOwnershipLookup commitIfAbsentAndReadBound(
                    ManagedSourcePromotionStore.OwnershipIntent intent) {
                commitCalls.incrementAndGet();
                return boundLookup(intent);
            }
        };

        assertThrows(IOException.class,()->store.acknowledgeOwnership(candidate,approval,"b".repeat(64),
                fixedClock(),h2));
        assertEquals(0,commitCalls.get(),"Unknown must never be treated as confirmed Job absence");
        assertEquals(ManagedSourcePromotionStore.State.PENDING_DB,store.inspect(candidate.handle()).state());
        assertTrue(store.inspect(candidate.handle()).managedTreePresent());
    }

    @Test void changedPendingCaptureIsRejectedBeforeFirstH2Admission() throws Exception {
        Fixture fixture=fixture(temp.resolve("changed-pending-capture"));
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture,PACKAGE_PATHS,CONFIG_PATHS,EXPIRY);
        Path managedRoot=temp.resolve("changed-pending-store");
        ManagedSourcePromotionStore store=new ManagedSourcePromotionStore(managedRoot);
        ManagedSourcePromotionStore.FinalizedCandidate candidate=promoteFixture(
                fixture,store,"J0123456789ABCDEF");
        Path capturedFile=managedRoot.resolve("managed").resolve(candidate.handle())
                .resolve("package/templates/use.yaml");
        Files.writeString(capturedFile,"changed after capture\n");
        AtomicInteger commitCalls=new AtomicInteger();
        ManagedSourcePromotionStore.DurableOwnershipPort h2=new ManagedSourcePromotionStore.DurableOwnershipPort() {
            @Override public ManagedSourcePromotionStore.DurableOwnershipLookup lookup(
                    ManagedSourcePromotionStore.OwnershipIntent intent) {
                return new ManagedSourcePromotionStore.DurableOwnershipLookup(
                        ManagedSourcePromotionStore.DurableOwnershipState.ABSENT_CONFIRMED,null);
            }
            @Override public ManagedSourcePromotionStore.DurableOwnershipLookup commitIfAbsentAndReadBound(
                    ManagedSourcePromotionStore.OwnershipIntent intent) {
                commitCalls.incrementAndGet();
                return boundLookup(intent);
            }
        };

        assertThrows(LiveSourceIdentity.StaleLiveSourceException.class,
                ()->store.acknowledgeOwnership(candidate,approval,"c".repeat(64),fixedClock(),h2));
        assertEquals(0,commitCalls.get(),"Changed captured data is rejected before H2 admission");
        assertEquals(ManagedSourcePromotionStore.State.PENDING_DB,store.inspect(candidate.handle()).state());
        assertTrue(Files.exists(capturedFile),"A rejected candidate is retained for reconciliation");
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

    private static ManagedSourcePromotionStore.DurableOwnershipLookup boundLookup(
            ManagedSourcePromotionStore.OwnershipIntent intent) {
        return new ManagedSourcePromotionStore.DurableOwnershipLookup(
                ManagedSourcePromotionStore.DurableOwnershipState.BOUND,
                new ManagedSourcePromotionStore.DurableOwnershipProof(intent.jobId(),intent.handle(),
                        intent.sourceDigest(),intent.admissionIntentDigest(),intent.executionFingerprint(),
                        intent.definitionDigest()));
    }

    private static char firstHex(String value) { return value.charAt(0); }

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
