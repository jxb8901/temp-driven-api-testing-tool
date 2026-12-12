package att.exec;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceSnapshotIsolationTest {
    @TempDir Path temporary;

    @Test void temporaryWorkerExecutableIsRestoredAsAReadOnlyMount() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeFalse(
                System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win"),
                "The /tmp overlay is specific to Unix hosts");
        Path alias = Paths.get("/tmp").resolve("att-worker-executable-" + java.util.UUID.randomUUID());
        Files.createSymbolicLink(alias, temporary);
        Path executable = alias.resolve("test-worker");
        Files.write(executable, "#!/bin/sh\nexit 0\n".getBytes(StandardCharsets.UTF_8));
        assertTrue(executable.toFile().setExecutable(true));
        List<String> mounts = new ArrayList<String>();

        try {
            SourceSnapshotIsolation.appendWorkerExecutableMount(mounts, Arrays.asList(executable.toString()), temporary);

            assertTrue(hasReadOnlyBind(mounts, executable.toRealPath(), executable),
                    "A Worker executable hidden by the /tmp overlay must be restored as one read-only file");
        } finally {
            Files.deleteIfExists(alias);
        }
    }

    @Test void temporaryWorkerClasspathRestoresOnlyRequiredJarsAsReadOnlyMounts() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeFalse(
                System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win"),
                "The /tmp overlay is specific to Unix hosts");
        Path alias = Paths.get("/tmp").resolve("att-source-isolation-" + java.util.UUID.randomUUID());
        Files.createSymbolicLink(alias, temporary);
        Path runtime = Files.createDirectories(temporary.resolve("worker-libs"));
        Path runtimeJar = Files.write(runtime.resolve("att-local.jar"), new byte[]{1});
        Path dependencyJar = Files.write(runtime.resolve("dependency.jar"), new byte[]{1});
        Path unrelatedFile = Files.write(runtime.resolve("private.txt"), new byte[]{1});
        Path sandboxRuntime = alias.resolve("worker-libs");
        Path snapshot = Files.createDirectories(temporary.resolve("accepted/source/package")).getParent();
        String classpath = sandboxRuntime.resolve("att-local.jar") + java.io.File.pathSeparator + sandboxRuntime.resolve("*");
        Path java = Paths.get(System.getProperty("java.home"), "bin", "java");
        List<String> workerCommand = Arrays.asList(java.toString(), "-cp", classpath, "att.worker.WorkerMain");
        List<String> mounts = new ArrayList<String>();

        try {
            SourceSnapshotIsolation.appendWorkerClasspathMounts(mounts, workerCommand, snapshot.resolve("package"));

            assertTrue(hasReadOnlyBind(mounts, runtimeJar.toRealPath(), sandboxRuntime.resolve("att-local.jar")),
                    "Direct runtime JAR classpath entries must be restored");
            assertTrue(hasReadOnlyBind(mounts, dependencyJar.toRealPath(), sandboxRuntime.resolve("dependency.jar")),
                    "Wildcard runtime JAR entries must be restored");
            assertFalse(hasReadOnlyBind(mounts, runtime, sandboxRuntime), "A wildcard must not expose its entire temporary directory");
            assertFalse(hasReadOnlyBind(mounts, unrelatedFile.toRealPath(), sandboxRuntime.resolve("private.txt")),
                    "Unrelated temporary files must remain hidden");
        } finally {
            Files.deleteIfExists(alias);
        }
    }

    @Test void managedSourceCommandPlanFailsClosedOnMacOSUntilManagedStoreBoundaryIsProven() throws Exception {
        Path managed = Files.createDirectories(temporary.resolve("mac-managed-source"));
        Files.createDirectories(managed.resolve("package"));
        Files.createDirectories(managed.resolve("config"));
        Path output = Files.createDirectories(temporary.resolve("mac-managed-output"));

        java.io.IOException failure = assertThrows(java.io.IOException.class, () ->
                SourceSnapshotIsolation.managedCommandPlan(
                        Arrays.asList("/bin/echo", "synthetic"), managed, output, null, "Mac OS X", "/usr/bin/bwrap"));

        assertTrue(failure.getMessage().contains("macOS"),
                "Managed direct-source planning must remain unavailable until its store boundary is proven");
    }

    @Test void managedLinuxCommandPlanMasksProtectedRootsAndMountsOnlyTheOwnedTreeAndOutput() throws Exception {
        Path data = Files.createDirectories(temporary.resolve("linux-data"));
        Path packageRegistry = Files.createDirectories(temporary.resolve("linux-packages"));
        Path configRoot = Files.createDirectories(temporary.resolve("linux-config"));
        Path home = Files.createDirectories(temporary.resolve("linux-home"));
        Path managed = Files.createDirectories(data.resolve("managed-sources/managed/M0123456789abcdef0123456789abcdef"));
        Files.createDirectories(managed.resolve("package"));
        Files.createDirectories(managed.resolve("config"));
        Path output = Files.createDirectories(data.resolve("jobs/J0123456789ABCDEF/output"));
        List<String> command = SourceSnapshotIsolation.managedCommandPlan(
                Arrays.asList("/bin/java", "-cp", "/opt/worker/*", "att.worker.WorkerMain"),
                managed, output, new SourceSnapshotIsolation.ProtectedRoots(data, Arrays.asList(packageRegistry), configRoot, home),
                "Linux", "/usr/bin/bwrap");

        assertTrue(command.contains("--clearenv"));
        assertTrue(command.contains("--unshare-ipc"));
        assertTrue(command.contains("--unshare-uts"));
        for (SourceSnapshotIsolation.ProtectedRoots roots : Arrays.asList(
                null,
                new SourceSnapshotIsolation.ProtectedRoots(data, null, configRoot, home),
                new SourceSnapshotIsolation.ProtectedRoots(data, Arrays.asList(packageRegistry), null, home),
                new SourceSnapshotIsolation.ProtectedRoots(data, Arrays.asList(packageRegistry), configRoot, null),
                new SourceSnapshotIsolation.ProtectedRoots(home, Arrays.asList(packageRegistry), configRoot, home))) {
            assertThrows(java.io.IOException.class, () -> SourceSnapshotIsolation.managedCommandPlan(
                    Arrays.asList("/bin/java"), managed, output, roots, "Linux", "/usr/bin/bwrap"));
        }
        assertTrue(hasReadOnlyBind(command, managed.toRealPath(), Paths.get(SourceSnapshotIsolation.MANAGED_SOURCE_MOUNT)));
        assertTrue(hasBind(command, output.toRealPath(), Paths.get(SourceSnapshotIsolation.MANAGED_OUTPUT_MOUNT)));
        assertTrue(command.contains("--tmpfs"));
        assertTrue(hasArgumentAfter(command, "--tmpfs", data.toRealPath().toString()));
        assertTrue(hasArgumentAfter(command, "--tmpfs", packageRegistry.toRealPath().toString()));
        assertTrue(hasArgumentAfter(command, "--tmpfs", configRoot.toRealPath().toString()));
        assertTrue(hasArgumentAfter(command, "--tmpfs", home.toRealPath().toString()));
        assertTrue(command.contains("-D" + SourceSnapshotIsolation.MANAGED_WORKER_PROPERTY + "=os-read-only-v1"));
        assertTrue(command.contains("-D" + SourceSnapshotIsolation.MANAGED_SOURCE_ROOT_PROPERTY + "="
                + SourceSnapshotIsolation.MANAGED_SOURCE_MOUNT));
    }

    @Test void managedSourceCommandPlanFailsClosedForUnsupportedPlatformsAndOverlappingOutput() throws Exception {
        Path managed = Files.createDirectories(temporary.resolve("unsupported-managed-source"));
        Files.createDirectories(managed.resolve("package"));
        Files.createDirectories(managed.resolve("config"));
        Path output = Files.createDirectories(temporary.resolve("unsupported-output"));
        Path overlappingOutput = Files.createDirectories(managed.resolve("worker-output"));
        Path incomplete = Files.createDirectories(temporary.resolve("incomplete-managed-source/package")).getParent();
        assertThrows(java.io.IOException.class, () -> SourceSnapshotIsolation.managedCommandPlan(
                Arrays.asList("/bin/echo"), managed, output, null, "Windows", "/usr/bin/bwrap"));
        assertThrows(java.io.IOException.class, () -> SourceSnapshotIsolation.managedCommandPlan(
                Arrays.asList("/bin/echo"), managed, overlappingOutput, null, "Linux", "/usr/bin/bwrap"));
        assertThrows(java.io.IOException.class, () -> SourceSnapshotIsolation.managedCommandPlan(
                Arrays.asList("/bin/echo"), incomplete, output, null, "Linux", "/usr/bin/bwrap"));
    }

    private static boolean hasReadOnlyBind(List<String> command, Path source, Path destination) {
        for (int index = 0; index + 2 < command.size(); index++) {
            if ("--ro-bind".equals(command.get(index))
                    && source.toString().equals(command.get(index + 1))
                    && destination.toString().equals(command.get(index + 2))) return true;
        }
        return false;
    }

    private static boolean hasBind(List<String> command, Path source, Path destination) {
        for (int index = 0; index + 2 < command.size(); index++) {
            if ("--bind".equals(command.get(index))
                    && source.toString().equals(command.get(index + 1))
                    && destination.toString().equals(command.get(index + 2))) return true;
        }
        return false;
    }

    private static boolean hasArgumentAfter(List<String> command, String option, String argument) {
        for (int index = 0; index + 1 < command.size(); index++)
            if (option.equals(command.get(index)) && argument.equals(command.get(index + 1))) return true;
        return false;
    }

}
