package att.server;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.RandomAccessFile;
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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
