package att.server;

import att.exec.JobSourceInventory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class JobSourceInventoryTest {
    @TempDir Path temp;

    @Test void digestBindsSortedNamespaceRootsIncludingEmptyRoots() throws Exception {
        Path packageRoot = fixture(temp.resolve("package"));
        Path emptyConfig = Files.createDirectories(temp.resolve("empty-config"));
        Path relocatedEmptyConfig = Files.createDirectories(temp.resolve("relocated-empty-config"));

        JobSourceInventory.Root packageNamespace = new JobSourceInventory.Root("package", packageRoot, List.of());
        JobSourceInventory.Root configNamespace = new JobSourceInventory.Root("config", emptyConfig, List.of());
        JobSourceInventory.Manifest packageOnly = JobSourceInventory.inspect(List.of(packageNamespace));
        JobSourceInventory.Manifest packageAndEmptyConfig = JobSourceInventory.inspect(
                List.of(packageNamespace, configNamespace));
        JobSourceInventory.Manifest reversedRoots = JobSourceInventory.inspect(
                List.of(configNamespace, packageNamespace));
        JobSourceInventory.Manifest relocatedConfig = JobSourceInventory.inspect(List.of(packageNamespace,
                new JobSourceInventory.Root("config", relocatedEmptyConfig, List.of())));

        assertEquals(packageAndEmptyConfig.digest(), reversedRoots.digest(),
                "Namespace order and host paths must not affect the digest");
        assertEquals(packageAndEmptyConfig.digest(), relocatedConfig.digest(),
                "Relocating an empty namespace root must not affect the digest");
        assertNotEquals(packageOnly.digest(), packageAndEmptyConfig.digest(),
                "Adding an empty namespace root must change the source identity");
        assertEquals(packageOnly.entries(), packageAndEmptyConfig.entries(),
                "The empty namespace contributes root structure without inventing file entries");

        Path jobDirectory = Files.createDirectories(temp.resolve("jobs/empty-root"));
        JobSourceInventory.Capture capture = JobSourceInventory.capture(
                List.of(packageNamespace, configNamespace), packageAndEmptyConfig.digest(), jobDirectory);
        assertEquals(packageAndEmptyConfig.digest(), capture.manifest().digest());
        assertTrue(Files.isDirectory(capture.sourceRoot().resolve("config")));
    }

    @Test void digestIsPathIndependentAndBindsLogicalPathsContentsAndExecutableBits() throws Exception {
        Path first = fixture(temp.resolve("first/package"));
        Path second = fixture(temp.resolve("relocated/package"));
        JobSourceInventory.Manifest firstManifest = inspect("package", first);
        JobSourceInventory.Manifest secondManifest = inspect("package", second);
        assertEquals(firstManifest.digest(), secondManifest.digest());
        assertEquals(firstManifest.entries(), secondManifest.entries());

        Files.writeString(second.resolve("tools/unreferenced.sh"), "#!/bin/sh\nprintf changed\n",
                StandardCharsets.UTF_8);
        assertNotEquals(firstManifest.digest(), inspect("package", second).digest(),
                "A Package file outside the selected dependency closure still belongs to the inventory");

        Path script = first.resolve("tools/unreferenced.sh");
        Set<PosixFilePermission> permissions;
        try { permissions = Files.getPosixFilePermissions(script); }
        catch (UnsupportedOperationException unsupported) {
            assertTrue(firstManifest.entries().stream()
                    .filter(entry -> entry.logicalPath().equals("tools/unreferenced.sh"))
                    .anyMatch(entry -> entry.executionMetadata().equals("unavailable")));
            Files.writeString(first.resolve("templates/CASE/template.yaml"), "name: changed\n", StandardCharsets.UTF_8);
            assertNotEquals(firstManifest.digest(), inspect("package", first).digest());
            return;
        }
        Set<PosixFilePermission> nonExecutable = new java.util.HashSet<>(permissions);
        nonExecutable.remove(PosixFilePermission.OWNER_EXECUTE);
        nonExecutable.remove(PosixFilePermission.GROUP_EXECUTE);
        nonExecutable.remove(PosixFilePermission.OTHERS_EXECUTE);
        Set<PosixFilePermission> executable = new java.util.HashSet<>(nonExecutable);
        executable.add(PosixFilePermission.OWNER_EXECUTE);
        try {
            Files.setPosixFilePermissions(script, nonExecutable);
            String withoutExecute = inspect("package", first).digest();
            Files.setPosixFilePermissions(script, executable);
            String withExecute = inspect("package", first).digest();
            assertNotEquals(withoutExecute, withExecute);
            assertTrue(inspect("package", first).entries().stream()
                    .filter(entry -> entry.logicalPath().equals("tools/unreferenced.sh"))
                    .anyMatch(entry -> entry.executionMetadata().equals("posix-execute-mask-v1:1")));
        } finally {
            Files.setPosixFilePermissions(script, permissions);
        }

        String beforeContentChange = inspect("package", first).digest();
        Files.writeString(first.resolve("templates/CASE/template.yaml"), "name: changed\n", StandardCharsets.UTF_8);
        assertNotEquals(beforeContentChange, inspect("package", first).digest(),
                "Path content changes must affect the digest even when the root path is stable");
    }

    @Test void configProjectionBindsOnlyApprovedFilesAndCapturesNoUnselectedConfig() throws Exception {
        Path packageRoot = fixture(temp.resolve("projected-package"));
        Path configRoot = Files.createDirectories(temp.resolve("projected-config/config"));
        Files.writeString(configRoot.resolve("config.yaml"), "environment: SIT\n", StandardCharsets.UTF_8);
        Path binding = Files.createDirectories(configRoot.getParent().resolve("environments/SIT"))
                .resolve("bindings.yaml");
        Files.writeString(binding, "bindings: []\n", StandardCharsets.UTF_8);
        Path unselected = Files.writeString(configRoot.getParent().resolve("private-not-selected.yaml"),
                "synthetic unrelated setting\n", StandardCharsets.UTF_8);
        List<String> selected = List.of("config/config.yaml", "environments/SIT/bindings.yaml");
        List<JobSourceInventory.Root> roots = List.of(
                new JobSourceInventory.Root("package", packageRoot, List.of()),
                new JobSourceInventory.Root("config", configRoot.getParent(), List.of(), selected));

        JobSourceInventory.Manifest approved = JobSourceInventory.inspect(roots);
        Files.writeString(unselected, "changed unrelated setting\n", StandardCharsets.UTF_8);
        assertEquals(approved.digest(), JobSourceInventory.inspect(roots).digest(),
                "Unselected Config must not enter the effective source projection");
        Files.writeString(binding, "bindings: [updated]\n", StandardCharsets.UTF_8);
        assertNotEquals(approved.digest(), JobSourceInventory.inspect(roots).digest(),
                "Selected Config changes must change the Job source identity");

        Path jobDirectory = Files.createDirectories(temp.resolve("jobs/projected"));
        JobSourceInventory.Manifest current = JobSourceInventory.inspect(roots);
        JobSourceInventory.Capture captured = JobSourceInventory.capture(roots, current.digest(), jobDirectory);
        assertTrue(Files.isRegularFile(captured.sourceRoot().resolve("config/config/config.yaml")));
        assertTrue(Files.isRegularFile(captured.sourceRoot().resolve("config/environments/SIT/bindings.yaml")));
        assertFalse(Files.exists(captured.sourceRoot().resolve("config/private-not-selected.yaml")));
        assertEquals(current.digest(), JobSourceInventory.inspect(List.of(
                new JobSourceInventory.Root("package", captured.sourceRoot().resolve("package"), List.of()),
                new JobSourceInventory.Root("config", captured.sourceRoot().resolve("config"), List.of()))).digest());
        assertThrows(IOException.class, () -> JobSourceInventory.inspect(List.of(
                new JobSourceInventory.Root("config", configRoot.getParent(), List.of(),
                        List.of("config/missing.yaml")))));
    }

    @Test void includesOrdinaryOutputNamedDirectoriesAndEmptyDirectoriesButSkipsConfiguredRuntimeAndVcsRoots()
            throws Exception {
        Path root = fixture(temp.resolve("package"));
        Files.createDirectories(root.resolve("output/source-owned"));
        Files.writeString(root.resolve("output/source-owned/value.txt"), "package data\n", StandardCharsets.UTF_8);
        Files.createDirectories(root.resolve("empty"));
        Files.createDirectories(root.resolve(".git/objects"));
        Files.writeString(root.resolve(".git/objects/ignored"), "administrative data\n", StandardCharsets.UTF_8);

        JobSourceInventory.Manifest manifest = inspect("package", root);
        List<String> paths = manifest.entries().stream().map(JobSourceInventory.Entry::logicalPath).toList();
        assertTrue(paths.contains("output"));
        assertTrue(paths.contains("output/source-owned/value.txt"));
        assertTrue(paths.contains("empty"));
        assertTrue(!paths.contains(".git"));
        assertTrue(paths.stream().noneMatch(path -> path.startsWith(".git/")));
        Files.createDirectories(root.resolve("new-empty"));
        assertNotEquals(manifest.digest(), inspect("package", root).digest(),
                "Empty source directories are part of the logical inventory");

        JobSourceInventory.Manifest withConfiguredExclusion = JobSourceInventory.inspect(List.of(
                new JobSourceInventory.Root("package", root, List.of(root.resolve("output/runtime")))));
        assertEquals(inspect("package", root).digest(), withConfiguredExclusion.digest(),
                "A configured output root that is absent does not change the source identity");
        Path runtime = Files.createDirectories(root.resolve("output/runtime"));
        Files.writeString(runtime.resolve("result.log"), "synthetic runtime output\n", StandardCharsets.UTF_8);
        JobSourceInventory.Manifest excluded = JobSourceInventory.inspect(List.of(
                new JobSourceInventory.Root("package", root, List.of(runtime))));
        assertTrue(excluded.entries().stream().noneMatch(entry -> entry.logicalPath().startsWith("output/runtime")));
        assertTrue(excluded.entries().stream().anyMatch(entry -> entry.logicalPath().equals("output/source-owned/value.txt")));
        assertThrows(IOException.class, () -> JobSourceInventory.inspect(List.of(
                new JobSourceInventory.Root("package", root, List.of(temp.resolve("outside-runtime"))))));
    }

    @Test void rejectsSymbolicLinks() throws Exception {
        Path symlinkRoot = fixture(temp.resolve("symlink-package"));
        Path outside = Files.writeString(temp.resolve("outside.txt"), "outside\n", StandardCharsets.UTF_8);
        try { Files.createSymbolicLink(symlinkRoot.resolve("linked.txt"), outside); }
        catch (UnsupportedOperationException | IOException | SecurityException unsupported) {
            assumeTrue(false, "fixture filesystem does not permit synthetic symlinks");
            return;
        }
        assertThrows(IOException.class, () -> inspect("package", symlinkRoot));
    }

    @Test void rejectsNormalizedCollisionsReservedNamesAndPathDepthOverflow() throws Exception {
        assertEquals(JobSourceInventory.normalizedCollisionKey("package", "Case.txt"),
                JobSourceInventory.normalizedCollisionKey("package", "case.txt"));
        assertEquals(JobSourceInventory.normalizedCollisionKey("package", "cafe\u0301.txt"),
                JobSourceInventory.normalizedCollisionKey("package", "caf\u00e9.txt"));
        assertEquals(JobSourceInventory.normalizedCollisionKey("package", "Stra\u00dfe.txt"),
                JobSourceInventory.normalizedCollisionKey("package", "STRASSE.txt"));
        assertTrue(JobSourceInventory.isWindowsReservedName("CON.txt"));
        assertTrue(JobSourceInventory.isWindowsReservedName("COM\u00b9.log"));

        Path collisionRoot = fixture(temp.resolve("collision-package"));
        Path upper = Files.writeString(collisionRoot.resolve("Case.txt"), "upper\n", StandardCharsets.UTF_8);
        Path lower = collisionRoot.resolve("case.txt");
        try {
            Files.writeString(lower, "lower\n", StandardCharsets.UTF_8);
            if (!Files.isSameFile(upper, lower)) assertThrows(IOException.class, () -> inspect("package", collisionRoot));
        } catch (IOException caseInsensitiveFilesystem) {
            // The normalized-key assertions above cover this rule on case-insensitive filesystems.
        }

        if (!System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")) {
            Path reservedRoot = fixture(temp.resolve("reserved-package"));
            Files.writeString(reservedRoot.resolve("CON.txt"), "reserved\n", StandardCharsets.UTF_8);
            assertThrows(IOException.class, () -> inspect("package", reservedRoot));
        }

        Path deepRoot = fixture(temp.resolve("deep-package"));
        Path deep = deepRoot;
        for (int i = 0; i < JobSourceInventory.MAX_DEPTH + 1; i++) deep = Files.createDirectory(deep.resolve("d" + i));
        Files.writeString(deep.resolve("leaf.txt"), "depth boundary\n", StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> inspect("package", deepRoot));
    }

    @Test void enforcesPerFileByteLimitBeforeReadingOversizedContent() throws Exception {
        Path root = fixture(temp.resolve("oversized-package"));
        Path oversized = root.resolve("large.bin");
        try (var channel = java.nio.channels.FileChannel.open(oversized,
                java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE)) {
            channel.position(JobSourceInventory.MAX_FILE_BYTES);
            channel.write(java.nio.ByteBuffer.wrap(new byte[] { 1 }));
        }
        assertThrows(IOException.class, () -> inspect("package", root));
    }

    @Test void capturePublishesTheApprovedPackageAndConfigSnapshotUnderTheJobDirectory() throws Exception {
        Path packageRoot = fixture(temp.resolve("registered/package"));
        Path configRoot = Files.createDirectories(temp.resolve("registered/config"));
        Files.writeString(configRoot.resolve("runtime.yaml"), "mode: synthetic\n", StandardCharsets.UTF_8);
        Files.createDirectories(packageRoot.resolve("empty-source-directory"));
        Files.createDirectories(packageRoot.resolve("output/source-owned"));
        Files.writeString(packageRoot.resolve("output/source-owned/value.txt"), "package data\n",
                StandardCharsets.UTF_8);
        Files.createDirectories(packageRoot.resolve("output/runtime"));
        Files.writeString(packageRoot.resolve("output/runtime/result.log"), "excluded runtime output\n",
                StandardCharsets.UTF_8);

        List<JobSourceInventory.Root> roots = List.of(
                new JobSourceInventory.Root("package", packageRoot,
                        List.of(packageRoot.resolve("output/runtime"))),
                new JobSourceInventory.Root("config", configRoot, List.of()));
        JobSourceInventory.Manifest approved = JobSourceInventory.inspect(roots);
        Path jobDirectory = Files.createDirectories(temp.resolve("jobs/job-1"));

        JobSourceInventory.Capture capture = JobSourceInventory.capture(roots, approved.digest(), jobDirectory);

        assertEquals(jobDirectory.toRealPath().resolve("source"), capture.sourceRoot());
        assertEquals(approved.digest(), capture.manifest().digest());
        assertEquals(approved.entries(), capture.manifest().entries());
        assertEquals("package data\n", Files.readString(capture.sourceRoot().resolve(
                "package/output/source-owned/value.txt"), StandardCharsets.UTF_8));
        assertTrue(Files.isDirectory(capture.sourceRoot().resolve("package/empty-source-directory")));
        assertTrue(Files.exists(capture.sourceRoot().resolve("config/runtime.yaml")));
        assertTrue(!Files.exists(capture.sourceRoot().resolve("package/output/runtime")));
        assertTrue(!Files.exists(jobDirectory.resolve(".source-capture.lock")));
        try (var children = Files.list(jobDirectory)) {
            assertEquals(List.of("source"), children.map(path -> path.getFileName().toString()).sorted().toList());
        }

        Path originalScript = packageRoot.resolve("tools/unreferenced.sh");
        Path capturedScript = capture.sourceRoot().resolve("package/tools/unreferenced.sh");
        String expectedMode = approved.entries().stream()
                .filter(entry -> entry.namespace().equals("package")
                        && entry.logicalPath().equals("tools/unreferenced.sh"))
                .findFirst().orElseThrow().executionMetadata();
        if (expectedMode.startsWith(JobSourceInventory.EXECUTION_METADATA_CONTRACT + ":")) {
            Set<PosixFilePermission> sourcePermissions = Files.getPosixFilePermissions(originalScript);
            Set<PosixFilePermission> capturedPermissions = Files.getPosixFilePermissions(capturedScript);
            for (PosixFilePermission executePermission : List.of(PosixFilePermission.OWNER_EXECUTE,
                    PosixFilePermission.GROUP_EXECUTE, PosixFilePermission.OTHERS_EXECUTE)) {
                assertEquals(sourcePermissions.contains(executePermission), capturedPermissions.contains(executePermission));
            }
            assertTrue(capturedPermissions.contains(PosixFilePermission.OWNER_READ));
            assertTrue(!capturedPermissions.contains(PosixFilePermission.OWNER_WRITE));
        } else {
            assertTrue(expectedMode.equals("unavailable"));
        }

        Files.writeString(packageRoot.resolve("package.yaml"), "source changed after capture\n",
                StandardCharsets.UTF_8);
        assertEquals("schemaVersion: att-package/v1\n", Files.readString(
                capture.sourceRoot().resolve("package/package.yaml"), StandardCharsets.UTF_8));
    }

    @Test void staleApprovedDigestCleansOnlyItsOwnStagingAndLock() throws Exception {
        Path packageRoot = fixture(temp.resolve("stale/package"));
        List<JobSourceInventory.Root> roots = List.of(new JobSourceInventory.Root("package", packageRoot, List.of()));
        String approvedBeforeEdit = JobSourceInventory.inspect(roots).digest();
        Files.writeString(packageRoot.resolve("package.yaml"), "changed after approval\n", StandardCharsets.UTF_8);
        Path jobDirectory = Files.createDirectories(temp.resolve("jobs/stale"));

        assertThrows(IOException.class, () -> JobSourceInventory.capture(roots, approvedBeforeEdit, jobDirectory));

        assertTrue(!Files.exists(jobDirectory.resolve("source")));
        assertTrue(!Files.exists(jobDirectory.resolve(".source-capture.lock")));
        try (var children = Files.list(jobDirectory)) {
            assertTrue(children.findAny().isEmpty());
        }
    }

    @Test void captureRejectsJobStorageNestedInsideAnAuthorizedSourceRoot() throws Exception {
        Path packageRoot = fixture(temp.resolve("overlap/package"));
        List<JobSourceInventory.Root> roots = List.of(new JobSourceInventory.Root("package", packageRoot, List.of()));
        String approved = JobSourceInventory.inspect(roots).digest();
        Path jobDirectory = Files.createDirectories(packageRoot.resolve(".synthetic-job"));

        assertThrows(IOException.class, () -> JobSourceInventory.capture(roots, approved, jobDirectory));

        assertTrue(!Files.exists(jobDirectory.resolve("source")));
        assertTrue(!Files.exists(jobDirectory.resolve(".source-capture.lock")));
        try (var children = Files.list(jobDirectory)) {
            assertTrue(children.findAny().isEmpty());
        }
    }

    @Test void captureRefusesAnExistingJobSourceTreeWithoutChangingItsContents() throws Exception {
        Path packageRoot = fixture(temp.resolve("existing/package"));
        List<JobSourceInventory.Root> roots = List.of(new JobSourceInventory.Root("package", packageRoot, List.of()));
        JobSourceInventory.Manifest approved = JobSourceInventory.inspect(roots);
        Path jobDirectory = Files.createDirectories(temp.resolve("jobs/existing"));
        JobSourceInventory.Capture first = JobSourceInventory.capture(roots, approved.digest(), jobDirectory);
        Path capturedPackageFile = first.sourceRoot().resolve("package/package.yaml");
        String capturedContent = Files.readString(capturedPackageFile, StandardCharsets.UTF_8);

        assertThrows(IOException.class, () -> JobSourceInventory.capture(roots, approved.digest(), jobDirectory));

        assertEquals(capturedContent, Files.readString(capturedPackageFile, StandardCharsets.UTF_8));
        assertTrue(!Files.exists(jobDirectory.resolve(".source-capture.lock")));
        try (var children = Files.list(jobDirectory)) {
            assertEquals(List.of("source"), children.map(path -> path.getFileName().toString()).sorted().toList());
        }
    }

    @Test void publishedCaptureReportsAndRetriesLockCleanupFailureWithoutRecapture() throws Exception {
        Path packageRoot = fixture(temp.resolve("published/package"));
        List<JobSourceInventory.Root> roots = List.of(new JobSourceInventory.Root("package", packageRoot, List.of()));
        JobSourceInventory.Manifest approved = JobSourceInventory.inspect(roots);
        Path jobDirectory = Files.createDirectories(temp.resolve("jobs/published"));

        JobSourceInventory.Capture capture = JobSourceInventory.capture(roots, approved.digest(), jobDirectory,
                ignored -> { throw new IOException("synthetic lock cleanup failure"); });

        assertTrue(capture.cleanupPending());
        assertTrue(Files.isDirectory(capture.sourceRoot()));
        assertEquals(approved.digest(), inspect("package", capture.sourceRoot().resolve("package")).digest());
        assertTrue(Files.exists(jobDirectory.resolve(".source-capture.lock")));
        assertFalse(JobSourceInventory.retryPublishedCaptureLockCleanup(jobDirectory));
        assertFalse(Files.exists(jobDirectory.resolve(".source-capture.lock")));
        assertFalse(JobSourceInventory.retryPublishedCaptureLockCleanup(jobDirectory),
                "Retrying cleanup after the lock has been removed is idempotent");
        assertTrue(Files.isDirectory(capture.sourceRoot()), "Lock cleanup must not recapture or remove publication");
    }

    @Test void captureLockWithoutPublishedTreeIsNotRemovedByPublishedCleanupRetry() throws Exception {
        Path jobDirectory = Files.createDirectories(temp.resolve("jobs/unpublished"));
        Path lock = Files.createFile(jobDirectory.resolve(".source-capture.lock"));

        assertThrows(IOException.class, () -> JobSourceInventory.retryPublishedCaptureLockCleanup(jobDirectory));

        assertTrue(Files.exists(lock), "A lock without a published source tree may still be active");
    }

    private static JobSourceInventory.Manifest inspect(String namespace, Path root) throws Exception {
        return JobSourceInventory.inspect(List.of(new JobSourceInventory.Root(namespace, root, List.of())));
    }

    private static Path fixture(Path root) throws IOException {
        Files.createDirectories(root.resolve("templates/CASE"));
        Files.createDirectories(root.resolve("tools"));
        Files.writeString(root.resolve("package.yaml"), "schemaVersion: att-package/v1\n", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("templates/CASE/template.yaml"), "name: CASE\n", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("tools/unreferenced.sh"), "#!/bin/sh\nprintf synthetic\n", StandardCharsets.UTF_8);
        return root;
    }
}
