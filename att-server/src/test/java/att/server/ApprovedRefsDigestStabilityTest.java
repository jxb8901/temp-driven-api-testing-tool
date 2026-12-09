package att.server;

import att.Version;
import att.template.FileExpressionResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Engine identity digest must match across exploded classes and a packed Engine jar. */
public class ApprovedRefsDigestStabilityTest {
    @TempDir Path temp;

    @Test void encodeThenOpenUsesForcedDigestIdentityInControlledScope() throws Exception {
        Method digest = FileExpressionResolver.class.getDeclaredMethod("compilerCompatibilityDigest");
        digest.setAccessible(true);
        Field cached = FileExpressionResolver.class.getDeclaredField("cachedCompilerCompatibilityDigest");
        cached.setAccessible(true);
        cached.set(null, null);
        String first = (String) digest.invoke(null);
        String digestIdentity = "digest:" + first;
        try (AutoCloseable ignored = FileExpressionResolver.withApprovedRefsEngineIdentity(
                Version.PRODUCT, digestIdentity)) {
            byte[] bytes = FileExpressionResolver.FileExpressionSnapshot.empty(temp).encodeApprovedReferences();
            String json = new String(bytes, StandardCharsets.UTF_8);
            assertTrue(json.contains("\"engineGitCommit\":\"" + digestIdentity + "\""), json);
            assertEquals(first, digest.invoke(null));
            assertDoesNotThrow(() -> FileExpressionResolver.FileExpressionSnapshot.open(temp, bytes));
        }
        cached.set(null, null);
        assertEquals(first, digest.invoke(null));
    }

    @Test void encodeThenOpenUsesKnownGitCommitWhenConfigured() throws Exception {
        String knownCommit = "test-known-commit-abcdef0123456789";
        try (AutoCloseable ignored = FileExpressionResolver.withApprovedRefsEngineIdentity(
                Version.PRODUCT, knownCommit)) {
            byte[] bytes = FileExpressionResolver.FileExpressionSnapshot.empty(temp).encodeApprovedReferences();
            String json = new String(bytes, StandardCharsets.UTF_8);
            assertTrue(json.contains("\"engineGitCommit\":\"" + knownCommit + "\""), json);
            assertFalse(json.contains("\"engineGitCommit\":\"digest:"), json);
            assertDoesNotThrow(() -> FileExpressionResolver.FileExpressionSnapshot.open(temp, bytes));
        }
    }

    @Test void placeholderPackagedGitCommitFallsBackToCompilerDigest() throws Exception {
        assumeTrue(isUntrustedCommit(Version.GIT_COMMIT),
                "packaged att.gitCommit is already trusted; digest fallback is not selected");
        Method digest = FileExpressionResolver.class.getDeclaredMethod("compilerCompatibilityDigest");
        digest.setAccessible(true);
        Field cached = FileExpressionResolver.class.getDeclaredField("cachedCompilerCompatibilityDigest");
        cached.setAccessible(true);
        cached.set(null, null);
        String first = (String) digest.invoke(null);
        byte[] bytes = FileExpressionResolver.FileExpressionSnapshot.empty(temp).encodeApprovedReferences();
        String json = new String(bytes, StandardCharsets.UTF_8);
        assertTrue(json.contains("\"engineGitCommit\":\"digest:" + first + "\""), json);
        assertDoesNotThrow(() -> FileExpressionResolver.FileExpressionSnapshot.open(temp, bytes));
    }

    @Test void packedEngineJarAndExplodedClassesShareCompatibilityDigest() throws Exception {
        Path classes = Path.of("att-engine/target/classes").toRealPath();
        Path jar = temp.resolve("att-engine-probe.jar");
        packClasses(jar, classes);

        Method jarMethod = FileExpressionResolver.class.getDeclaredMethod("updateDigestFromJarEntries",
                java.security.MessageDigest.class, Path.class);
        jarMethod.setAccessible(true);
        Method treeMethod = FileExpressionResolver.class.getDeclaredMethod("updateDigestFromClassTree",
                java.security.MessageDigest.class, Path.class);
        treeMethod.setAccessible(true);

        java.security.MessageDigest jarDigest = java.security.MessageDigest.getInstance("SHA-256");
        java.security.MessageDigest treeDigest = java.security.MessageDigest.getInstance("SHA-256");
        jarMethod.invoke(null, jarDigest, jar);
        treeMethod.invoke(null, treeDigest, classes);
        assertEquals(hex(jarDigest.digest()), hex(treeDigest.digest()));
    }

    @Test void multiModuleFatJarMatchesEngineOnlyJarDigest() throws Exception {
        Path classes = Path.of("att-engine/target/classes").toRealPath();
        Path engineJar = temp.resolve("att-engine-only.jar");
        Path fatJar = temp.resolve("att-local-fat.jar");
        packClasses(engineJar, classes);
        try (OutputStream file = Files.newOutputStream(fatJar);
             JarOutputStream archive = new JarOutputStream(file)) {
            copyTreeIntoJar(archive, classes);
            // Sibling ATT modules that share Worker fat jars / WEB-INF/classes must not affect the digest.
            archive.putNextEntry(new JarEntry("att/worker/WorkerMain.class"));
            archive.write(new byte[] {(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe});
            archive.closeEntry();
            archive.putNextEntry(new JarEntry("att/server/ServerRuntime.class"));
            archive.write(new byte[] {(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe});
            archive.closeEntry();
            archive.putNextEntry(new JarEntry("att/CliOptions.class"));
            archive.write(new byte[] {(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe});
            archive.closeEntry();
            archive.putNextEntry(new JarEntry("att/security/SecretProtection.class"));
            archive.write(new byte[] {(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe});
            archive.closeEntry();
        }

        Method jarMethod = FileExpressionResolver.class.getDeclaredMethod("updateDigestFromJarEntries",
                java.security.MessageDigest.class, Path.class);
        jarMethod.setAccessible(true);
        java.security.MessageDigest engineDigest = java.security.MessageDigest.getInstance("SHA-256");
        java.security.MessageDigest fatDigest = java.security.MessageDigest.getInstance("SHA-256");
        jarMethod.invoke(null, engineDigest, engineJar);
        jarMethod.invoke(null, fatDigest, fatJar);
        assertEquals(hex(engineDigest.digest()), hex(fatDigest.digest()));
    }

    @Test void nestedWarCodeSourceMatchesPackedJarDigest() throws Exception {
        Path classes = Path.of("att-engine/target/classes").toRealPath();
        Path jar = temp.resolve("att-engine-nested.jar");
        packClasses(jar, classes);

        Path war = temp.resolve("att-server-probe.war");
        try (OutputStream file = Files.newOutputStream(war);
             JarOutputStream archive = new JarOutputStream(file)) {
            archive.putNextEntry(new JarEntry("WEB-INF/lib/att-engine.jar"));
            Files.copy(jar, archive);
            archive.closeEntry();
        }

        Method jarMethod = FileExpressionResolver.class.getDeclaredMethod("updateDigestFromJarEntries",
                java.security.MessageDigest.class, Path.class);
        jarMethod.setAccessible(true);
        Method warMethod = FileExpressionResolver.class.getDeclaredMethod("updateDigestFromWarLocation",
                java.security.MessageDigest.class, String.class);
        warMethod.setAccessible(true);
        Method locationMethod = FileExpressionResolver.class.getDeclaredMethod(
                "updateDigestFromCodeSourceLocation",
                java.security.MessageDigest.class, java.net.URL.class);
        locationMethod.setAccessible(true);

        java.security.MessageDigest jarDigest = java.security.MessageDigest.getInstance("SHA-256");
        java.security.MessageDigest warDigest = java.security.MessageDigest.getInstance("SHA-256");
        java.security.MessageDigest locationDigest = java.security.MessageDigest.getInstance("SHA-256");
        jarMethod.invoke(null, jarDigest, jar);
        String nested = war.toUri() + "*/WEB-INF/lib/att-engine.jar";
        warMethod.invoke(null, warDigest, "war:" + nested);
        java.net.URL warUrl = new java.net.URL("war", "", -1, nested, new java.net.URLStreamHandler() {
            @Override protected java.net.URLConnection openConnection(java.net.URL url) {
                throw new UnsupportedOperationException("war CodeSource digests must not open the URL stream");
            }
        });
        locationMethod.invoke(null, locationDigest, warUrl);
        String expected = hex(jarDigest.digest());
        assertEquals(expected, hex(warDigest.digest()));
        assertEquals(expected, hex(locationDigest.digest()));
    }

    private static boolean isUntrustedCommit(String value) {
        if (value == null) return true;
        String trimmed = value.trim();
        return trimmed.isEmpty() || "unknown".equalsIgnoreCase(trimmed) || trimmed.startsWith("${");
    }

    private static void packClasses(Path jar, Path classes) throws Exception {
        try (OutputStream file = Files.newOutputStream(jar);
             JarOutputStream archive = new JarOutputStream(file)) {
            copyTreeIntoJar(archive, classes);
        }
    }

    private static void copyTreeIntoJar(JarOutputStream archive, Path classes) throws Exception {
        try (var paths = Files.walk(classes)) {
            paths.filter(Files::isRegularFile).forEach(path -> {
                try {
                    archive.putNextEntry(new JarEntry(classes.relativize(path).toString().replace('\\', '/')));
                    Files.copy(path, archive);
                    archive.closeEntry();
                } catch (Exception failure) {
                    throw new IllegalStateException(failure);
                }
            });
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) text.append(String.format("%02x", value));
        return text.toString();
    }
}
