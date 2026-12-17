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
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LiveSourceStagingTest {
    private static final Instant NOW=Instant.parse("2026-12-11T23:00:00Z");
    private static final Instant EXPIRY=Instant.parse("2026-12-12T00:00:00Z");
    private static final List<String> PACKAGE_PATHS=List.of("templates/use.yaml","tools/runner.sh");
    private static final List<String> CONFIG_PATHS=List.of("config.yaml");

    @TempDir Path temp;

    @Test void restrictsLegacyManagedStoreDirectoriesToOwnerWithoutDiscardingData() throws Exception {
        Path root = Files.createDirectories(temp.resolve("legacy-managed-sources"));
        Path staging = Files.createDirectories(root.resolve("staging"));
        Path managed = Files.createDirectories(root.resolve("managed"));
        Path metadata = Files.createDirectories(root.resolve("metadata"));
        Path marker = metadata.resolve("retained.marker");
        Files.writeString(marker, "legacy-data\n");
        Set<PosixFilePermission> broad = java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x");
        try {
            Files.setPosixFilePermissions(root, broad);
            Files.setPosixFilePermissions(staging, broad);
            Files.setPosixFilePermissions(managed, broad);
            Files.setPosixFilePermissions(metadata, broad);
        } catch (UnsupportedOperationException unsupported) {
            assumeTrue(false, "Legacy permission migration fixture requires POSIX mode support");
        }

        new ManagedSourcePromotionStore(root);

        Set<PosixFilePermission> privateMode = java.nio.file.attribute.PosixFilePermissions.fromString("rwx------");
        assertEquals(privateMode, Files.getPosixFilePermissions(root));
        assertEquals(privateMode, Files.getPosixFilePermissions(staging));
        assertEquals(privateMode, Files.getPosixFilePermissions(managed));
        assertEquals(privateMode, Files.getPosixFilePermissions(metadata));
        assertEquals("legacy-data\n", Files.readString(marker));
    }

    @Test void stagedTreeVerificationRejectsUnexpectedModeWithoutRepairingIt() throws Exception {
        Fixture fixture=fixture(temp.resolve("strict-mode-verification"));
        LiveSourceIdentity.ValidatedExecutionIdentity approval=
                approval(fixture,PACKAGE_PATHS,CONFIG_PATHS,EXPIRY);
        Path stagingParent=Files.createDirectories(temp.resolve("strict-mode-verification-parent"));
        Set<PosixFilePermission> broad=java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x");
        Set<PosixFilePermission> privateMode=java.nio.file.attribute.PosixFilePermissions.fromString("rwx------");
        try(JobSourceClosureStore.StagedSourceTrees staged=JobSourceClosureStore.stageApprovedSourceForVerification(
                approval,fixture.context,stagingParent,Clock.fixed(NOW,ZoneOffset.UTC))) {
            Files.setPosixFilePermissions(staged.packageRoot,broad);
            assertThrows(IOException.class,()->ManagedSourcePromotionStore.forceStagedDirectories(staged.directory));
            assertEquals(broad,Files.getPosixFilePermissions(staged.packageRoot),
                    "Normal snapshot verification must reject, not repair, an unexpected mode");
            Files.setPosixFilePermissions(staged.packageRoot,privateMode);
        }
    }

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

    @Test void phase2StagingCanCarryAnExplicitlyApprovedWholePackageInventory() throws Exception {
        Fixture fixture=fixture(temp.resolve("phase2-full-inventory"));
        Files.writeString(fixture.packageRoot.resolve("package.yaml"),
                "schemaVersion: att-package/v1\nmetadata:\n  name: synthetic-phase2-package\n");
        Path unreferencedTool=fixture.packageRoot.resolve("tools/optional/unreferenced.sh");
        Files.createDirectories(unreferencedTool.getParent());
        Files.writeString(unreferencedTool,"#!/bin/sh\nprintf 'synthetic phase2 tool\\n'\n");
        Path outputNamedSource=fixture.packageRoot.resolve("output/source-input.txt");
        Files.createDirectories(outputNamedSource.getParent());
        Files.writeString(outputNamedSource,"An output-named Package directory remains source unless configured as runtime output.\n");
        Path vcsMetadata=Files.createDirectories(fixture.packageRoot.resolve(".git"));
        Files.writeString(vcsMetadata.resolve("config"),"synthetic repository metadata is excluded\n");

        List<String> fullPackagePaths=packageInventoryPaths(fixture.packageRoot);
        assertTrue(fullPackagePaths.contains("package.yaml"));
        assertTrue(fullPackagePaths.contains("tools/optional/unreferenced.sh"));
        assertTrue(fullPackagePaths.contains("output/source-input.txt"));
        assertFalse(fullPackagePaths.contains(".git/config"));
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(
                fixture,fullPackagePaths,CONFIG_PATHS,EXPIRY);
        Path stagingParent=Files.createDirectories(temp.resolve("phase2-full-inventory-staging"));

        try(JobSourceClosureStore.StagedSourceTrees staged=JobSourceClosureStore.stageApprovedSourceForVerification(
                approval,fixture.context,stagingParent,fixedClock())) {
            for(String logicalPath:fullPackagePaths)
                assertTrue(Files.isRegularFile(staged.packageRoot.resolve(logicalPath)),
                        "The complete approved inventory should stage " + logicalPath);
            assertEquals("#!/bin/sh\nprintf 'synthetic phase2 tool\\n'\n",
                    Files.readString(staged.packageRoot.resolve("tools/optional/unreferenced.sh")));
            assertEquals("An output-named Package directory remains source unless configured as runtime output.\n",
                    Files.readString(staged.packageRoot.resolve("output/source-input.txt")));
            assertFalse(Files.exists(staged.packageRoot.resolve(".git")),
                    "VCS metadata is not included in the Package inventory");
            assertDoesNotThrow(()->LiveSourceIdentity.verifyCaptured(approval,
                    staged.packageRoot,staged.configRoot,NOW));
        }
    }

    @Test void stagesApprovedFileExpressionPlansAsPrivateSiblingMetadata() throws Exception {
        Fixture fixture=fixture(temp.resolve("plans"));
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture,PACKAGE_PATHS,CONFIG_PATHS,EXPIRY);
        byte[] plans=att.template.FileExpressionResolver.FileExpressionSnapshot.empty(fixture.packageRoot)
                .encodeApprovedReferences();
        Path stagingParent=Files.createDirectories(temp.resolve("staging-plans"));
        Path stagedDirectory;

        try(JobSourceClosureStore.StagedSourceTrees staged=JobSourceClosureStore.stageApprovedSourceForVerification(
                approval,fixture.context,stagingParent,plans,fixedClock())) {
            stagedDirectory=staged.directory;
            Path metadata=staged.directory.resolve("file-plans.bin");
            assertArrayEquals(plans,Files.readAllBytes(metadata));
            assertEquals(Set.of(PosixFilePermission.OWNER_READ,PosixFilePermission.OWNER_WRITE),
                    Files.getPosixFilePermissions(metadata),"Compiled plan metadata must be owner-private");
            assertDoesNotThrow(()->att.template.FileExpressionResolver.FileExpressionSnapshot.open(
                    staged.packageRoot,Files.readAllBytes(metadata)));
            Path config=staged.configRoot.resolve(approval.globalConfigPath());
            att.exec.ManagedSourceDigest.verify(approval.packageId(),staged.packageRoot,staged.configRoot,
                    config,approval.sourceDigest());
            Files.writeString(staged.packageRoot.resolve("templates/use.yaml"),"name: changed\n");
            assertThrows(IOException.class,()->att.exec.ManagedSourceDigest.verify(approval.packageId(),
                    staged.packageRoot,staged.configRoot,config,approval.sourceDigest()));
        }
        assertFalse(Files.exists(stagedDirectory),"Closing the disposable capture removes its staged plan metadata");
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
                candidate,approval,fixture.context,intentDigest,fixedClock(),h2);
        assertEquals(candidate.handle(),acknowledgement.intent().handle());
        ManagedSourcePromotionStore.ManifestSnapshot owned=store.inspect(candidate.handle());
        assertEquals(ManagedSourcePromotionStore.State.OWNED,owned.state());
        assertEquals(intentDigest,owned.admissionIntentDigest());
        assertEquals(1,commitCalls.get());
        assertEquals(1,readCalls.get());

        Files.writeString(fixture.packageRoot.resolve("templates/use.yaml"),"name: changed live source\n");
        assertThrows(LiveSourceIdentity.StaleLiveSourceException.class,
                ()->LiveSourceIdentity.verifyCaptured(approval,
                        managedRoot.resolve("managed").resolve(candidate.handle()).resolve("package"),
                        managedRoot.resolve("managed").resolve(candidate.handle()).resolve("config"),EXPIRY),
                "Admission verification still rejects an expired approval");
        assertDoesNotThrow(()->store.verifyOwnedCapture(candidate,approval,intentDigest,h2),
                "An accepted capture remains verifiable after approval expiry and live-source drift");
        assertEquals(2,readCalls.get());
        assertDoesNotThrow(()->store.acknowledgeOwnership(candidate,approval,fixture.context,intentDigest,
                        Clock.fixed(EXPIRY,ZoneOffset.UTC),h2),
                "An existing OWNED row can be read back after approval expiry without a second admission");
        assertEquals(2,commitCalls.get(),"An OWNED retry reconfirms the Job row without a second admission");
        assertEquals(3,readCalls.get());

        Path capturedFile=managedRoot.resolve("managed").resolve(candidate.handle())
                .resolve("package/templates/use.yaml");
        Files.writeString(capturedFile,"tampered accepted capture\n");
        assertThrows(LiveSourceIdentity.StaleLiveSourceException.class,
                ()->store.verifyOwnedCapture(candidate,approval,intentDigest,h2),
                "Owned verification still enforces captured bytes and modes");
    }

    @Test void ownedVerificationDoesNotHoldSourceLockAcrossH2Readback() throws Exception {
        Fixture fixture=fixture(temp.resolve("owned-verification-lock-order"));
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture,PACKAGE_PATHS,CONFIG_PATHS,EXPIRY);
        ManagedSourcePromotionStore store=new ManagedSourcePromotionStore(temp.resolve("owned-verification-lock-store"));
        ManagedSourcePromotionStore.FinalizedCandidate candidate=promoteFixture(
                fixture,store,"J0123456789ABCDEF",approval);
        String intentDigest="e".repeat(64);
        AtomicInteger reads=new AtomicInteger();
        ManagedSourcePromotionStore.DurableOwnershipPort h2=new ManagedSourcePromotionStore.DurableOwnershipPort() {
            @Override public ManagedSourcePromotionStore.DurableOwnershipLookup lookup(
                    ManagedSourcePromotionStore.OwnershipIntent intent) throws Exception {
                if(reads.incrementAndGet()==1)
                    return new ManagedSourcePromotionStore.DurableOwnershipLookup(
                            ManagedSourcePromotionStore.DurableOwnershipState.ABSENT_CONFIRMED,null);
                // Mirrors the runtime adapter: check the H2 row against the durable source
                // identity. This must happen outside the source store's OS file lock.
                assertEquals(ManagedSourcePromotionStore.State.OWNED,
                        store.inspect(intent.handle()).state());
                return boundLookup(intent);
            }
            @Override public ManagedSourcePromotionStore.DurableOwnershipLookup commitIfAbsentAndReadBound(
                    ManagedSourcePromotionStore.OwnershipIntent intent) {
                return boundLookup(intent);
            }
        };

        store.acknowledgeOwnership(candidate,approval,fixture.context,intentDigest,fixedClock(),h2);
        assertDoesNotThrow(()->store.verifyOwnedCapture(candidate,approval,intentDigest,h2));
        assertEquals(2,reads.get());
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
                ()->store.acknowledgeOwnership(candidate,approval,fixture.context,"e".repeat(64),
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
                                wrongDefinition,intent.filePlansSha256(),intent.filePlansSize()));
            }
        };

        assertThrows(IOException.class,()->store.acknowledgeOwnership(candidate,approval,fixture.context,"f".repeat(64),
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

        store.acknowledgeOwnership(candidate,approval,fixture.context,"a".repeat(64),
                Clock.fixed(EXPIRY,ZoneOffset.UTC),h2);
        assertEquals(1,commitCalls.get(),"Recovery reconfirms the existing BOUND row through the same H2 callback");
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

        assertThrows(IOException.class,()->store.acknowledgeOwnership(candidate,approval,fixture.context,"b".repeat(64),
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
                ()->store.acknowledgeOwnership(candidate,approval,fixture.context,"c".repeat(64),fixedClock(),h2));
        assertEquals(0,commitCalls.get(),"Changed captured data is rejected before H2 admission");
        assertEquals(ManagedSourcePromotionStore.State.PENDING_DB,store.inspect(candidate.handle()).state());
        assertTrue(Files.exists(capturedFile),"A rejected candidate is retained for reconciliation");
    }

    @Test void staleRegistryContextCannotReachFirstH2Admission() throws Exception {
        Fixture fixture=fixture(temp.resolve("stale-registry-admission"));
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture,PACKAGE_PATHS,CONFIG_PATHS,EXPIRY);
        ManagedSourcePromotionStore store=new ManagedSourcePromotionStore(temp.resolve("stale-registry-store"));
        ManagedSourcePromotionStore.FinalizedCandidate candidate=promoteFixture(
                fixture,store,"J0123456789ABCDEF");
        ResolvedLiveSourceContext moved=new ResolvedLiveSourceContext("pkg",fixture.packageRoot,"registry-2",10,
                fixture.configRoot,fixture.config,"SIT",null,"4.7.0","commit-a","schema-a");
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
                ()->store.acknowledgeOwnership(candidate,approval,moved,"d".repeat(64),fixedClock(),h2));
        assertEquals(0,commitCalls.get(),"A changed registry is rejected before the H2 commit");
        assertEquals(ManagedSourcePromotionStore.State.PENDING_DB,store.inspect(candidate.handle()).state());
    }

    @Test void realH2CommitReadbackAcknowledgesOwnershipAndRecoversALostAcknowledgement() throws Exception {
        Fixture fixture=fixture(temp.resolve("real-h2-ownership"));
        ObjectNode definition=runDefinition();
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture,PACKAGE_PATHS,CONFIG_PATHS,EXPIRY,definition);
        Path managedRoot=temp.resolve("real-h2-store");
        ManagedSourcePromotionStore store=new ManagedSourcePromotionStore(managedRoot);
        ManagedSourcePromotionStore.FinalizedCandidate candidate=promoteFixture(
                fixture,store,"J0123456789ABCDEF",approval);
        try(JobStore jobs=jobStore(temp.resolve("real-h2-data"))) {
            Job job=ownedJob(candidate.jobId(),approval,definition);
            String intentDigest=admissionDigest(job);
            ManagedSourceJobOwnershipAdapter lost=new ManagedSourceJobOwnershipAdapter(
                    jobs,job,summaryJson(),approval,true);
            assertThrows(IOException.class,()->store.acknowledgeOwnership(
                    candidate,approval,fixture.context,intentDigest,fixedClock(),lost));
            assertEquals(ManagedSourcePromotionStore.State.PENDING_DB,store.inspect(candidate.handle()).state());
            JobStore.SourceOwnershipRow committed=jobs.sourceOwnershipRow(candidate.jobId());
            assertTrue(committed!=null && committed.requestSummary().contains(candidate.handle()),
                    "The Job row remains committed after the lost acknowledgement");

            ManagedSourceJobOwnershipAdapter recovery=new ManagedSourceJobOwnershipAdapter(
                    jobs,job,summaryJson(),approval,false);
            ManagedSourcePromotionStore.OwnershipAcknowledgement acknowledgement=store.acknowledgeOwnership(
                    candidate,approval,fixture.context,intentDigest,Clock.fixed(EXPIRY,ZoneOffset.UTC),recovery);
            assertEquals(candidate.handle(),acknowledgement.intent().handle());
            assertEquals(ManagedSourcePromotionStore.State.OWNED,store.inspect(candidate.handle()).state());
            assertEquals(intentDigest,store.inspect(candidate.handle()).admissionIntentDigest());
            ManagedSourcePromotionStore.DurableOwnershipLookup readback=recovery.lookup(acknowledgement.intent());
            assertEquals(ManagedSourcePromotionStore.DurableOwnershipState.BOUND,readback.state());
            assertEquals(approval.definitionDigest(),readback.proof().definitionDigest());
            assertEquals(approval.executionFingerprint(),readback.proof().executionFingerprint());
        }
    }

    @Test void conflictingH2BindingQuarantinesThePendingCandidate() throws Exception {
        Fixture fixture=fixture(temp.resolve("conflicting-h2-binding"));
        ObjectNode definition=runDefinition();
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture,PACKAGE_PATHS,CONFIG_PATHS,EXPIRY,definition);
        Path managedRoot=temp.resolve("conflicting-h2-store");
        ManagedSourcePromotionStore store=new ManagedSourcePromotionStore(managedRoot);
        ManagedSourcePromotionStore.FinalizedCandidate candidate=promoteFixture(
                fixture,store,"J0123456789ABCDEF",approval);
        try(JobStore jobs=jobStore(temp.resolve("conflicting-h2-data"))) {
            Job job=ownedJob(candidate.jobId(),approval,definition);
            String intentDigest=admissionDigest(job);
            JobSourceSnapshotOwnership.Binding other=new JobSourceSnapshotOwnership.Binding(
                    candidate.jobId(), new JobSourceSnapshotOwnership.FinalizedManagedSource(
                            "M"+"0".repeat(32), candidate.sourceDigest()));
            jobs.insert(job, JobSourceSnapshotOwnership.addBindingToRequestSummary(
                    summaryJson(), other, intentDigest));

            ManagedSourceJobOwnershipAdapter h2=new ManagedSourceJobOwnershipAdapter(jobs,job,summaryJson(),approval);
            assertThrows(IOException.class,()->store.acknowledgeOwnership(
                    candidate,approval,fixture.context,intentDigest,fixedClock(),h2));
            assertEquals(ManagedSourcePromotionStore.State.QUARANTINED,store.inspect(candidate.handle()).state());
            assertTrue(store.inspect(candidate.handle()).managedTreePresent(),
                    "A conflicting H2 binding retains the managed tree");
        }
    }

    @Test void legacyH2JobWithoutOwnershipMetadataStaysPending() throws Exception {
        Fixture fixture=fixture(temp.resolve("legacy-h2-job"));
        ObjectNode definition=runDefinition();
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture,PACKAGE_PATHS,CONFIG_PATHS,EXPIRY,definition);
        ManagedSourcePromotionStore store=new ManagedSourcePromotionStore(temp.resolve("legacy-h2-store"));
        ManagedSourcePromotionStore.FinalizedCandidate candidate=promoteFixture(
                fixture,store,"J0123456789ABCDEF",approval);
        try(JobStore jobs=jobStore(temp.resolve("legacy-h2-data"))) {
            Job legacy=ownedJob(candidate.jobId(),approval,definition);
            jobs.insert(legacy,summaryJson());
            ManagedSourceJobOwnershipAdapter h2=new ManagedSourceJobOwnershipAdapter(
                    jobs,ownedJob(candidate.jobId(),approval,definition),summaryJson(),approval);
            String intentDigest=admissionDigest(ownedJob(candidate.jobId(),approval,definition));
            assertThrows(IOException.class,()->store.acknowledgeOwnership(
                    candidate,approval,fixture.context,intentDigest,fixedClock(),h2));
            assertEquals(ManagedSourcePromotionStore.State.PENDING_DB,store.inspect(candidate.handle()).state());
            assertEquals(ManagedSourcePromotionStore.DurableOwnershipState.UNKNOWN,
                    h2.lookup(new ManagedSourcePromotionStore.OwnershipIntent(candidate.jobId(),candidate.handle(),
                            candidate.sourceDigest(),intentDigest,approval.executionFingerprint(),
                            approval.definitionDigest(),candidate.filePlansSha256(),candidate.filePlansSize())).state());
        }
    }

    @Test void mismatchedDefinitionPrincipalOrWorkerInputWritesNoJobRow() throws Exception {
        Fixture fixture=fixture(temp.resolve("mismatched-h2-admission"));
        ObjectNode definition=runDefinition();
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(fixture,PACKAGE_PATHS,CONFIG_PATHS,EXPIRY,definition);
        ManagedSourcePromotionStore store=new ManagedSourcePromotionStore(temp.resolve("mismatched-h2-store"));
        ManagedSourcePromotionStore.FinalizedCandidate candidate=promoteFixture(
                fixture,store,"J0123456789ABCDEF",approval);
        try(JobStore jobs=jobStore(temp.resolve("mismatched-h2-data"))) {
            ObjectNode otherDefinition=runDefinition();
            ((com.fasterxml.jackson.databind.node.ArrayNode)otherDefinition.path("selection").path("caseIds"))
                    .removeAll().add("suite.C2");
            assertRejectedAdmission(store,jobs,candidate,approval,fixture,
                    ownedJob(candidate.jobId(),approval,otherDefinition),summaryJson());

            Job otherPrincipal=ownedJob(candidate.jobId(),approval,definition);
            otherPrincipal=new Job(otherPrincipal.id,otherPrincipal.command,otherPrincipal.packageId,"other",
                    otherPrincipal.request,otherPrincipal.events);
            otherPrincipal.executionSpec=ownedJob(candidate.jobId(),approval,definition).executionSpec;
            assertRejectedAdmission(store,jobs,candidate,approval,fixture,otherPrincipal,summaryJson());

            Job otherWorker=ownedJob(candidate.jobId(),approval,definition);
            otherWorker.request.environment="UAT";
            assertRejectedAdmission(store,jobs,candidate,approval,fixture,otherWorker,summaryJson());
        }
    }

    @Test void scheduledAdmissionRetryUsesTheNormalizedIntentDigest() throws Exception {
        Fixture fixture=fixture(temp.resolve("scheduled-h2-retry"));
        ObjectNode definition=runDefinition();
        LiveSourceIdentity.ValidatedExecutionIdentity approval=approval(
                fixture,PACKAGE_PATHS,CONFIG_PATHS,EXPIRY,definition,"load-schedule:nightly");
        ManagedSourcePromotionStore store=new ManagedSourcePromotionStore(temp.resolve("scheduled-h2-store"));
        ManagedSourcePromotionStore.FinalizedCandidate candidate=promoteFixture(
                fixture,store,"J0123456789ABCDEF",approval);
        try(JobStore jobs=jobStore(temp.resolve("scheduled-h2-data"))) {
            Job first=ownedJob(candidate.jobId(),approval,definition,"load-schedule:nightly");
            assertTrue(first.originatingScheduleId==null);
            String intentDigest=admissionDigest(first);
            assertEquals("nightly",first.originatingScheduleId);
            ManagedSourceJobOwnershipAdapter h2=new ManagedSourceJobOwnershipAdapter(
                    jobs,first,summaryJson(),approval);
            store.acknowledgeOwnership(candidate,approval,fixture.context,intentDigest,fixedClock(),h2);

            Job retry=ownedJob(candidate.jobId(),approval,definition,"load-schedule:nightly");
            assertTrue(retry.originatingScheduleId==null);
            assertEquals(intentDigest,admissionDigest(retry),
                    "A scheduled retry normalizes to the same admission intent");
            ManagedSourceJobOwnershipAdapter retryAdapter=new ManagedSourceJobOwnershipAdapter(
                    jobs,retry,summaryJson(),approval);
            store.acknowledgeOwnership(candidate,approval,fixture.context,intentDigest,
                    Clock.fixed(EXPIRY,ZoneOffset.UTC),retryAdapter);
            assertEquals(ManagedSourcePromotionStore.State.OWNED,store.inspect(candidate.handle()).state());

            Job changed=ownedJob(candidate.jobId(),approval,definition,"load-schedule:nightly");
            changed.scheduleOwner="other-owner";
            ManagedSourceJobOwnershipAdapter changedAdapter=new ManagedSourceJobOwnershipAdapter(
                    jobs,changed,summaryJson(),approval);
            assertEquals(ManagedSourcePromotionStore.DurableOwnershipState.CONFLICT,
                    changedAdapter.lookup(new ManagedSourcePromotionStore.OwnershipIntent(
                            candidate.jobId(),candidate.handle(),candidate.sourceDigest(),intentDigest,
                            approval.executionFingerprint(),approval.definitionDigest(),candidate.filePlansSha256(),candidate.filePlansSize())).state());
        }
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

    private static List<String> packageInventoryPaths(Path root) throws IOException {
        try(Stream<Path> paths=Files.walk(root)) {
            return paths.filter(path->!path.equals(root))
                    .filter(path->Files.isRegularFile(path,java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    .map(root::relativize)
                    .filter(relative->relative.getNameCount()==0||!".git".equals(relative.getName(0).toString()))
                    .map(relative->relative.toString().replace(java.io.File.separatorChar,'/'))
                    .sorted().toList();
        }
    }

    private ManagedSourcePromotionStore.FinalizedCandidate promoteFixture(Fixture fixture,
            ManagedSourcePromotionStore store,String jobId) throws Exception {
        return promoteFixture(fixture,store,jobId,approval(fixture,PACKAGE_PATHS,CONFIG_PATHS,EXPIRY));
    }

    private ManagedSourcePromotionStore.FinalizedCandidate promoteFixture(Fixture fixture,
            ManagedSourcePromotionStore store,String jobId,
            LiveSourceIdentity.ValidatedExecutionIdentity approval) throws Exception {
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
                        intent.definitionDigest(),intent.filePlansSha256(),intent.filePlansSize()));
    }

    private static char firstHex(String value) { return value.charAt(0); }

    private static LiveSourceIdentity.ValidatedExecutionIdentity approval(Fixture fixture,List<String> packagePaths,
            List<String> configPaths,Instant expiresAt) throws IOException {
        ObjectNode definition=ServerRuntime.JSON.createObjectNode();
        definition.put("command","RUN");
        return approval(fixture,packagePaths,configPaths,expiresAt,definition);
    }

    private static LiveSourceIdentity.ValidatedExecutionIdentity approval(Fixture fixture,List<String> packagePaths,
            List<String> configPaths,Instant expiresAt,ObjectNode definition) throws IOException {
        return approval(fixture,packagePaths,configPaths,expiresAt,definition,"operator");
    }

    private static LiveSourceIdentity.ValidatedExecutionIdentity approval(Fixture fixture,List<String> packagePaths,
            List<String> configPaths,Instant expiresAt,ObjectNode definition,String principal) throws IOException {
        String digest=LiveSourceIdentity.sourceDigest(fixture.context,packagePaths,configPaths);
        return LiveSourceIdentity.bind(fixture.context,principal,definition,expiresAt,
                packagePaths,configPaths,digest,digest);
    }

    private static void assertDirectoryEmpty(Path directory) throws IOException {
        try(var children=Files.list(directory)) { assertFalse(children.findAny().isPresent()); }
    }

    private JobStore jobStore(Path data) throws Exception {
        Path packages=Files.createDirectories(temp.resolve("job-packages-"+data.getFileName()));
        Path file=temp.resolve("server-"+data.getFileName()+".yaml");
        Files.writeString(file,"server:\n  dataDir: '"+data+"'\nworkers: {}\npackages:\n  allowedRoots: ['"+packages+"']\n  entries: {p: '"+packages+"'}\n");
        return new JobStore(ServerConfig.load(file));
    }

    private static Job ownedJob(String jobId,LiveSourceIdentity.ValidatedExecutionIdentity approval,
                                ObjectNode definition) throws Exception {
        return ownedJob(jobId,approval,definition,approval.principal());
    }

    private static Job ownedJob(String jobId,LiveSourceIdentity.ValidatedExecutionIdentity approval,
                                ObjectNode definition,String principal) throws Exception {
        att.server.api.WorkerRequest request=new att.server.api.WorkerRequest();
        request.command="run";
        request.environment=approval.environment();
        request.caseIds=java.util.List.of("suite.C1");
        Job job=new Job(jobId,"run","pkg",principal,request,
                new JobEvents(Files.createTempFile("ownership-events-",".jsonl"),32));
        job.executionSpec=new JobExecutionSpec(definition,"a".repeat(64),null).json();
        return job;
    }

    private static String admissionDigest(Job job) throws Exception {
        return JobStore.prepareSourceOwnershipAdmission(job,summaryJson()).digest();
    }

    private void assertRejectedAdmission(ManagedSourcePromotionStore store,JobStore jobs,
            ManagedSourcePromotionStore.FinalizedCandidate candidate,
            LiveSourceIdentity.ValidatedExecutionIdentity approval,Fixture fixture,
            Job job,String summary) throws Exception {
        job.replayIntent="replay-"+job.principal;
        job.rerunOfJobId="J0000000000000001";
        String intentDigest=admissionDigest(job);
        ManagedSourceJobOwnershipAdapter h2=new ManagedSourceJobOwnershipAdapter(jobs,job,summary,approval);
        assertThrows(IOException.class,()->store.acknowledgeOwnership(
                candidate,approval,fixture.context,intentDigest,fixedClock(),h2));
        assertNull(jobs.sourceOwnershipRow(candidate.jobId()),"A rejected admission writes no Job row");
        assertNull(jobs.get(candidate.jobId()));
        assertNull(jobs.replayJob(job.principal,job.replayIntent,job.rerunOfJobId),
                "A rejected admission writes no replay intent");
        assertEquals(ManagedSourcePromotionStore.State.QUARANTINED,store.inspect(candidate.handle()).state(),
                "A mismatched Job is rejected before insert and the pending source is quarantined");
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
