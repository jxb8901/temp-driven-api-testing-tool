package att.exec;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class JobSourceInventoryJava8Test {
    @TempDir Path temp;

    @Test void publicCollectionsRemainDefensiveImmutableCopies() throws Exception {
        Path rootPath = Files.createDirectories(temp.resolve("config"));
        Path excludedPath = rootPath.resolve("runtime");
        List<Path> excludedInput = new ArrayList<>();
        excludedInput.add(excludedPath);
        List<String> includedInput = new ArrayList<>();
        includedInput.add("config/runtime.yaml");

        JobSourceInventory.Root root = new JobSourceInventory.Root(
                "config", rootPath, excludedInput, includedInput);
        excludedInput.clear();
        includedInput.clear();

        assertEquals(Collections.singletonList(excludedPath), root.excludedSubtrees());
        assertEquals(Collections.singletonList("config/runtime.yaml"), root.includedFiles());
        assertThrows(UnsupportedOperationException.class,
                () -> root.excludedSubtrees().add(excludedPath));
        assertThrows(UnsupportedOperationException.class,
                () -> root.includedFiles().clear());

        JobSourceInventory.Entry entry = new JobSourceInventory.Entry(
                "config", "config/runtime.yaml", JobSourceInventory.Type.FILE, 3L, "unavailable");
        List<JobSourceInventory.Entry> entryInput = new ArrayList<>();
        entryInput.add(entry);
        JobSourceInventory.Manifest manifest = new JobSourceInventory.Manifest(
                entryInput, "0000000000000000000000000000000000000000000000000000000000000000", 3L, 1, 0);
        entryInput.clear();

        assertEquals(Collections.singletonList(entry), manifest.entries());
        assertThrows(UnsupportedOperationException.class, () -> manifest.entries().clear());
    }

    @Test void pathIndependentDigestAndJobCaptureWorkWithJava8RuntimeApis() throws Exception {
        Path packageRoot = Files.createDirectories(temp.resolve("package"));
        Path configRoot = Files.createDirectories(temp.resolve("config"));
        Files.write(packageRoot.resolve("package.yaml"), "synthetic package\n".getBytes(StandardCharsets.UTF_8));
        Files.write(configRoot.resolve("runtime.yaml"), "synthetic config\n".getBytes(StandardCharsets.UTF_8));

        JobSourceInventory.Root packageSource = new JobSourceInventory.Root(
                "package", packageRoot, Collections.<Path>emptyList());
        JobSourceInventory.Root configSource = new JobSourceInventory.Root(
                "config", configRoot, Collections.<Path>emptyList());
        List<JobSourceInventory.Root> roots = Arrays.asList(packageSource, configSource);
        JobSourceInventory.Manifest approved = JobSourceInventory.inspect(roots);
        assertEquals(approved.digest(), JobSourceInventory.inspect(Arrays.asList(configSource, packageSource)).digest());

        Path jobDirectory = Files.createDirectories(temp.resolve("jobs/J_SYNTHETIC"));
        JobSourceInventory.Capture capture = JobSourceInventory.capture(roots, approved.digest(), jobDirectory);
        assertEquals(approved.digest(), capture.manifest().digest());
        assertEquals("synthetic package\n", new String(
                Files.readAllBytes(capture.sourceRoot().resolve("package/package.yaml")), StandardCharsets.UTF_8));
        assertEquals("synthetic config\n", new String(
                Files.readAllBytes(capture.sourceRoot().resolve("config/runtime.yaml")), StandardCharsets.UTF_8));
    }
}
