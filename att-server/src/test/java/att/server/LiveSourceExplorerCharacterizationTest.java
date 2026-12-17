package att.server;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LiveSourceExplorerCharacterizationTest {
    @Test void explorerRefreshReadsUpdatedLiveTemplateWithoutRestartAndLeavesLegacySnapshotUnchanged() throws Exception {
        Path target = Path.of("target").toAbsolutePath().normalize();
        Files.createDirectories(target);
        Path temp = Files.createTempDirectory(target, "issue-512-live-explorer-");
        try {
            Path allowed = Files.createDirectories(temp.resolve("packages"));
            Path packageRoot = Files.createDirectories(allowed.resolve("p"));
            Files.createDirectories(packageRoot.resolve("testcase"));
            Path template = Files.createDirectories(packageRoot.resolve("templates/PAYMENT"))
                    .resolve("template.yaml");
            byte[] original = templateBytes("log");
            Files.write(template, original);
            Files.writeString(packageRoot.resolve("package.yaml"),
                    "schemaVersion: att-package/v1\nmetadata:\n  name: Synthetic Explorer refresh fixture\n",
                    StandardCharsets.UTF_8);

            Path javaBin = Path.of(System.getProperty("java.home"), "bin",
                    System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java");
            Path runtimeConfig = Files.createDirectories(temp.resolve("runtime/config")).resolve("config.yaml");
            Files.writeString(runtimeConfig,
                    "schemaVersion: att-config/v2.12\nenvironment: SIT\nenvironments:\n  SIT: {}\n"
                            + "testcase: {root: testcase}\ntemplates: {root: templates}\n",
                    StandardCharsets.UTF_8);
            Path serverConfig = temp.resolve("server.yaml");
            Files.writeString(serverConfig,
                    "server:\n  runtimeConfigPath: " + ServerRuntimeTestSupport.yaml(runtimeConfig)
                            + "\n  dataDir: " + ServerRuntimeTestSupport.yaml(temp.resolve("server-data"))
                            + "\n  javaExecutable: " + ServerRuntimeTestSupport.yaml(javaBin)
                            + "\n  inspection:\n    maxConcurrent: 1\n    queuedLimit: 2\n"
                            + "    timeoutMs: 30000\n    heapMaxMb: 256\n    redaction:\n      enabled: true\n"
                            + "  security:\n    checkCrossOrigin: true\nworkers: {}\npackages:\n"
                            + "  allowedRoots:\n    - " + ServerRuntimeTestSupport.yaml(allowed)
                            + "\n  entries:\n    p: " + ServerRuntimeTestSupport.yaml(packageRoot) + "\n",
                    StandardCharsets.UTF_8);

            Path libs = Files.createDirectory(temp.resolve("WEB-INF-lib"));
            ServerRuntimeTestSupport.addModuleJar(libs, "att-worker", Path.of("att-worker/target/classes"));
            ServerRuntimeTestSupport.addModuleJar(libs, "att-engine", Path.of("att-engine/target/classes"));
            ServerRuntimeTestSupport.addModuleJar(libs, "att-server-api", Path.of("att-server-api/target/classes"));
            ServerRuntimeTestSupport.addModuleJar(libs, "att-security", Path.of("att-security/target/classes"));
            ServerRuntimeTestSupport.addWorkerClasspathJars(libs);

            try (ServerRuntime runtime = new ServerRuntime(ServerConfig.load(serverConfig), libs.toString())) {
                Path retainedTemplate = runtime.packageRoot("p").resolve("templates/PAYMENT/template.yaml");
                assertTrue(Files.isRegularFile(retainedTemplate), "The legacy revision snapshot should exist at startup");
                byte[] retainedSnapshot = Files.readAllBytes(retainedTemplate);
                assertArrayEquals(original, retainedSnapshot);

                Map<String, Object> before = runtime.inspectResource("p", "list", "template", null,
                        null, 10, null, "alice");
                String beforeRevision = String.valueOf(before.get("revisionDigest"));
                String beforeResourceId = firstResourceId(before);
                Map<String, Object> beforeSource = runtime.inspectResource("p", "source", "template",
                        beforeResourceId, null, 1, null, "alice");
                assertEquals(Boolean.TRUE, beforeSource.get("available"), beforeSource.toString());
                assertTrue(String.valueOf(beforeSource.get("text")).contains("name: PAYMENT"),
                        beforeSource.toString());
                Map<String, Object> validBeforeChange = runtime.validateVNext(
                        templateValidationPlan(beforeResourceId), "alice");
                assertEquals("PASS", validBeforeChange.get("overallStatus"), validBeforeChange.toString());

                Files.write(template, templateBytes("unsupported-synthetic-action"));
                assertFalse(java.util.Arrays.equals(original, Files.readAllBytes(template)));
                Map<String, Object> invalidAfterChange = runtime.validateVNext(
                        templateValidationPlan(beforeResourceId), "alice");
                String validationAfterChange = ServerRuntime.JSON.writeValueAsString(invalidAfterChange);
                assertEquals("INVALID", invalidAfterChange.get("overallStatus"), validationAfterChange);
                assertTrue(validationAfterChange.contains("ATT-TPL-001"), validationAfterChange);
                assertTrue(validationAfterChange.contains("templates/PAYMENT/template.yaml"), validationAfterChange);

                Map<String, Object> refreshed = runtime.inspectResource("p", "list", "template", null,
                        null, 10, null, "name", "asc", null, true, "alice");
                assertNotEquals(beforeRevision, refreshed.get("revisionDigest"),
                        "Explorer refresh should report the current live source revision");
                String refreshedResourceId = firstResourceId(refreshed);
                Map<String, Object> refreshedSource = runtime.inspectResource("p", "source", "template",
                        refreshedResourceId, null, 1, null, "alice");
                String refreshedText = String.valueOf(refreshedSource.get("text"));
                assertEquals(Boolean.TRUE, refreshedSource.get("available"), refreshedSource.toString());
                assertTrue(refreshedText.contains("name: PAYMENT"), refreshedText);

                assertArrayEquals(retainedSnapshot, Files.readAllBytes(retainedTemplate),
                        "Refreshing Explorer must not rewrite the retained legacy revision");
                assertTrue(runtime.store.jobIds(10).isEmpty(), "Explorer refresh must not create an execution Job");
            }
        } finally {
            deleteTree(temp);
        }
    }

    private static byte[] templateBytes(String actionType) {
        return ("schemaVersion: att-template/v3.6\nname: PAYMENT\n"
                + "description: Synthetic live-source refresh\nactions:\n"
                + "  note:\n    type: " + actionType + "\n    message: fixed-synthetic-message\n")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static com.fasterxml.jackson.databind.JsonNode templateValidationPlan(String resourceId) {
        return ServerRuntime.JSON.valueToTree(Map.of("command", "validate", "targetKind", "template",
                "packageId", "p", "target", resourceId, "environment", "SIT"));
    }

    private static String firstResourceId(Map<String, Object> page) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) page.get("items");
        assertEquals(1, items.size(), page.toString());
        return String.valueOf(items.get(0).get("resourceId"));
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        List<Path> paths;
        try (Stream<Path> entries = Files.walk(root)) {
            paths = entries.toList();
        }
        // Source revision snapshots intentionally have read-only directories. Reopen
        // only this test-owned tree after Runtime has closed so teardown can remove it.
        for (Path path : paths) {
            if (Files.isSymbolicLink(path) || !Files.isDirectory(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
            try {
                java.util.EnumSet<java.nio.file.attribute.PosixFilePermission> writable =
                        java.util.EnumSet.noneOf(java.nio.file.attribute.PosixFilePermission.class);
                writable.addAll(Files.getPosixFilePermissions(path, java.nio.file.LinkOption.NOFOLLOW_LINKS));
                writable.add(java.nio.file.attribute.PosixFilePermission.OWNER_READ);
                writable.add(java.nio.file.attribute.PosixFilePermission.OWNER_WRITE);
                writable.add(java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE);
                Files.setPosixFilePermissions(path, writable);
            } catch (UnsupportedOperationException unsupported) {
                path.toFile().setReadable(true, true);
                path.toFile().setWritable(true, true);
                path.toFile().setExecutable(true, true);
            }
        }
        for (Path path : paths.stream().sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
    }
}
