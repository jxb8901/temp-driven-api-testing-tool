package att.server;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Principal;
import java.lang.reflect.Proxy;
import java.util.Comparator;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
                runtime.auth.createUser("alice", "Alice", "synthetic Explorer test password", "USER");
                Path retainedTemplate = runtime.packageRoot("p").resolve("templates/PAYMENT/template.yaml");
                assertTrue(Files.isRegularFile(retainedTemplate), "The legacy revision snapshot should exist at startup");
                byte[] retainedSnapshot = Files.readAllBytes(retainedTemplate);
                assertArrayEquals(original, retainedSnapshot);

                ApiServlet servlet = servlet(runtime);
                Captured beforeResponse = invoke(servlet, "GET", "/packages/p/resources",
                        Map.of("type", "template", "limit", "10"), new byte[0]);
                com.fasterxml.jackson.databind.JsonNode before = json(beforeResponse);
                assertEquals(200, beforeResponse.status, beforeResponse.bodyText());
                String beforeRevision = beforeResponse.headers.get("X-ATT-Inspection-Revision");
                assertNotNull(beforeRevision, beforeResponse.headers.toString());
                String beforeResourceId = firstResourceId(before);
                Captured beforeSourceResponse = invoke(servlet, "GET", sourcePath(beforeResourceId),
                        Collections.emptyMap(), new byte[0]);
                com.fasterxml.jackson.databind.JsonNode beforeSource = json(beforeSourceResponse);
                String beforeText = beforeSource.path("text").asText();
                assertEquals(200, beforeSourceResponse.status, beforeSourceResponse.bodyText());
                assertTrue(beforeSource.path("available").asBoolean(), beforeSource.toString());
                assertTrue(beforeSource.path("redacted").asBoolean(), beforeSource.toString());
                assertEquals("sanitized", beforeSource.path("projectionKind").asText(), beforeSource.toString());
                assertTrue(beforeText.contains("name: PAYMENT"), beforeText);
                String beforeSourceRevision = beforeSourceResponse.headers.get("X-ATT-Inspection-Revision");
                assertNotNull(beforeSourceRevision, beforeSourceResponse.headers.toString());
                assertFalse(beforeText.contains("type: log"),
                        "Redaction intentionally hides the authored action block in the Source projection");
                assertFalse(beforeText.contains("fixed-synthetic-message"),
                        "The redacted Source response must not disclose the synthetic free-form action message");
                Captured validBeforeResponse = invoke(servlet, "POST", "/validation", Collections.emptyMap(),
                        ServerRuntime.JSON.writeValueAsBytes(templateValidationPlan(beforeResourceId)));
                com.fasterxml.jackson.databind.JsonNode validBeforeChange = json(validBeforeResponse);
                assertEquals(200, validBeforeResponse.status, validBeforeResponse.bodyText());
                assertEquals("PASS", validBeforeChange.path("overallStatus").asText(), validBeforeChange.toString());

                Files.write(template, templateBytes("unsupported-synthetic-action"));
                assertFalse(java.util.Arrays.equals(original, Files.readAllBytes(template)));
                Captured invalidAfterResponse = invoke(servlet, "POST", "/validation", Collections.emptyMap(),
                        ServerRuntime.JSON.writeValueAsBytes(templateValidationPlan(beforeResourceId)));
                com.fasterxml.jackson.databind.JsonNode invalidAfterChange = json(invalidAfterResponse);
                assertEquals(200, invalidAfterResponse.status, invalidAfterResponse.bodyText());
                assertEquals("INVALID", invalidAfterChange.path("overallStatus").asText(), invalidAfterChange.toString());
                assertTrue(invalidAfterChange.toString().contains("ATT-TPL-001"), invalidAfterChange.toString());
                assertTrue(invalidAfterChange.toString().contains("templates/PAYMENT/template.yaml"),
                        invalidAfterChange.toString());

                Captured refreshedResponse = invoke(servlet, "GET", "/packages/p/resources",
                        Map.of("type", "template", "limit", "10", "refresh", "true"), new byte[0]);
                com.fasterxml.jackson.databind.JsonNode refreshed = json(refreshedResponse);
                assertEquals(200, refreshedResponse.status, refreshedResponse.bodyText());
                String refreshedRevision = refreshedResponse.headers.get("X-ATT-Inspection-Revision");
                assertNotNull(refreshedRevision, refreshedResponse.headers.toString());
                assertNotEquals(beforeRevision, refreshedRevision,
                        "Explorer refresh should fence the list response to the current live source revision");
                String refreshedResourceId = firstResourceId(refreshed);
                Captured refreshedSourceResponse = invoke(servlet, "GET", sourcePath(refreshedResourceId),
                        Collections.emptyMap(), new byte[0]);
                com.fasterxml.jackson.databind.JsonNode refreshedSource = json(refreshedSourceResponse);
                String refreshedText = refreshedSource.path("text").asText();
                assertEquals(200, refreshedSourceResponse.status, refreshedSourceResponse.bodyText());
                assertTrue(refreshedSource.path("available").asBoolean(), refreshedSource.toString());
                assertTrue(refreshedSource.path("redacted").asBoolean(), refreshedSource.toString());
                assertEquals("sanitized", refreshedSource.path("projectionKind").asText(), refreshedSource.toString());
                assertTrue(refreshedText.contains("name: PAYMENT"), refreshedText);
                String refreshedSourceRevision = refreshedSourceResponse.headers.get("X-ATT-Inspection-Revision");
                assertNotNull(refreshedSourceRevision, refreshedSourceResponse.headers.toString());
                assertNotEquals(beforeSourceRevision, refreshedSourceRevision,
                        "The Source response should carry the current live revision fence after refresh");
                assertFalse(refreshedText.contains("type: unsupported-synthetic-action"),
                        "Redaction intentionally hides the authored action block in the Source projection");
                assertFalse(refreshedText.contains("fixed-synthetic-message"),
                        "The redacted Source response must not disclose the synthetic free-form action message");
                assertEquals(beforeText, refreshedText,
                        "With redaction enabled, the safe Source text remains a sanitized projection; the revision fence and Validate result establish the live update");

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

    private static String firstResourceId(com.fasterxml.jackson.databind.JsonNode page) {
        com.fasterxml.jackson.databind.JsonNode items = page.path("items");
        assertEquals(1, items.size(), page.toString());
        return items.path(0).path("resourceId").asText();
    }

    private static String sourcePath(String resourceId) {
        return "/packages/p/resources/template/" + resourceId + "/source";
    }

    private static com.fasterxml.jackson.databind.JsonNode json(Captured response) throws IOException {
        return ServerRuntime.JSON.readTree(response.body());
    }

    private static ApiServlet servlet(ServerRuntime runtime) throws Exception {
        ServletContext context = proxy(ServletContext.class, (self, method, args) ->
                "getAttribute".equals(method.getName()) ? runtime : defaultValue(method.getReturnType()));
        ServletConfig config = proxy(ServletConfig.class, (self, method, args) ->
                "getServletContext".equals(method.getName()) ? context : defaultValue(method.getReturnType()));
        ApiServlet servlet = new ApiServlet();
        servlet.init(config);
        return servlet;
    }

    private static Captured invoke(ApiServlet servlet, String method, String path,
                                  Map<String, String> parameters, byte[] body) throws Exception {
        ServletContext context = servlet.getServletContext();
        Captured captured = new Captured();
        HttpServletRequest request = proxy(HttpServletRequest.class, (self, called, args) -> switch (called.getName()) {
            case "getServletContext" -> context;
            case "getAttribute" -> AuthService.IDENTITY.equals(args[0]) ? "alice" : null;
            case "getMethod" -> method;
            case "getPathInfo" -> path;
            case "getContextPath" -> "";
            case "getParameter" -> parameters.get(args[0]);
            case "getHeader" -> "X-Request-ID".equals(args[0]) ? "issue-512-live-source" : null;
            case "getContentType" -> "application/json";
            case "getUserPrincipal" -> (Principal) () -> "alice";
            case "isUserInRole" -> ((ServerRuntime) context.getAttribute(ServerBootstrap.RUNTIME))
                    .config.authorization.userRole.equals(args[0]);
            case "getInputStream" -> input(body);
            case "getRemoteAddr" -> "127.0.0.1";
            default -> defaultValue(called.getReturnType());
        });
        HttpServletResponse response = proxy(HttpServletResponse.class, (self, called, args) -> {
            switch (called.getName()) {
                case "setStatus" -> captured.status = (Integer) args[0];
                case "getStatus" -> { return captured.status; }
                case "getOutputStream" -> { return captured.stream; }
                case "setHeader" -> captured.headers.put(String.valueOf(args[0]), String.valueOf(args[1]));
                case "setContentType" -> captured.headers.put("Content-Type", String.valueOf(args[0]));
                default -> { }
            }
            return defaultValue(called.getReturnType());
        });
        servlet.service(request, response);
        return captured;
    }

    private static ServletInputStream input(byte[] bytes) {
        ByteArrayInputStream input = new ByteArrayInputStream(bytes);
        return new ServletInputStream() {
            @Override public boolean isFinished() { return input.available() == 0; }
            @Override public boolean isReady() { return true; }
            @Override public void setReadListener(ReadListener listener) { }
            @Override public int read() { return input.read(); }
        };
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, java.lang.reflect.InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return Boolean.FALSE;
        if (type == int.class) return Integer.valueOf(0);
        if (type == long.class) return Long.valueOf(0L);
        if (type == double.class) return Double.valueOf(0d);
        if (type == float.class) return Float.valueOf(0f);
        if (type == short.class) return Short.valueOf((short) 0);
        if (type == byte.class) return Byte.valueOf((byte) 0);
        if (type == char.class) return Character.valueOf('\0');
        return null;
    }

    private static final class Captured {
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        final Map<String, String> headers = new HashMap<>();
        int status = 200;
        final ServletOutputStream stream = new ServletOutputStream() {
            @Override public boolean isReady() { return true; }
            @Override public void setWriteListener(WriteListener listener) { }
            @Override public void write(int value) { output.write(value); }
            @Override public void write(byte[] bytes, int offset, int length) { output.write(bytes, offset, length); }
        };
        byte[] body() { return output.toByteArray(); }
        String bodyText() { return output.toString(StandardCharsets.UTF_8); }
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
