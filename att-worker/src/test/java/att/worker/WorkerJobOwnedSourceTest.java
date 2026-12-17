package att.worker;

import att.exec.JobSourceInventory;
import att.server.api.WorkerRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkerJobOwnedSourceTest {
    @TempDir Path temp;

    @Test void workerExecutesFromTheCapturedJobTreeAndRejectsStaleIdentity() throws Exception {
        Path packageRoot = Files.createDirectories(temp.resolve("registered/package"));
        Path configRoot = Files.createDirectories(temp.resolve("registered/runtime"));
        Files.write(packageRoot.resolve("package.yaml"),
                ("schemaVersion: att-package/v2\nresources: {flowRoot: custom-flows, testcaseRoot: testcase}\n")
                        .getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(packageRoot.resolve("custom-flows/payments"));
        Files.createDirectories(packageRoot.resolve("testcase/payments"));
        Files.write(packageRoot.resolve("custom-flows/payments/flow.yaml"),
                ("schemaVersion: att-flow/v3.6\nid: payments.offline.v1\nname: Offline\n"
                        + "description: Job-owned Worker fixture.\nactions:\n  note:\n    type: log\n    message: job-source\n")
                        .getBytes(StandardCharsets.UTF_8));
        Files.write(packageRoot.resolve("testcase/payments/testcase.yaml"),
                ("schemaVersion: att-testcase/v1\nid: payments.offline\nflow: payments.offline.v1\n"
                        + "name: Offline\ndescription: Job-owned Worker fixture.\ninputs: {}\n")
                        .getBytes(StandardCharsets.UTF_8));
        Path config = Files.createDirectories(configRoot.resolve("config")).resolve("config.yaml");
        Files.write(config, ("schemaVersion: att-config/v2.15\nenvironment: SIT\n"
                + "templates: {root: templates}\ntestcase: {root: testcase}\n")
                .getBytes(StandardCharsets.UTF_8));

        Path job = Files.createDirectories(temp.resolve("att-home/jobs/J0123456789ABCDEF"));
        Path output = Files.createDirectories(job.resolve("output"));
        List<JobSourceInventory.Root> roots = new ArrayList<JobSourceInventory.Root>();
        roots.add(new JobSourceInventory.Root("package", packageRoot, Collections.<Path>emptyList()));
        roots.add(new JobSourceInventory.Root("config", configRoot, Collections.<Path>emptyList()));
        JobSourceInventory.Manifest approved = JobSourceInventory.inspect(roots);
        JobSourceInventory.Capture capture = JobSourceInventory.capture(roots, approved.digest(), job);

        WorkerRequest request = new WorkerRequest();
        request.protocolVersion = WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL;
        request.jobId = "J0123456789ABCDEF";
        request.command = "run";
        request.registeredPackageId = "fixture-package";
        request.environment = "SIT";
        request.outputDirectory = output.toRealPath().toString();
        request.sourceSnapshotDirectory = capture.sourceRoot().toString();
        request.sourceSnapshotConfigPath = "config/config.yaml";
        request.setExpectedExecutionRevisionDigest(approved.digest());
        request.nativeSuiteDefinitionIds = Collections.singletonList("payments.offline");
        request.nativeSuiteQualifiedCaseIds = Collections.singletonList("payments.offline.default");
        Map<String, String> sourcePaths = new LinkedHashMap<String, String>();
        sourcePaths.put("payments.offline", "testcase/payments/testcase.yaml");
        request.nativeSuiteSourcePaths = sourcePaths;
        request.maxSourceBytes = 1048576;
        request.maxResponseBytes = 262144;
        request.safeTextSources = Collections.emptyList();
        request.externalTextSources = Collections.emptyList();
        request.externalSourceRoots = Collections.emptyList();
        request.redactionEnabled = true;
        request.sensitivePaths = Collections.emptyList();
        request.sensitiveFieldPatterns = Collections.emptyList();

        String java = Paths.get(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java").toString();
        Process process = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                WorkerMain.class.getName()).start();
        ObjectMapper mapper = new ObjectMapper();
        process.getOutputStream().write(mapper.writeValueAsBytes(request));
        process.getOutputStream().close();
        String stdout = read(process.getInputStream());
        String stderr = read(process.getErrorStream());
        assertEquals(0, process.waitFor(), stderr + "\n" + stdout);
        JsonNode terminal = null;
        for (String line : stdout.trim().split("\\R")) {
            JsonNode event = mapper.readTree(line);
            if ("RESULT".equals(event.path("type").asText())) terminal = event;
        }
        assertTrue(terminal != null, stdout);
        assertEquals("PASS", terminal.path("status").asText(), terminal.toString());
        assertEquals("payments.offline.default",
                terminal.path("result").path("summary").path("cases").path(0)
                        .path("qualifiedCaseId").asText(), terminal.toString());
        assertTrue(Files.isDirectory(capture.sourceRoot().resolve("package")));
        assertTrue(Files.isRegularFile(capture.sourceRoot().resolve("config/config/config.yaml")));
        assertEquals(approved.digest(), WorkerSourceSnapshot.jobSourceDigest(
                capture.sourceRoot().resolve("package"), capture.sourceRoot().resolve("config")),
                "A successful Worker execution must leave the Job-owned source tree unchanged");
        assertFalse(Files.exists(capture.sourceRoot().resolve("file-plans.bin")),
                "The direct Job source protocol must not require the legacy compiled-plan sidecar");

        request.setExpectedExecutionRevisionDigest(repeat('f'));
        assertThrows(java.io.IOException.class, () -> WorkerSourceSnapshot.stage(request));
    }

    @Test void measuresInventoryAndFingerprintWorkOnASyntheticJobTree() throws Exception {
        Path packageRoot = Files.createDirectories(temp.resolve("timing/package"));
        Path configRoot = Files.createDirectories(temp.resolve("timing/runtime"));
        Files.createDirectories(packageRoot.resolve("synthetic"));
        byte[] payload = new byte[1024];
        java.util.Arrays.fill(payload, (byte) 'x');
        for (int i = 0; i < 512; i++) {
            Path directory = packageRoot.resolve("synthetic").resolve(String.format("group-%02d", i / 32));
            Files.createDirectories(directory);
            Files.write(directory.resolve(String.format("entry-%04d.dat", i)), payload);
        }
        Path config = Files.createDirectories(configRoot.resolve("config")).resolve("config.yaml");
        Files.write(config, ("schemaVersion: att-config/v2.15\nenvironment: SIT\n"
                + "templates: {root: templates}\ntestcase: {root: testcase}\n")
                .getBytes(StandardCharsets.UTF_8));

        Path job = Files.createDirectories(temp.resolve("timing/jobs/J0123456789ABCDEF"));
        Path output = Files.createDirectories(job.resolve("output"));
        List<JobSourceInventory.Root> roots = new ArrayList<JobSourceInventory.Root>();
        roots.add(new JobSourceInventory.Root("package", packageRoot, Collections.<Path>emptyList()));
        roots.add(new JobSourceInventory.Root("config", configRoot, Collections.<Path>emptyList()));
        JobSourceInventory.Manifest approved = JobSourceInventory.inspect(roots);
        JobSourceInventory.Capture capture = JobSourceInventory.capture(roots, approved.digest(), job);

        WorkerRequest request = new WorkerRequest();
        request.protocolVersion = WorkerRequest.JOB_OWNED_SOURCE_PROTOCOL;
        request.jobId = "J0123456789ABCDEF";
        request.command = "run";
        request.registeredPackageId = "synthetic-timing";
        request.outputDirectory = output.toRealPath().toString();
        request.sourceSnapshotDirectory = capture.sourceRoot().toString();
        request.sourceSnapshotConfigPath = "config/config.yaml";
        request.setExpectedExecutionRevisionDigest(approved.digest());

        long workerStartupStarted = System.nanoTime();
        try (WorkerSourceSnapshot snapshot = WorkerSourceSnapshot.stage(request)) {
            long workerStartupNanos = System.nanoTime() - workerStartupStarted;
            long startupInventoryStarted = System.nanoTime();
            assertEquals(approved.digest(), WorkerSourceSnapshot.jobSourceDigest(
                    snapshot.packageRoot, snapshot.configRoot));
            long startupInventoryNanos = System.nanoTime() - startupInventoryStarted;
            long startupFingerprintStarted = System.nanoTime();
            String startupFingerprint = WorkerSourceSnapshot.executionTreeFingerprint(snapshot.directory);
            long startupFingerprintNanos = System.nanoTime() - startupFingerprintStarted;

            long workerFinishCheckStarted = System.nanoTime();
            snapshot.verifyUnchanged();
            long workerFinishCheckNanos = System.nanoTime() - workerFinishCheckStarted;
            long finishInventoryStarted = System.nanoTime();
            assertEquals(approved.digest(), WorkerSourceSnapshot.jobSourceDigest(
                    snapshot.packageRoot, snapshot.configRoot));
            long finishInventoryNanos = System.nanoTime() - finishInventoryStarted;
            long finishFingerprintStarted = System.nanoTime();
            assertEquals(startupFingerprint, WorkerSourceSnapshot.executionTreeFingerprint(snapshot.directory));
            long finishFingerprintNanos = System.nanoTime() - finishFingerprintStarted;

            System.out.printf("synthetic-job-source-timing files=%d bytes=%d workerStartupNs=%d "
                            + "startupInventoryNs=%d startupFingerprintNs=%d workerFinishCheckNs=%d "
                            + "finishInventoryNs=%d finishFingerprintNs=%d%n",
                    approved.entries().size(), approved.totalBytes(), workerStartupNanos,
                    startupInventoryNanos, startupFingerprintNanos, workerFinishCheckNanos,
                    finishInventoryNanos, finishFingerprintNanos);
        }
    }

    private static String repeat(char character) {
        char[] value = new char[64];
        java.util.Arrays.fill(value, character);
        return new String(value);
    }

    private static String read(java.io.InputStream input) throws Exception {
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
        return new String(output.toByteArray(), StandardCharsets.UTF_8);
    }
}
