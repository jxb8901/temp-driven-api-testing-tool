package att.server;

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
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Engine identity digest must match across exploded classes and a packed Engine jar. */
public class ApprovedRefsDigestStabilityTest {
    @TempDir Path temp;

    @Test void encodeThenOpenUsesStableDigestInSameJvm() throws Exception {
        Method digest = FileExpressionResolver.class.getDeclaredMethod("compilerCompatibilityDigest");
        digest.setAccessible(true);
        Field cached = FileExpressionResolver.class.getDeclaredField("cachedCompilerCompatibilityDigest");
        cached.setAccessible(true);
        cached.set(null, null);
        String first = (String) digest.invoke(null);
        byte[] bytes = FileExpressionResolver.FileExpressionSnapshot.empty(temp).encodeApprovedReferences();
        String json = new String(bytes, StandardCharsets.UTF_8);
        assertTrue(json.contains("\"engineGitCommit\":\"digest:" + first + "\""), json);
        assertEquals(first, digest.invoke(null));
        assertDoesNotThrow(() -> FileExpressionResolver.FileExpressionSnapshot.open(temp, bytes));
        cached.set(null, null);
        assertEquals(first, digest.invoke(null));
    }

    @Test void packedEngineJarAndExplodedClassesShareCompatibilityDigest() throws Exception {
        Path classes = Path.of("att-engine/target/classes").toRealPath();
        Path jar = temp.resolve("att-engine-probe.jar");
        try (OutputStream file = Files.newOutputStream(jar);
             JarOutputStream archive = new JarOutputStream(file);
             var paths = Files.walk(classes)) {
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

        Method digestMethod = FileExpressionResolver.class.getDeclaredMethod("compilerCompatibilityDigest");
        digestMethod.setAccessible(true);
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

    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) text.append(String.format("%02x", value));
        return text.toString();
    }
}
