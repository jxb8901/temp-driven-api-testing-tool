package att.server;

import att.config.FrameworkConfig;
import att.config.FrameworkConfigLoader;
import att.exec.JobSourceInventory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JobExecutionConfigProjectionTest {
    @TempDir Path temp;

    @Test void selectedEnvironmentProjectionMaterializesOnlyApprovedConfigInputs() throws Exception {
        Path configRoot = Files.createDirectories(temp.resolve("registered-config"));
        Path configDirectory = Files.createDirectories(configRoot.resolve("config"));
        Path helperDirectory = Files.createDirectories(configDirectory.resolve("dbhelpers"));
        Path configFile = configDirectory.resolve("config.yaml");
        Path sitHelper = helperDirectory.resolve("sit.yaml");
        Path uatHelper = helperDirectory.resolve("uat.yaml");
        byte[] originalConfig = ("schemaVersion: att-config/v2.13\nenvironment: SIT\n"
                + "outputDirectory: synthetic-output\n"
                + "environments:\n  SIT:\n    dbhelpers: [config/dbhelpers/sit.yaml]\n"
                + "  UAT:\n    dbhelpers: [config/dbhelpers/uat.yaml]\n")
                .getBytes(StandardCharsets.UTF_8);
        Files.write(configFile, originalConfig);
        Files.write(sitHelper, ("schemaVersion: att-dbhelper/v2.6\nid: sit-db\nname: SIT DB\n"
                + "description: Synthetic SIT helper\nconnection: {url: 'jdbc:att-test:sit'}\n")
                .getBytes(StandardCharsets.UTF_8));
        Files.write(uatHelper, ("schemaVersion: att-dbhelper/v2.6\nid: uat-db\nname: UAT DB\n"
                + "description: Synthetic UAT helper\nconnection: {url: 'jdbc:att-test:uat'}\n")
                .getBytes(StandardCharsets.UTF_8));
        Path packageRoot = Files.createDirectories(temp.resolve("registered-package"));
        Path jobsDirectory = Files.createDirectories(temp.resolve("jobs"));
        Path jobDirectory = Files.createDirectories(jobsDirectory.resolve("J_SYNTHETIC"));

        try (JobExecutionConfigProjection projection = JobExecutionConfigProjection.prepare(configRoot,
                configFile, packageRoot, "SIT",
                Arrays.asList("config/config.yaml", "config/dbhelpers/sit.yaml"), jobDirectory)) {
            assertEquals("config/config.yaml", projection.configRelativePath());
            assertTrue(Files.isRegularFile(projection.configPath()));
            assertFalse(Files.exists(projection.configRoot().resolve("config/dbhelpers/uat.yaml")));
            @SuppressWarnings("unchecked")
            Map<String, Object> materialized = att.validation.JsonSupport.mapper().readValue(
                    projection.configPath().toFile(), Map.class);
            Map<?, ?> profiles = (Map<?, ?>) materialized.get("environments");
            assertEquals(Collections.singleton("SIT"), profiles.keySet());
            assertTrue(((Map<?, ?>) profiles.get("SIT")).isEmpty());
            assertFalse(new String(Files.readAllBytes(projection.configPath()), StandardCharsets.UTF_8)
                    .contains("uat.yaml"));

            FrameworkConfig selected = new FrameworkConfigLoader().loadAcceptedExecutionSnapshot(
                    projection.configPath(), projection.configRoot(), packageRoot, "SIT");
            assertEquals("SIT", selected.environment());
            assertEquals("sit-db", selected.dbHelper("sit-db").id());
            JobSourceInventory.Manifest manifest = JobSourceInventory.inspect(Collections.singletonList(
                    new JobSourceInventory.Root("config", projection.configRoot(), Collections.<Path>emptyList())));
            assertEquals(2, manifest.fileCount());
        }

        assertTrue(Arrays.equals(originalConfig, Files.readAllBytes(configFile)),
                "Projection leaves the registered Config source unchanged");
        assertTrue(Files.isRegularFile(uatHelper), "Projection leaves unselected registered files unchanged");
        try (java.util.stream.Stream<Path> children = Files.list(jobsDirectory)) {
            assertEquals(java.util.List.of("J_SYNTHETIC"), children
                    .map(path -> path.getFileName().toString()).sorted().toList(),
                    "Temporary Config staging is reclaimed on close");
        }
    }
}
