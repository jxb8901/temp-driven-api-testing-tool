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

    @Test void managedLinuxCommandPlanHidesProtectedRootsAndMountsOnlyTheOwnedTreeAndOutput() throws Exception {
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
        // The layout starts from an empty tmpfs root instead of binding the host root
        // read-only, so /att-managed-source and /att-output can be created inside the
        // sandbox and protected host paths are absent rather than masked.
        assertFalse(hasReadOnlyBind(command, Paths.get("/"), Paths.get("/")),
                "The host root must not be bound into the managed sandbox");
        assertTrue(hasArgumentAfter(command, "--tmpfs", "/"));
        assertTrue(command.indexOf("--tmpfs") < command.indexOf(SourceSnapshotIsolation.MANAGED_SOURCE_MOUNT),
                "The tmpfs root must be mounted before the managed source destination is created");
        for (Path protectedRoot : Arrays.asList(data, packageRegistry, configRoot, home)) {
            assertFalse(hasArgumentAfter(command, "--tmpfs", protectedRoot.toRealPath().toString()),
                    "Protected roots are absent from the empty root, not tmpfs-masked");
            assertFalse(hasReadOnlyBind(command, protectedRoot.toRealPath(), protectedRoot.toRealPath()),
                    "Protected roots must not be bound into the managed sandbox");
        }
        // A runtime path that would expose a protected tree, and a relative classpath
        // entry that cannot be bound, both fail closed.
        assertThrows(java.io.IOException.class, () -> SourceSnapshotIsolation.managedCommandPlan(
                Arrays.asList("/bin/java", "-cp", data.toRealPath().toString(), "att.worker.WorkerMain"),
                managed, output, new SourceSnapshotIsolation.ProtectedRoots(data, Arrays.asList(packageRegistry), configRoot, home),
                "Linux", "/usr/bin/bwrap"));
        assertThrows(java.io.IOException.class, () -> SourceSnapshotIsolation.managedCommandPlan(
                Arrays.asList("/bin/java", "-cp", "worker-libs/*", "att.worker.WorkerMain"),
                managed, output, new SourceSnapshotIsolation.ProtectedRoots(data, Arrays.asList(packageRegistry), configRoot, home),
                "Linux", "/usr/bin/bwrap"));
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

    @Test void managedLinuxPlanRejectsProtectedRootsUnderSystemMountsAndAliases() throws Exception {
        Path systemRoot=Files.createDirectories(temporary.resolve("fake-linux-root"));
        Files.createDirectories(systemRoot.resolve("usr/local/share"));
        Files.createDirectories(systemRoot.resolve("usr/bin"));
        Files.createSymbolicLink(systemRoot.resolve("bin"),Paths.get("usr/bin"));
        Path data=Files.createDirectories(temporary.resolve("system-mount-data"));
        Path live=Files.createDirectories(temporary.resolve("system-mount-packages"));
        Path home=Files.createDirectories(temporary.resolve("system-mount-home"));
        Path managed=Files.createDirectories(data.resolve("managed-sources/managed/M0123456789abcdef0123456789abcdef"));
        Files.createDirectories(managed.resolve("package"));Files.createDirectories(managed.resolve("config"));
        Path output=Files.createDirectories(data.resolve("jobs/J0123456789ABCDEF/output"));
        for(Path config:Arrays.asList(
                Files.createDirectories(systemRoot.resolve("usr/local/share/registered-config")),
                Files.createDirectories(systemRoot.resolve("bin/alias-config")))) {
            SourceSnapshotIsolation.ProtectedRoots roots=
                    new SourceSnapshotIsolation.ProtectedRoots(data,Arrays.asList(live),config,home);
            assertThrows(java.io.IOException.class,()->SourceSnapshotIsolation.managedCommandPlan(
                    Arrays.asList("/usr/bin/java","-cp","/tmp/worker.jar","att.worker.WorkerMain"),
                    managed,output,roots,"Linux","/usr/bin/bwrap",systemRoot));
        }
    }

    @Test void linuxManagedMountProtectsScratchInputsAndAllowsOnlyJobOutput() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue("1".equals(System.getenv("ATT_TEST_MANAGED_MOUNT")),
                "Requires the Linux CI runner with bubblewrap configured");
        Path data=Files.createDirectory(temporary.resolve("data"));
        Path live=Files.createDirectory(temporary.resolve("live"));
        Path config=Files.createDirectory(temporary.resolve("global"));
        Path home=Files.createDirectory(temporary.resolve("home"));
        Path tree=Files.createDirectories(data.resolve("sources/owned"));
        Path output=Files.createDirectories(data.resolve("jobs/one/output"));
        Files.createDirectory(tree.resolve("config"));
        Path file=Files.createDirectory(tree.resolve("package")).resolve("fixture");
        Files.write(file,new byte[]{42});
        // Runtime dependency delivery: one classpath JAR outside the protected roots must
        // be readable inside, while its sibling secret file must stay hidden.
        Path runtime=Files.createDirectory(temporary.resolve("runtime"));
        Path runtimeJar=runtime.resolve("runtime-fixture.jar");
        try(java.util.jar.JarOutputStream jar=new java.util.jar.JarOutputStream(Files.newOutputStream(runtimeJar))) {
            jar.putNextEntry(new java.util.jar.JarEntry("runtime-fixture.txt"));
            jar.write(new byte[]{43});
            jar.closeEntry();
        }
        Path runtimeSecret=Files.write(runtime.resolve("secret.txt"),new byte[]{9});
        Path siblingOutput=Files.createDirectories(data.resolve("jobs/two/output"));
        Files.write(siblingOutput.resolve("result"),new byte[]{8});
        String classpath=Paths.get(MountCheck.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                +java.io.File.pathSeparator+runtimeJar.toRealPath();
        List<String> worker=new ArrayList<String>(Arrays.asList(
                Paths.get(System.getProperty("java.home"),"bin","java").toString(),"-cp",
                classpath,MountCheck.class.getName()));
        for(Path root:Arrays.asList(data,live,config,home)) {
            worker.add(Files.write(root.resolve("private-fixture"),new byte[]{7}).toRealPath().toString());
        }
        worker.add(runtimeSecret.toRealPath().toString());
        worker.add(siblingOutput.resolve("result").toRealPath().toString());
        List<String> plan=SourceSnapshotIsolation.managedCommandPlan(worker,tree,output,
                new SourceSnapshotIsolation.ProtectedRoots(data,Arrays.asList(live),config,home),
                System.getProperty("os.name"));
        ProcessBuilder builder=new ProcessBuilder(plan).inheritIO();
        builder.environment().put("ATT_FIXTURE_PARENT_ONLY","present");
        Process child=builder.start();
        try {
            assertTrue(child.waitFor(30,java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(0,child.exitValue());
            assertEquals(42,Files.readAllBytes(file)[0]);
            assertEquals(42,Files.readAllBytes(output.resolve("result"))[0]);
            assertEquals(42,Files.readAllBytes(output.resolve("descendant-result"))[0]);
            assertEquals(8,Files.readAllBytes(siblingOutput.resolve("result"))[0],
                    "A sibling Job output must be neither visible nor writable");
            assertFalse(Files.exists(tree.resolve("package/evil")),
                    "Neither the Worker nor its descendants may write the managed source");
        } finally {
            if(child.isAlive())child.destroyForcibly().waitFor();
        }
    }

    public static final class MountCheck {
        public static void main(String[] args) throws Exception {
            if(System.getenv("ATT_FIXTURE_PARENT_ONLY")!=null)throw new AssertionError("Inherited environment");
            for(String hidden:args)if(!Files.notExists(Paths.get(hidden)))throw new AssertionError("Visible fixture: "+hidden);
            Path input=Paths.get("/att-managed-source/package/fixture");
            byte[] bytes=Files.readAllBytes(input);
            if(!Files.getFileStore(input).isReadOnly())throw new AssertionError("Writable source mount");
            Files.write(Paths.get("/att-output/result"),bytes);
            // The classpath JAR bound as a runtime dependency must be readable, proving
            // positive Worker execution with delivered runtime dependencies.
            try(java.io.InputStream resource=MountCheck.class.getResourceAsStream("/runtime-fixture.txt")) {
                if(resource==null||resource.read()!=43)throw new AssertionError("Runtime dependency not delivered");
            }
            // The tmpfs root itself is not writable; only /tmp and /att-output are.
            try {
                Files.write(Paths.get("/att-evil"),bytes);
                throw new AssertionError("Writable sandbox root");
            } catch(java.io.IOException expected) { }
            Path temporaryFile=Files.write(Paths.get("/tmp/att-mount-check"),bytes);
            Files.delete(temporaryFile);
            // Descendants inherit the same boundary: they can read the source and write
            // the Job output, but cannot write the source or see protected fixtures.
            Process descendant=new ProcessBuilder("/bin/sh","-c",
                    "cat /att-managed-source/package/fixture > /att-output/descendant-result"
                    +" && ! touch /att-managed-source/package/evil 2>/dev/null"
                    +" && test ! -e \"$1\"","sh",args[0])
                    .redirectErrorStream(true).start();
            if(!descendant.waitFor(30,java.util.concurrent.TimeUnit.SECONDS)||descendant.exitValue()!=0)
                throw new AssertionError("Descendant escaped or could not use the managed boundary");
        }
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
