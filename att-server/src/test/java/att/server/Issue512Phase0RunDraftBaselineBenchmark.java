package att.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Opt-in synthetic baseline for the server-side RUN Flow draft endpoint (#502). */
class Issue512Phase0RunDraftBaselineBenchmark {
    @TempDir Path temp;

    @Test void writesSyntheticRunFlowDraftLatencyReport() throws Exception {
        assumeTrue(Boolean.getBoolean("att.server.benchmark.runDraft"), "opt-in local benchmark");
        int warmups = integerProperty("att.server.benchmark.runDraft.warmups", 2, 0);
        int runs = integerProperty("att.server.benchmark.runDraft.runs", 10, 1);
        int largePackageTemplates = integerProperty("att.server.benchmark.runDraft.largeTemplates", 100, 1);

        Path packageRoots = Files.createDirectories(temp.resolve("packages"));
        Path smallRoot = createPackage(packageRoots.resolve("small"), 0);
        Path largeRoot = createPackage(packageRoots.resolve("large"), largePackageTemplates);
        Path runtimeConfig = Files.createDirectories(temp.resolve("runtime-home/config")).resolve("config.yaml");
        Files.writeString(runtimeConfig, "schemaVersion: att-config/v2.12\nenvironment: SIT\n"
                + "environments: {SIT: {}}\ntestcase: {root: testcase}\ntemplates: {root: templates}\n");

        Path javaBin = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win") ? "java.exe" : "java");
        Path serverYaml = temp.resolve("server.yaml");
        Path dataDir = temp.resolve("server-data");
        Files.writeString(serverYaml,
                "server:\n  runtimeConfigPath: " + ServerRuntimeTestSupport.yaml(runtimeConfig)
                        + "\n  dataDir: " + ServerRuntimeTestSupport.yaml(dataDir)
                        + "\n  javaExecutable: " + ServerRuntimeTestSupport.yaml(javaBin)
                        + "\n  inspection:\n    enabled: true\n    maxConcurrent: 1\n    queuedLimit: 2\n    timeoutMs: 60000\n"
                        + "workers: {}\npackages:\n  allowedRoots: [" + ServerRuntimeTestSupport.yaml(packageRoots) + "]\n"
                        + "  entries:\n    small: " + ServerRuntimeTestSupport.yaml(smallRoot)
                        + "\n    large: " + ServerRuntimeTestSupport.yaml(largeRoot) + "\n");
        Path libs = Files.createDirectory(temp.resolve("WEB-INF-lib"));
        for (String module : List.of("att-security", "att-worker", "att-engine", "att-server-api"))
            ServerRuntimeTestSupport.addModuleJar(libs, module, Path.of(module + "/target/classes"));
        ServerRuntimeTestSupport.addWorkerClasspathJars(libs);

        List<Map<String, Object>> packageResults = new ArrayList<>();
        try (ServerRuntime runtime = new ServerRuntime(ServerConfig.load(serverYaml), libs.toString())) {
            for (String packageId : List.of("small", "large"))
                packageResults.add(measurePackage(runtime, packageId,
                        "small".equals(packageId) ? smallRoot : largeRoot, warmups, runs));
        }

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("schemaVersion", "att-issue-512-run-draft-baseline/v1");
        report.put("measuredAt", Instant.now().toString());
        report.put("commit", System.getProperty("att.server.benchmark.runDraft.revision", "unspecified"));
        report.put("runtime", Map.of("attVersion", ServerBuildInfo.PRODUCT,
                "javaVersion", System.getProperty("java.version"), "os", System.getProperty("os.name"),
                "osVersion", System.getProperty("os.version"), "architecture", System.getProperty("os.arch"),
                "availableProcessors", Runtime.getRuntime().availableProcessors()));
        report.put("fixture", Map.of("target", "templates/flows/simple/flow.yaml",
                "flowActions", 1, "largePackageTemplates", largePackageTemplates));
        report.put("settings", Map.of("warmupsPerPackage", warmups, "measuredRunsPerPackage", runs,
                "measurement", "ServerRuntime.createRunDraft; excludes HTTP, browser rendering, and Job execution"));
        report.put("packages", packageResults);

        Path output = Path.of(System.getProperty("att.server.benchmark.runDraft.output",
                "att-server/target/issue-512-run-draft-baseline.json")).toAbsolutePath().normalize();
        Files.createDirectories(output.getParent());
        Files.writeString(output, ServerRuntime.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report));
        System.out.println("RUN Flow draft baseline written to " + output);
    }

    private Map<String, Object> measurePackage(ServerRuntime runtime, String packageId, Path packageRoot,
                                               int warmups, int runs) throws Exception {
        String principal = "phase0-benchmark-" + packageId;
        long coldStarted = System.nanoTime();
        createDraft(runtime, packageId, principal);
        double coldMs = elapsedMs(coldStarted);

        for (int i = 0; i < warmups; i++) createDraft(runtime, packageId, principal);
        List<Double> samples = new ArrayList<>();
        for (int i = 0; i < runs; i++) {
            long started = System.nanoTime();
            createDraft(runtime, packageId, principal);
            samples.add(elapsedMs(started));
        }
        List<Double> sorted = samples.stream().sorted(Comparator.naturalOrder()).toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("packageId", packageId);
        result.put("fileCount", regularFileCount(packageRoot));
        result.put("sourceBytes", regularFileBytes(packageRoot));
        result.put("firstCallMs", coldMs);
        result.put("measuredRuns", runs);
        result.put("warmP50Ms", percentile(sorted, 0.50));
        result.put("warmP95Ms", percentile(sorted, 0.95));
        result.put("samplesMs", samples);
        return result;
    }

    private void createDraft(ServerRuntime runtime, String packageId, String principal) throws Exception {
        var body = ServerRuntime.JSON.createObjectNode();
        body.put("schemaVersion", RunDefinition.VERSION);
        body.put("executionType", "run");
        body.put("packageId", packageId);
        body.put("environment", "SIT");
        body.set("target", ServerRuntime.JSON.valueToTree(Map.of("type", "flow", "id", "simple.flow.v1")));
        body.set("input", ServerRuntime.JSON.createObjectNode());
        runtime.createRunDraft(body, principal);
    }

    private Path createPackage(Path root, int unrelatedTemplates) throws Exception {
        Files.createDirectories(root.resolve("testcase"));
        Files.createDirectories(root.resolve("templates/flows/simple"));
        Files.writeString(root.resolve("templates/flows/simple/flow.yaml"),
                "schemaVersion: att-flow/v3.6\nid: simple.flow.v1\nname: Phase 0 benchmark Flow\n"
                        + "description: Synthetic selected Flow\nactions:\n  show: {type: log, message: ready}\n");
        for (int i = 0; i < unrelatedTemplates; i++) {
            String id = String.format(java.util.Locale.ROOT, "UNRELATED_%04d", i);
            Path descriptor = Files.createDirectories(root.resolve("templates/other").resolve(id)).resolve("template.yaml");
            Files.writeString(descriptor, "schemaVersion: att-template/v3.6\nname: " + id
                    + "\ndescription: Synthetic unrelated resource\nactions:\n  show: {type: log, message: ready}\n");
        }
        return root;
    }

    private static int regularFileCount(Path root) throws Exception {
        try (var paths = Files.walk(root)) { return (int) paths.filter(Files::isRegularFile).count(); }
    }

    private static long regularFileBytes(Path root) throws Exception {
        try (var paths = Files.walk(root)) { return paths.filter(Files::isRegularFile).mapToLong(path -> {
            try { return Files.size(path); } catch (Exception unavailable) { return 0L; }
        }).sum(); }
    }

    private static double elapsedMs(long start) { return (System.nanoTime() - start) / 1_000_000.0; }

    private static double percentile(List<Double> sorted, double fraction) {
        return sorted.isEmpty() ? 0 : sorted.get(Math.max(0, (int) Math.ceil(sorted.size() * fraction) - 1));
    }

    private static int integerProperty(String name, int fallback, int minimum) {
        int value = Integer.getInteger(name, fallback);
        if (value < minimum) throw new IllegalArgumentException(name + " must be at least " + minimum);
        return value;
    }
}
