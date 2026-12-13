package att.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Default-off managed dispatch gate and gate-aware fence boundaries. */
class ManagedDispatchGateTest {
    @TempDir Path temp;

    private ServerConfig config(String managed) throws Exception {
        Path packages = Files.createDirectories(temp.resolve("packages-" + System.nanoTime()));
        Path data = temp.resolve("data-" + System.nanoTime());
        Path file = temp.resolve("server-" + System.nanoTime() + ".yaml");
        Files.writeString(file, "server:\n  dataDir: '" + data + "'\n" + managed
                + "workers: {}\npackages:\n  allowedRoots: ['" + packages + "']\n"
                + "  entries: {p: '" + packages + "'}\n");
        return ServerConfig.load(file);
    }

    @Test void gateDefaultsOffAndRequiresAllowlistWhenEnabled() throws Exception {
        ServerConfig absent = config("");
        assertFalse(absent.managedSourceDispatch.enabled);
        assertFalse(absent.managedSourceDispatch.allows("p"));

        ServerConfig enabled = config(
                "  managedSourceDispatch: {enabled: true, packageIds: [p]}\n");
        assertTrue(enabled.managedSourceDispatch.allows("p"));
        assertFalse(enabled.managedSourceDispatch.allows("other"));
        assertFalse(enabled.managedSourceDispatch.allows(null));

        assertThrows(IllegalArgumentException.class, () -> config(
                "  managedSourceDispatch: {enabled: true}\n"));
        assertThrows(IllegalArgumentException.class, () -> config(
                "  managedSourceDispatch: {enabled: true, packageIds: [unknown]}\n"));
        assertThrows(IllegalArgumentException.class, () -> config(
                "  managedSourceDispatch: {enabled: true, packageIds: [p, p]}\n"));
        assertThrows(IllegalArgumentException.class, () -> config(
                "  managedSourceDispatch: {enabled: true, packageIds: [p], extra: 1}\n"));
    }

    @Test void fenceStaysClosedForAbsentJobAndGateOff() throws Exception {
        ServerConfig config = config(
                "  managedSourceDispatch: {enabled: true, packageIds: [p]}\n");
        try (JobStore store = new JobStore(config)) {
            String absent = "J" + "A".repeat(16);
            assertFalse(JobSourceDispatchFence.mayStartWorker(store, null, absent));
            assertFalse(JobSourceDispatchFence.mayStartWorker(store, null, absent,
                    config.managedSourceDispatch, "p"));
            assertFalse(JobSourceDispatchFence.mayStartWorker(store, null, absent,
                    ServerConfig.ManagedSourceDispatch.DISABLED, "p"));
            assertFalse(JobSourceDispatchFence.mayStartWorker(null, null, absent,
                    config.managedSourceDispatch, "p"));
        }
        assertEquals(List.of("p"), config.managedSourceDispatch.packageIds);
    }
}
