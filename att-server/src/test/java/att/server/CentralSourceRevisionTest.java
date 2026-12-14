package att.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CentralSourceRevisionTest {
    @TempDir Path temp;

    @Test void identityTracksTheBoundedCentralSourceClosureAndSchemaButNotExcludedOutput() throws Exception {
        Path root = Files.createDirectories(temp.resolve("config-root"));
        Path config = Files.createDirectories(root.resolve("config"));
        Files.writeString(config.resolve("config.yaml"), "schemaVersion: att-config/v2.15\nenvironments: {SIT: {}}\n");
        Files.writeString(Files.createDirectories(config.resolve("environments")).resolve("sit.yaml"), "id: SIT\n");
        Path output = Files.createDirectories(config.resolve("output")).resolve("generated.yaml");
        Files.writeString(output, "volatile: one\n");

        String schema = "a".repeat(64);
        String first = CentralSourceRevision.calculate(root, schema);
        assertEquals(first, CentralSourceRevision.calculate(root, schema));

        Files.writeString(output, "volatile: two\n");
        assertEquals(first, CentralSourceRevision.calculate(root, schema),
                "Excluded Config output must not change an accepted source identity");

        Files.writeString(config.resolve("environments/sit.yaml"), "id: SIT\nchanged: true\n");
        String changedTree = CentralSourceRevision.calculate(root, schema);
        assertNotEquals(first, changedTree);
        assertNotEquals(changedTree, CentralSourceRevision.calculate(root, "b".repeat(64)),
                "The installed schema revision remains part of the established identity");
        assertNotEquals(changedTree, CentralSourceRevision.calculate(root, null),
                "An absent installed schema keeps the established unavailable sentinel identity");
    }

    @Test void rejectsAnInvalidSchemaIdentityAndAnUnavailableConfigRoot() throws Exception {
        Path root = Files.createDirectories(temp.resolve("config-root"));
        assertThrows(IllegalArgumentException.class, () -> CentralSourceRevision.calculate(root, "invalid"));
        assertThrows(java.io.IOException.class, () -> CentralSourceRevision.calculate(null, "a".repeat(64)));
    }
}
