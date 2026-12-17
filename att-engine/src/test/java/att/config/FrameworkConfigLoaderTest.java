/* Author: Jeffrey + ChatGPT */
package att.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class FrameworkConfigLoaderTest {
    @TempDir Path tempDir;

    @org.junit.jupiter.api.BeforeEach void installSchemas() throws Exception {
        att.TestSchemas.install(tempDir);
        att.core.PathPresentation.configure(true, true);
    }
    @org.junit.jupiter.api.AfterEach void restoreDefaultPathPresentation() { att.core.PathPresentation.configure(false, false); }

    @Test void disabledEnvironmentLegacyToolMetadataIsNotAnActiveGlobalToolDeclaration() throws Exception {
        Path config = write("disabled-environment-tools.yaml",
                "schemaVersion: att-config/v2.13\nenvironment: SIT\n"
                + "environments:\n  SIT: {}\n"
                + "  x-old: {tools: {legacy: {command: [echo]}}, toolGroups: [config/old.yaml]}\n");
        FrameworkConfig loaded = new FrameworkConfigLoader().load(config, tempDir, "SIT");
        assertEquals("SIT", loaded.environment());
        assertTrue(loaded.tools().isEmpty(), "Disabled x-* metadata cannot create active Tools");

        Path invalid = write("active-environment-tools.yaml",
                "schemaVersion: att-config/v2.13\nenvironment: SIT\n"
                + "environments:\n  SIT: {tools: {legacy: {command: [echo]}}}\n"
                + "  x-old: {tools: {ignored: {command: [echo]}}}\n");
        IllegalArgumentException rejected = assertThrows(IllegalArgumentException.class,
                () -> new FrameworkConfigLoader().load(invalid, tempDir, "SIT"));
        assertTrue(String.valueOf(rejected.getMessage()).contains("Legacy"),
                String.valueOf(rejected));
    }

    @Test void flatGlobalEnvironmentCanBePinnedWithoutAddingUndeclaredProfiles() throws Exception {
        Path config=write("flat-environment.yaml", "schemaVersion: att-config/v2.13\nenvironment: SIT\n");
        FrameworkConfigLoader loader=new FrameworkConfigLoader();
        assertEquals("SIT",loader.load(config,tempDir,"sit").environment());
        assertThrows(IllegalArgumentException.class,()->loader.load(config,tempDir,"UAT"));
    }

    @Test void effectiveExecutionProjectionKeepsOnlyTheSelectedEnvironmentAndItsTypes() throws Exception {
        Path configDirectory = Files.createDirectories(tempDir.resolve("config"));
        Path helperDirectory = Files.createDirectories(configDirectory.resolve("dbhelpers"));
        Path selectedHelper = helperDirectory.resolve("sit.yaml");
        Files.write(selectedHelper, ("schemaVersion: att-dbhelper/v2.6\nid: sit-db\nname: SIT DB\n"
                + "description: Synthetic selected helper\nconnection: {url: 'jdbc:att-test:sit'}\n")
                .getBytes(StandardCharsets.UTF_8));
        Path config = configDirectory.resolve("config.yaml");
        Files.write(config, ("schemaVersion: att-config/v2.13\nenvironment: SIT\n"
                + "outputDirectory: synthetic-output\n"
                + "environments:\n  SIT:\n    dbhelpers: [config/dbhelpers/sit.yaml]\n"
                + "  UAT:\n    dbhelpers: [config/dbhelpers/uat.yaml]\n")
                .getBytes(StandardCharsets.UTF_8));
        Path packageRoot = Files.createDirectories(tempDir.resolve("projection-package"));

        FrameworkConfigLoader loader = new FrameworkConfigLoader();
        FrameworkConfig original = loader.load(config, tempDir, packageRoot, "sit");
        Map<String, Object> projection = loader.effectiveExecutionProjection(config, tempDir, packageRoot, "sit");

        assertEquals("SIT", projection.get("environment"));
        assertEquals("synthetic-output", projection.get("outputDirectory"));
        assertEquals(Collections.singletonList("config/dbhelpers/sit.yaml"), projection.get("dbhelpers"));
        assertEquals(Collections.singleton("SIT"), ((Map<String, Object>) projection.get("environments")).keySet());
        assertTrue(((Map<?, ?>) projection.get("environments")).get("SIT") instanceof Map);
        assertFalse(((Map<?, ?>) projection.get("environments")).containsKey("UAT"));
        assertThrows(UnsupportedOperationException.class, () -> projection.put("environment", "UAT"));
        assertThrows(UnsupportedOperationException.class,
                () -> ((List<Object>) projection.get("dbhelpers")).add("config/dbhelpers/uat.yaml"));

        Path projectedRoot = Files.createDirectories(tempDir.resolve("projected-runtime-config"));
        Path projectedConfigDirectory = Files.createDirectories(projectedRoot.resolve("config"));
        Path projectedHelperDirectory = Files.createDirectories(projectedConfigDirectory.resolve("dbhelpers"));
        Files.write(projectedConfigDirectory.resolve("config.yaml"),
                att.validation.JsonSupport.mapper().writeValueAsBytes(projection));
        Files.copy(selectedHelper, projectedHelperDirectory.resolve("sit.yaml"));
        att.TestSchemas.install(projectedRoot);
        FrameworkConfig projected = loader.load(projectedConfigDirectory.resolve("config.yaml"),
                projectedRoot, packageRoot, "SIT");

        assertEquals(original.effectiveConfiguration().identity(), projected.effectiveConfiguration().identity());
        assertFalse(Files.exists(projectedHelperDirectory.resolve("uat.yaml")),
                "The unselected Environment descriptor is not materialized");
    }

    @Test void previousConfigLoadsStrictCentralSutMetricsDefinitionsAndKeepsV213Readable() throws Exception {
        String valid = "schemaVersion: att-config/v2.14\n"
                + "sutMetrics:\n  dataSources: []\n  metricSources: []\n  groups: []\n  profiles: []\n";
        Path config = write("sut-metrics-config.yaml", valid);
        Map<String, Object> sutMetrics = new FrameworkConfigLoader()
                .loadSutMetricsConfiguration(config, tempDir, valid);
        assertEquals(java.util.Collections.emptyList(), sutMetrics.get("dataSources"));

        String unknownNestedField = "schemaVersion: att-config/v2.14\n"
                + "sutMetrics:\n  dataSources:\n    - {schemaVersion: att-sut-metrics-source/v1, id: prom, name: Prom, url: https://metrics.example, password: secret}\n"
                + "  metricSources: []\n  groups: []\n  profiles: []\n";
        assertThrows(IllegalArgumentException.class,
                () -> new FrameworkConfigLoader().loadSutMetricsConfiguration(config, tempDir, unknownNestedField));

        Path previous = write("previous-config.yaml", "schemaVersion: att-config/v2.13\nenvironment: SIT\n");
        assertTrue(new FrameworkConfigLoader().loadSutMetricsConfiguration(previous, tempDir,
                new String(Files.readAllBytes(previous), java.nio.charset.StandardCharsets.UTF_8)).isEmpty());

        String profiledV214 = "schemaVersion: att-config/v2.14\nenvironment: SIT\n"
                + "sutMetrics: {dataSources: [], metricSources: [], groups: [], profiles: []}\n"
                + "environments: {UAT: {}}\n";
        Path profiled = write("profiled-previous-config.yaml", profiledV214);
        FrameworkConfigLoader.SutMetricsRuntimeConfiguration profiledLoaded = new FrameworkConfigLoader()
                .loadSutMetricsRuntimeConfiguration(profiled, tempDir, profiledV214);
        assertEquals(Collections.singleton("uat"), profiledLoaded.environments().keySet());
    }

    @Test void currentConfigLoadsPackageLocalSourceDescriptorsAndPinsTheirBytesPerEnvironment() throws Exception {
        Path directory = tempDir.resolve("config/sut-metrics");
        Files.createDirectories(directory);
        Path sitSource = directory.resolve("prometheus-sit.yaml");
        Path uatSource = directory.resolve("prometheus-uat.yaml");
        Files.write(sitSource, dataSource("SIT Prometheus", "sit").getBytes(StandardCharsets.UTF_8));
        Files.write(uatSource, dataSource("UAT Prometheus", "uat").getBytes(StandardCharsets.UTF_8));
        String config = "schemaVersion: att-config/v2.15\n"
                + "environment: SIT\n"
                + "sutMetrics:\n  dataSources: [config/sut-metrics/prometheus-sit.yaml]\n"
                + "environments:\n  UAT:\n    sutMetrics:\n      dataSources: [config/sut-metrics/prometheus-uat.yaml]\n";
        Path path = write("config/config.yaml", config);

        FrameworkConfigLoader.SutMetricsRuntimeConfiguration loaded = new FrameworkConfigLoader()
                .loadSutMetricsRuntimeConfiguration(path, tempDir, config);

        assertEquals(java.util.Arrays.asList("sit", "uat"), new java.util.ArrayList<>(loaded.dataSourcesByEnvironment().keySet()));
        assertEquals("prom-main", loaded.dataSourcesByEnvironment().get("sit").get(0).get("id"));
        assertEquals("prom-main", loaded.dataSourcesByEnvironment().get("uat").get(0).get("id"));
        assertTrue(loaded.definitions().isEmpty(), "v2.15 returns connection descriptors separately");
        assertEquals("prometheus-sit.yaml", Paths.get(loaded.dataSourceDescriptorDigestsByEnvironment()
                .get("sit").keySet().iterator().next()).getFileName().toString());
        assertEquals(64, loaded.dataSourceDescriptorDigestsByEnvironment().get("sit")
                .get("config/sut-metrics/prometheus-sit.yaml").length());
        assertTrue(loaded.overallRevision().matches("[a-f0-9]{64}"));
        assertEquals(loaded.effectiveRevision("SIT"), loaded.effectiveRevision("sit"));
        assertNotEquals(loaded.effectiveRevision("sit"), loaded.effectiveRevision("uat"));
        assertThrows(UnsupportedOperationException.class,
                () -> loaded.dataSourcesByEnvironment().get("sit").add(Collections.<String, Object>emptyMap()));
        assertThrows(UnsupportedOperationException.class,
                () -> loaded.dataSourcesByEnvironment().get("sit").get(0).put("id", "changed"));
        assertThrows(UnsupportedOperationException.class,
                () -> loaded.dataSourceDescriptorDigestsByEnvironment().get("sit").put("x", "x"));

        String originalConfigDigest = loaded.configSha256();
        String originalSitRevision = loaded.effectiveRevision("sit");
        String originalUatRevision = loaded.effectiveRevision("uat");
        Files.write(uatSource, dataSource("Updated UAT Prometheus", "uat").getBytes(StandardCharsets.UTF_8));
        FrameworkConfigLoader.SutMetricsRuntimeConfiguration changed = new FrameworkConfigLoader()
                .loadSutMetricsRuntimeConfiguration(path, tempDir, config);
        assertEquals(originalConfigDigest, changed.configSha256());
        assertEquals(originalSitRevision, changed.effectiveRevision("sit"));
        assertNotEquals(originalUatRevision, changed.effectiveRevision("uat"));
        assertNotEquals(loaded.overallRevision(), changed.overallRevision());
    }

    @Test void currentConfigAcceptsAnEmptyMetricInventoryAndRejectsLegacyInlineDefinitions() throws Exception {
        String empty = "schemaVersion: att-config/v2.15\nenvironment: SIT\nsutMetrics: {dataSources: []}\n";
        Path path = write("empty-sut-metrics-v215.yaml", empty);
        FrameworkConfigLoader.SutMetricsRuntimeConfiguration loaded = new FrameworkConfigLoader()
                .loadSutMetricsRuntimeConfiguration(path, tempDir, empty);
        assertTrue(loaded.definitions().isEmpty());
        assertTrue(loaded.dataSourcesByEnvironment().get("sit").isEmpty());
        assertTrue(loaded.dataSourceDescriptorDigestsByEnvironment().get("sit").isEmpty());

        String inline = "schemaVersion: att-config/v2.15\nenvironment: SIT\n"
                + "sutMetrics: {dataSources: [], metricSources: [], groups: [], profiles: []}\n";
        assertThrows(IllegalArgumentException.class, () -> new FrameworkConfigLoader()
                .loadSutMetricsRuntimeConfiguration(path, tempDir, inline));
    }

    @Test void currentConfigRejectsMissingTraversalDuplicateIdAndSymbolicMetricDescriptors() throws Exception {
        String prefix = "schemaVersion: att-config/v2.15\nenvironment: SIT\nsutMetrics:\n  dataSources:\n";
        Path configPath = write("unsafe-sut-metrics-v215.yaml", prefix + "    - config/sut-metrics/missing.yaml\n");
        FrameworkConfigLoader loader = new FrameworkConfigLoader();
        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class,
                () -> loader.loadSutMetricsRuntimeConfiguration(configPath, tempDir,
                        prefix + "    - config/sut-metrics/missing.yaml\n"));
        assertTrue(missing.getMessage().contains("Missing"), String.valueOf(missing));

        String traversal = prefix + "    - config/sut-metrics/../../outside.yaml\n";
        assertThrows(IllegalArgumentException.class,
                () -> loader.loadSutMetricsRuntimeConfiguration(configPath, tempDir, traversal));

        Path directory = tempDir.resolve("config/sut-metrics");
        Files.createDirectories(directory);
        Files.write(directory.resolve("one.yaml"), dataSource("One", "same").getBytes(StandardCharsets.UTF_8));
        Files.write(directory.resolve("two.yaml"), dataSource("Two", "same").getBytes(StandardCharsets.UTF_8));
        String duplicateIds = prefix + "    - config/sut-metrics/one.yaml\n    - config/sut-metrics/two.yaml\n";
        IllegalArgumentException duplicate = assertThrows(IllegalArgumentException.class,
                () -> loader.loadSutMetricsRuntimeConfiguration(configPath, tempDir, duplicateIds));
        assertTrue(duplicate.getMessage().toLowerCase(java.util.Locale.ROOT).contains("duplicate"), String.valueOf(duplicate));

        Path outside = tempDir.resolve("outside.yaml");
        Files.write(outside, dataSource("Outside", "outside").getBytes(StandardCharsets.UTF_8));
        Path link = directory.resolve("linked.yaml");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (UnsupportedOperationException | IOException denied) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "Symlink creation is unavailable in this test environment");
        }
        String symlink = prefix + "    - config/sut-metrics/linked.yaml\n";
        assertThrows(IllegalArgumentException.class,
                () -> loader.loadSutMetricsRuntimeConfiguration(configPath, tempDir, symlink));
    }

    @Test void currentConfigBoundsReferencedDataSourceDescriptorBytes() throws Exception {
        Path directory = tempDir.resolve("config/sut-metrics");
        Files.createDirectories(directory);
        byte[] oversized = new byte[3_000_001];
        java.util.Arrays.fill(oversized, (byte) '#');
        Files.write(directory.resolve("oversized.yaml"), oversized);
        String config = "schemaVersion: att-config/v2.15\nenvironment: SIT\n"
                + "sutMetrics:\n  dataSources: [config/sut-metrics/oversized.yaml]\n";
        Path path = write("oversized-sut-metrics-v215.yaml", config);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new FrameworkConfigLoader().loadSutMetricsRuntimeConfiguration(path, tempDir, config));

        assertTrue(error.getMessage().contains("size limit"), String.valueOf(error));
    }

    @Test void currentConfigRejectsMalformedUtf8InOtherwiseValidDataSourceDescriptor() throws Exception {
        Path directory = tempDir.resolve("config/sut-metrics");
        Files.createDirectories(directory);
        byte[] valid = dataSource("SIT Prometheus", "sit").getBytes(StandardCharsets.UTF_8);
        byte[] invalidComment = new byte[] {'#', ' ', 'm', 'a', 'l', 'f', 'o', 'r', 'm', 'e', 'd', ':', ' ',
                (byte) 0xc3, '(', '\n'};
        byte[] malformed = java.util.Arrays.copyOf(valid, valid.length + invalidComment.length);
        System.arraycopy(invalidComment, 0, malformed, valid.length, invalidComment.length);
        Files.write(directory.resolve("malformed-utf8.yaml"), malformed);
        String config = "schemaVersion: att-config/v2.15\nenvironment: SIT\n"
                + "sutMetrics:\n  dataSources: [config/sut-metrics/malformed-utf8.yaml]\n";
        Path path = write("malformed-utf8-sut-metrics.yaml", config);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new FrameworkConfigLoader().loadSutMetricsRuntimeConfiguration(path, tempDir, config));
        assertTrue(error.getMessage().contains("UTF-8"), String.valueOf(error));
    }

    private String dataSource(String name, String suffix) {
        return "schemaVersion: att-sut-metrics-source/v1\n"
                + "id: prom-main\n"
                + "name: " + name + "\n"
                + "url: https://prometheus-" + suffix + ".example.invalid\n"
                + "apiPath: /api/v1/query_range\n"
                + "tls: {verify: true}\n"
                + "auth: {mode: NONE}\n"
                + "readers: [load-observer]\n"
                + "readRoles: [USER]\n"
                + "limits: {requestTimeoutMs: 15000, maxRangeSeconds: 86400, maxResponseBytes: 2097152, maxSamplesPerJob: 250000, maxSeriesPerJob: 128}\n";
    }

    @Test void loadsRunAndDebugIdentityFormatsFromCurrentConfigSchema() throws Exception {
        Path config = write("identity-formats.yaml", "schemaVersion: att-config/v2.12\n"
                + "execution: {runIdFormat: 'run-${META.SOURCE.type}', debugIdFormat: 'debug-${META.TARGET.id}'}\n");
        FrameworkConfig loaded = loadMigrated(config, tempDir);
        assertEquals("run-${META.SOURCE.type}", loaded.run().runIdFormat());
        assertEquals("debug-${META.TARGET.id}", loaded.run().debugIdFormat());
        Path whitespace = write("blank-identity-format.yaml", "schemaVersion: att-config/v2.12\nexecution: {runIdFormat: '   '}\n");
        assertThrows(IllegalArgumentException.class, () -> loadMigrated(whitespace, tempDir));
    }

    @Test void ignoresLowercaseXProfilesAndToolsButKeepsTheirCanonicalRequirements() throws Exception {
        Path config = tempDir.resolve("x-config.yaml");
        Files.write(config, ("schemaVersion: att-config/v2.11\nenvironment: SIT\n"
                + "x-note: [ignored, without, interpretation]\n"
                + "report: {columns: {x-disabled-column: [not, a, label], result: Status}}\n"
                + "environments:\n  x-disabled-profile: not-a-profile\n  SIT: {x-disabled-resource-list: [not, paths]}\n"
                + "tools:\n  x-disabled-tool: [not, a, tool]\n  active:\n"
                + "    name: Active\n    description: Active Tool\n    call: \"#{upper('ok')}\"\n"
                + "    x-invalid-field: {anything: goes}\n").getBytes("UTF-8"));
        FrameworkConfig loaded = loadMigrated(config, tempDir);
        assertNotNull(loaded.tool("active"));
        assertNull(loaded.tool("x-disabled-tool"));
        assertEquals("Status", loaded.report().columns().get("result"));
        assertFalse(loaded.report().columns().containsKey("x-disabled-column"));

        Path group = tempDir.resolve("config/x-group.yaml");
        Files.createDirectories(group.getParent());
        Files.write(group, ("schemaVersion: att-tool-group/v2.9\nid: sample\nname: Sample\ndescription: Sample tools\n"
                + "tools:\n  x-disabled-tool: not-a-tool\n  active:\n"
                + "    name: Group Tool\n    description: Active Group Tool\n    call: \"#{upper('ok')}\"\n").getBytes("UTF-8"));
        Path groupConfig = tempDir.resolve("group-config.yaml");
        Files.write(groupConfig, "schemaVersion: att-config/v2.11\ntoolGroups: [config/x-group.yaml]\n".getBytes("UTF-8"));
        assertNotNull(loadMigrated(groupConfig, tempDir).tool("sample.active"));

        Path missingVersion = write("x-schema-version.yaml", "x-schemaVersion: att-config/v2.11\n");
        assertThrows(IllegalArgumentException.class, () -> loadMigrated(missingVersion, tempDir));
        Path uppercase = write("uppercase-prefix.yaml", "schemaVersion: att-config/v2.11\ntools: {X-disabled-tool: not-a-tool}\n");
        assertThrows(IllegalArgumentException.class, () -> loadMigrated(uppercase, tempDir));
    }

    @Test void treatsAnEnvironmentMapWithOnlyDisabledProfilesAsAbsent() throws Exception {
        Path config = write("disabled-profiles-only.yaml", "schemaVersion: att-config/v2.11\n"
                + "environments: {x-disabled-profile: not-a-profile}\n");

        FrameworkConfig loaded = loadMigrated(config, tempDir);

        assertEquals("SIT", loaded.environment());
        assertThrows(IllegalArgumentException.class, () -> loadMigrated(config, tempDir, "UAT"));
    }

    @Test void loadsDeclaredArgumentTypesAndEnumValuesFromCurrentSchemas() throws Exception {
        Path config = write("typed-tool.yaml", "schemaVersion: att-config/v2.11\n"
                + "tools:\n  typed:\n    name: Typed\n    description: Typed inputs\n"
                + "    command: [echo, '${input.mode}']\n    stdoutFormat: text\n"
                + "    arguments:\n      mode: {name: Mode, description: Mode, required: true, type: enum, enumValues: [SAFE, FAST]}\n");

        ToolArgumentConfig mode = loadMigrated(config, tempDir).tool("typed").arguments().get("mode");

        assertEquals("enum", mode.type());
        assertEquals(java.util.Arrays.asList("SAFE", "FAST"), mode.enumValues());
    }

    @Test void ignoresDisabledToolArgumentDeclarationsInGlobalAndGroupTools() throws Exception {
        String activeArgument = "    arguments:\n"
                + "      x-oldCustomerId: not-an-argument-descriptor\n"
                + "      customerId: {name: Customer ID, description: Active input, required: true}\n";
        Path globalConfig = write("root-tool-arguments.yaml", "schemaVersion: att-config/v2.11\n"
                + "tools:\n  rootEcho:\n"
                + "    name: Root echo\n    description: Root tool with one active argument\n"
                + "    command: [echo, '${input.customerId}']\n"
                + "    stdoutFormat: text\n"
                + activeArgument);
        FrameworkConfig global = loadMigrated(globalConfig, tempDir);
        assertEquals(java.util.Collections.singleton("customerId"), global.tool("rootEcho").arguments().keySet());

        Path group = tempDir.resolve("config/tools/argument-group.yaml");
        Files.createDirectories(group.getParent());
        Files.write(group, ("schemaVersion: att-tool-group/v2.9\nid: argumentGroup\n"
                + "name: Argument group\ndescription: Group with disabled argument declaration\n"
                + "tools:\n  groupedCall:\n"
                + "    name: Grouped call\n    description: Group tool with one active argument\n"
                + "    call: \"#{upper(${customerId})}\"\n"
                + activeArgument)
                .getBytes("UTF-8"));
        Path groupConfig = write("group-tool-arguments.yaml",
                "schemaVersion: att-config/v2.11\ntoolGroups: [config/tools/argument-group.yaml]\n");
        FrameworkConfig grouped = loadMigrated(groupConfig, tempDir);
        assertEquals(java.util.Collections.singleton("customerId"), grouped.tool("argumentGroup.groupedCall").arguments().keySet());

        Path disabledCommandReference = write("disabled-command-argument-reference.yaml", "schemaVersion: att-config/v2.11\n"
                + "tools:\n  invalid:\n"
                + "    name: Invalid command\n    description: References a disabled argument\n"
                + "    command: [echo, '${input.oldCustomerId}']\n"
                + "    stdoutFormat: text\n"
                + activeArgument);
        IllegalArgumentException commandFailure = assertThrows(IllegalArgumentException.class,
                () -> loadMigrated(disabledCommandReference, tempDir));
        assertTrue(commandFailure.getMessage().contains("declared argument"), commandFailure.getMessage());

        Path disabledCallReference = tempDir.resolve("config/tools/disabled-call-reference.yaml");
        Files.write(disabledCallReference, ("schemaVersion: att-tool-group/v2.9\nid: invalidCallGroup\n"
                + "name: Invalid call group\ndescription: Call references a disabled argument\n"
                + "tools:\n  invalid:\n"
                + "    name: Invalid call\n    description: References a disabled argument\n"
                + "    call: \"#{upper(${oldCustomerId})}\"\n"
                + activeArgument)
                .getBytes("UTF-8"));
        Path disabledCallConfig = write("disabled-call-argument-reference-config.yaml",
                "schemaVersion: att-config/v2.11\ntoolGroups: [config/tools/disabled-call-reference.yaml]\n");
        IllegalArgumentException callFailure = assertThrows(IllegalArgumentException.class,
                () -> loadMigrated(disabledCallConfig, tempDir));
        assertTrue(callFailure.getMessage().contains("declared argument"), callFailure.getMessage());
    }

    @Test void rejectsCaseInsensitiveDbHelperIdsAndInvalidTimeouts() throws Exception {
        Path helpers = tempDir.resolve("config/dbhelpers");
        Files.createDirectories(helpers);
        String base = "name: Orders\ndescription: Orders DB\nconnection: {url: 'jdbc:test'}\n";
        Files.write(helpers.resolve("one.yaml"), ("schemaVersion: att-dbhelper/v2.6\nid: orders\n" + base).getBytes("UTF-8"));
        Files.write(helpers.resolve("two.yaml"), ("schemaVersion: att-dbhelper/v2.6\nid: Orders\n" + base).getBytes("UTF-8"));
        Path duplicate = tempDir.resolve("config/duplicate.yaml");
        Files.write(duplicate, ("schemaVersion: att-config/v2.11\ndbhelpers: [config/dbhelpers/one.yaml, config/dbhelpers/two.yaml]\n").getBytes("UTF-8"));
        assertThrows(IllegalArgumentException.class, () -> loadMigrated(duplicate, tempDir));

        Files.write(helpers.resolve("two.yaml"), ("schemaVersion: att-dbhelper/v2.6\nid: audit\n" + base
                + "statement: {timeoutSeconds: 0}\n").getBytes("UTF-8"));
        Path invalidTimeout = tempDir.resolve("config/invalid-timeout.yaml");
        Files.write(invalidTimeout, ("schemaVersion: att-config/v2.11\ndbhelpers: [config/dbhelpers/two.yaml]\n").getBytes("UTF-8"));
        assertThrows(IllegalArgumentException.class, () -> loadMigrated(invalidTimeout, tempDir));
    }

    @Test void helperExtensionsAreIgnoredButDatabasePropertiesRemainData() throws Exception {
        Path helper = tempDir.resolve("config/dbhelpers/extensions.yaml");
        Files.createDirectories(helper.getParent());
        Files.write(helper, ("schemaVersion: att-dbhelper/v2.6\nid: extensions\nname: Extensions\ndescription: Extensions\n"
                + "connection:\n  url: jdbc:test\n  x-disabled: [not, a, connection field]\n  properties: {x-correlation-id: retained}\n"
                + "statement: {timeoutSeconds: 10, x-disabled: invalid}\n"
                + "transaction: {scope: case, x-disabled: invalid}\n"
                + "result: {maxRows: 20, x-disabled: invalid}\n"
                + "evidence: {sql: hash, x-disabled: invalid, output: {format: json, x-disabled: invalid}}\n"
                + "pool: {maxSize: 2, x-disabled: invalid}\n").getBytes("UTF-8"));
        Path config = tempDir.resolve("db-extension-config.yaml");
        Files.write(config, "schemaVersion: att-config/v2.11\ndbhelpers: [config/dbhelpers/extensions.yaml]\n".getBytes("UTF-8"));

        DbHelperConfig loaded = loadMigrated(config, tempDir).dbHelper("extensions");
        assertEquals("retained", loaded.properties().get("x-correlation-id"));
        assertEquals("hash", loaded.evidenceSql());
        assertNotNull(loaded.evidenceOutput());
    }

    @Test void loadsV26CallBackedToolsAndKeepsV25CommandOnly() throws Exception {
        Path configDirectory = tempDir.resolve("config");
        Files.createDirectories(configDirectory.resolve("dbhelpers"));
        Files.createDirectories(configDirectory.resolve("tools"));
        Files.write(configDirectory.resolve("dbhelpers/orders.yaml"), ("schemaVersion: att-dbhelper/v2.6\n" +
                "id: orders\nname: Orders\ndescription: Orders DB\nconnection: {url: 'jdbc:test'}\n").getBytes("UTF-8"));
        Files.write(configDirectory.resolve("tools/orders.yaml"), ("schemaVersion: att-tool-group/v2.9\n" +
                "id: orderTools\nname: Order tools\ndescription: Typed order queries\n" +
                "tools:\n  find:\n    name: Find order\n    description: Find by two parameters\n" +
                "    timeoutMs: 4321\n" +
                "    cache: {scope: case}\n" +
                "    call: \"#{db.orders.query(sql='select * from orders where id = ? and status = ?', params=[${input.id}, #{upper(${input.status})}])}\"\n" +
                "    arguments:\n      id: {name: ID, description: Order ID, required: true}\n" +
                "      status: {name: Status, description: Order status, required: true}\n").getBytes("UTF-8"));
        Path config = configDirectory.resolve("config.yaml");
        Files.write(config, ("schemaVersion: att-config/v2.11\n" +
                "dbhelpers: [config/dbhelpers/orders.yaml]\n" +
                "toolGroups: [config/tools/orders.yaml]\n" +
                "tools:\n  today:\n    name: Today\n    description: Normalized date\n" +
                "    timeoutMs: 3210\n" +
                "    call: \"#{upper(${input.value})}\"\n" +
                "    arguments:\n      value: {name: Value, description: Value, required: true}\n").getBytes("UTF-8"));

        FrameworkConfig loaded = loadMigrated(config);
        assertTrue(loaded.tool("orderTools.find").callBacked());
        assertTrue(loaded.tool("orderTools.find").caseCached());
        assertEquals(Long.valueOf(4321), loaded.tool("orderTools.find").timeoutMs());
        assertEquals("db.orders.query", new att.template.ToolCallParser().parse(loaded.tool("orderTools.find").call()).name());
        assertTrue(loaded.tool("today").callBacked());
        assertEquals(Long.valueOf(3210), loaded.tool("today").timeoutMs());
        assertTrue(loaded.tool("today").commandArgv().isEmpty());
        assertEquals("values", loaded.dbHelpers().get("orders").evidenceParameters());

        Path legacy = tempDir.resolve("legacy-v25-call.yaml");
        Files.write(legacy, ("schemaVersion: att-config/v2.11\ntools:\n  bad:\n" +
                "    name: Bad\n    description: Bad\n    call: '#{upper(input.value)}'\n" +
                "    arguments:\n      value: {name: Value, description: Value, required: true}\n").getBytes("UTF-8"));
        assertThrows(IllegalArgumentException.class, () -> loadMigrated(legacy));
    }

    @Test void rejectsAmbiguousAndProcessOnlyCallBackedToolFields() throws Exception {
        String prefix = "schemaVersion: att-config/v2.11\ntools:\n  bad:\n    name: Bad\n    description: Bad\n";
        FrameworkConfig shorthand = loadMigrated(write("call-shorthand.yaml",
                prefix + "    call: '#{upper(${value})}'\n" +
                        "    arguments:\n      value: {name: Value, description: Value, required: true}\n"));
        assertTrue(shorthand.tool("bad").callBacked());
        IllegalArgumentException bareInput = assertThrows(IllegalArgumentException.class,
                () -> loadMigrated(write("bare-input.yaml",
                        prefix + "    call: '#{upper(input.value)}'\n" +
                                "    arguments:\n      value: {name: Value, description: Value, required: true}\n")));
        assertTrue(bareInput.getMessage().contains("${input.value}"));
        assertThrows(IllegalArgumentException.class, () -> loadMigrated(write("both.yaml",
                prefix + "    command: [echo]\n    call: '#{upper(${input.value})}'\n")));
        assertThrows(IllegalArgumentException.class, () -> loadMigrated(write("output.yaml",
                prefix + "    call: '#{upper(${input.value})}'\n    output: json\n")));
        assertThrows(IllegalArgumentException.class, () -> loadMigrated(write("context.yaml",
                prefix + "    call: '#{upper(${CASE.value})}'\n")));
        assertThrows(IllegalArgumentException.class, () -> loadMigrated(write("nested-context.yaml",
                prefix + "    call: \"#{db.orders.query(sql='select ?', params=[#{upper(${CASE.value})}])}\"\n")));
        assertThrows(IllegalArgumentException.class, () -> loadMigrated(write("dynamic-sql-file.yaml",
                prefix + "    call: '#{db.orders.query(sqlFile=${input.file}, params=[])}'\n" +
                        "    arguments:\n      file: {name: File, description: SQL file, required: true}\n")));
        assertThrows(IllegalArgumentException.class, () -> loadMigrated(write("argv.yaml",
                prefix + "    call: '#{upper(${input.value})}'\n    arguments:\n" +
                        "      value: {name: Value, description: Value, required: true, argName: --value}\n")));
        assertThrows(IllegalArgumentException.class, () -> loadMigrated(write("cached-update.yaml",
                prefix + "    call: \"#{db.orders.update(sql='update t set v=1')}\"\n    cache: {scope: db}\n")));
    }

    @Test void loadsV25DbHelperInstancesFromDedicatedFiles() throws Exception {
        Path configDirectory = tempDir.resolve("config");
        Files.createDirectories(configDirectory.resolve("dbhelpers"));
        Files.write(configDirectory.resolve("dbhelpers/orders.yaml"), ("schemaVersion: att-dbhelper/v2.6\n" +
                "id: orders\nname: Orders DB\ndescription: Order queries\n" +
                "connection:\n  url: jdbc:test:orders\n  username: att\n  password: local\n" +
                "statement: {timeoutSeconds: 7}\n" +
                "transaction: {scope: case, onEnd: commit}\n" +
                "result: {maxRows: 25, maxCellBytes: 1024, maxBytes: 4096}\n").getBytes("UTF-8"));
        Files.write(configDirectory.resolve("dbhelpers/audit.yaml"), ("schemaVersion: att-dbhelper/v2.6\n" +
                "id: audit\nname: Audit DB\ndescription: Audit queries\n" +
                "connection: {url: 'jdbc:test:audit', readOnly: true}\n" +
                "transaction: {scope: statement, onEnd: rollback}\n").getBytes("UTF-8"));
        Path config = configDirectory.resolve("config.yaml");
        Files.write(config, ("schemaVersion: att-config/v2.11\n" +
                "dbhelpers: [config/dbhelpers/orders.yaml, config/dbhelpers/audit.yaml]\n").getBytes("UTF-8"));

        FrameworkConfig loaded = loadMigrated(config);
        assertEquals(7, loaded.dbHelper("orders").timeoutSeconds());
        assertEquals(25, loaded.dbHelper("orders").maxRows());
        assertEquals("case", loaded.dbHelper("orders").transactionScope());
        assertEquals("commit", loaded.dbHelper("orders").transactionOnEnd());
        assertTrue(loaded.dbHelper("AUDIT").readOnly());
        assertEquals("statement", loaded.dbHelper("audit").transactionScope());
        assertEquals("rollback", loaded.dbHelper("audit").transactionOnEnd());

        Path invalid = configDirectory.resolve("invalid.yaml");
        Files.write(invalid, ("schemaVersion: att-config/v2.11\n" +
                "dbhelpers: [config/dbhelpers/orders.yaml, config/dbhelpers/orders.yaml]\n").getBytes("UTF-8"));
        assertThrows(IllegalArgumentException.class, () -> loadMigrated(invalid));
    }

    @Test void executionSnapshotLoadsRunnableHelpersAndSkipsUnselectedMissingOrInvalidDeclarations() throws Exception {
        Path configDirectory=Files.createDirectories(tempDir.resolve("config"));
        Path helpers=Files.createDirectories(configDirectory.resolve("dbhelpers"));
        Files.write(helpers.resolve("orders.yaml"),("schemaVersion: att-dbhelper/v2.6\nid: orders\nname: Orders\n"
                +"description: Selected Helper\nconnection: {url: 'jdbc:att-test:orders'}\n").getBytes(StandardCharsets.UTF_8));
        Files.write(helpers.resolve("audit.yaml"),"[invalid: helper YAML\n".getBytes(StandardCharsets.UTF_8));
        Path config=configDirectory.resolve("config.yaml");
        Files.write(config,("schemaVersion: att-config/v2.13\nenvironment: SIT\n"
                +"environments:\n  SIT:\n    dbhelpers: [config/dbhelpers/orders.yaml, config/dbhelpers/audit.yaml, config/dbhelpers/missing.yaml]\n")
                .getBytes(StandardCharsets.UTF_8));
        Path packageRoot=Files.createDirectories(tempDir.resolve("snapshot-package"));
        FrameworkConfigLoader loader=new FrameworkConfigLoader();

        FrameworkConfig snapshot=loader.loadExecutionSnapshot(config,tempDir,packageRoot,"SIT");
        assertNotNull(snapshot.dbHelper("orders"));
        assertNull(snapshot.dbHelper("audit"));
        assertThrows(Exception.class,()->loader.load(config,tempDir,packageRoot,"SIT"),
                "Strict configuration loading continues rejecting missing and invalid declarations");
    }

    @Test void acceptedExecutionSnapshotPreservesFailureFromPresentHelperAndToleratesOmittedSibling() throws Exception {
        Path runtimeConfigRoot=Files.createDirectories(tempDir.resolve("accepted-runtime-config"));
        Path configDirectory=Files.createDirectories(runtimeConfigRoot.resolve("config"));
        Path helpers=Files.createDirectories(configDirectory.resolve("dbhelpers"));
        String variable="ATT_CONFIG_MISSING_"+java.util.UUID.randomUUID().toString().replace("-","").toUpperCase();
        assertNull(System.getenv(variable));
        Files.write(helpers.resolve("orders.yaml"),("schemaVersion: att-dbhelper/v2.6\nid: orders\nname: Orders\n"
                +"description: Selected Helper\nconnection: {url: '${ENV:"+variable+"}'}\n").getBytes("UTF-8"));
        Path config=configDirectory.resolve("config.yaml");
        Files.write(config,("schemaVersion: att-config/v2.13\nenvironment: SIT\n"
                +"environments:\n  SIT:\n    dbhelpers: [config/dbhelpers/orders.yaml, config/dbhelpers/missing.yaml]\n").getBytes("UTF-8"));
        FrameworkConfigLoader loader=new FrameworkConfigLoader();
        Path packageRoot=Files.createDirectories(tempDir.resolve("accepted-package"));
        Exception failure=assertThrows(Exception.class,
                ()->loader.loadAcceptedExecutionSnapshot(config,runtimeConfigRoot,packageRoot,"SIT"));
        StringBuilder trace=new StringBuilder();
        for(Throwable current=failure;current!=null;current=current.getCause())trace.append(current).append('\n');
        assertTrue(trace.toString().contains(variable),trace.toString());
        assertFalse(failure.getMessage().contains(variable),"The public exception summary stays concise");
    }

    @Test void validatesBuiltInsInReportAndToolCommandScopes() throws Exception {
        Path valid = tempDir.resolve("expressions.yaml");
        Files.write(valid, ("schemaVersion: att-config/v2.11\n" +
                "report: {fileNamePattern: \"#{upper(${suiteName})}.result.xlsx\"}\n" +
                "tools:\n  echo:\n    name: Echo\n    description: Echo\n" +
                "    command: [echo, \"#{trim(${input.value})}\"]\n" +
                "    stdoutFormat: text\n" +
                "    arguments:\n      value: {name: Value, description: Value, required: true}\n").getBytes("UTF-8"));
        FrameworkConfig config = loadMigrated(valid);
        assertEquals("#{upper(${suiteName})}.result.xlsx", config.report().fileNamePattern());

        Path invalidReport = tempDir.resolve("invalid-report-expression.yaml");
        Files.write(invalidReport, "schemaVersion: att-config/v2.11\nreport: {fileNamePattern: \"${suiteName}-#{external()}.xlsx\"}\n".getBytes("UTF-8"));
        assertThrows(IllegalArgumentException.class, () -> loadMigrated(invalidReport));

        Path bareReport = tempDir.resolve("bare-report-expression.yaml");
        Files.write(bareReport, "schemaVersion: att-config/v2.11\nreport: {fileNamePattern: \"#{upper(suiteName)}-${suiteName}.xlsx\"}\n".getBytes("UTF-8"));
        IllegalArgumentException bareReportError = assertThrows(IllegalArgumentException.class,
                () -> loadMigrated(bareReport));
        assertTrue(bareReportError.getMessage().contains("${suiteName}"));

        Path incompatibleReport = tempDir.resolve("uppercase-report-expression.yaml");
        Files.write(incompatibleReport, "schemaVersion: att-config/v2.11\nreport: {fileNamePattern: \"${SUITE_NAME}.result.xlsx\"}\n".getBytes("UTF-8"));
        assertThrows(IllegalArgumentException.class, () -> loadMigrated(incompatibleReport));

        Path invalidCommand = tempDir.resolve("invalid-command-expression.yaml");
        Files.write(invalidCommand, ("schemaVersion: att-config/v2.11\ntools:\n  echo:\n    name: Echo\n    description: Echo\n" +
                "    command: [echo, \"#{external(${value})}\"]\n" +
                "    arguments:\n      value: {name: Value, description: Value, required: true}\n").getBytes("UTF-8"));
        assertThrows(IllegalArgumentException.class, () -> loadMigrated(invalidCommand));

        Path invalidScopedPath = tempDir.resolve("invalid-command-scope.yaml");
        Files.write(invalidScopedPath, ("schemaVersion: att-config/v2.11\ntools:\n  echo:\n    name: Echo\n    description: Echo\n" +
                "    command: [echo, \"#{upper(${input.missing})}\"]\n" +
                "    arguments:\n      value: {name: Value, description: Value, required: true}\n").getBytes("UTF-8"));
        assertThrows(IllegalArgumentException.class, () -> loadMigrated(invalidScopedPath));

        Path bareArray = tempDir.resolve("bare-command-array.yaml");
        Files.write(bareArray, ("schemaVersion: att-config/v2.11\ntools:\n  echo:\n    name: Echo\n    description: Echo\n" +
                "    command: [echo, \"#{concat(value=[input.value])}\"]\n" +
                "    arguments:\n      value: {name: Value, description: Value, required: true}\n").getBytes("UTF-8"));
        IllegalArgumentException bareArrayError = assertThrows(IllegalArgumentException.class,
                () -> loadMigrated(bareArray));
        assertNotNull(bareArrayError.getMessage());
    }

    @Test void loadsV2AndRejectsGlobalStages() throws Exception {
        Path ok=tempDir.resolve("ok.yaml"); Files.write(ok,"schemaVersion: att-config/v2.11\noutputDirectory: out\n".getBytes("UTF-8"));
        assertEquals(Paths.get("out"),loadMigrated(ok).outputDirectory());
        assertEquals(10000, loadMigrated(ok).timeoutMs());
        Path rooted=tempDir.resolve("rooted.yaml"); Files.write(rooted,"schemaVersion: att-config/v2.11\ntestcase: {root: cases/nested}\ncaseLog: {yamlAnchors: true}\ntimeoutMs: 3600000\n".getBytes("UTF-8"));
        FrameworkConfig rootedConfig = loadMigrated(rooted);
        assertEquals(Paths.get("testcase"), rootedConfig.testcasesRoot());
        assertEquals(3600000, rootedConfig.timeoutMs());
        assertTrue(rootedConfig.caseLogYamlAnchors());
        assertFalse(loadMigrated(ok).caseLogYamlAnchors());
        Path excessive=tempDir.resolve("excessive.yaml"); Files.write(excessive,"schemaVersion: att-config/v2.11\ntimeoutMs: 3600001\n".getBytes("UTF-8"));
        assertThrows(IllegalArgumentException.class,()->loadMigrated(excessive));
        Path mismatch=tempDir.resolve("mismatch.yaml"); Files.write(mismatch,("schemaVersion: att-config/v2.11\ntools:\n  find:\n    name: 顯示 名稱 !\n    description: test\n    command: 'echo ${KeyWords}'\n    stdoutFormat: text\n    arguments:\n      keywords: {name: 關鍵 字詞 !, description: test, required: true}\n").getBytes("UTF-8"));
        assertThrows(IllegalArgumentException.class,()->loadMigrated(mismatch));
        Path direct=tempDir.resolve("direct.yaml"); Files.write(direct,("schemaVersion: att-config/v2.11\ntools:\n  find:\n    name: 顯示 名稱 !\n    description: test\n    command: 'echo ${keywords} ${input.keywords}'\n    stdoutFormat: text\n    arguments:\n      keywords: {name: 關鍵 字詞 !, description: test, required: true}\n").getBytes("UTF-8"));
        ToolConfig legacyScalar = loadMigrated(direct).tool("find");
        assertEquals("顯示 名稱 !", legacyScalar.name());
        assertEquals(java.util.Arrays.asList("echo", "${keywords}", "${input.keywords}"), legacyScalar.commandArgv());
        Path hiddenContext=tempDir.resolve("hidden-context.yaml"); Files.write(hiddenContext,("schemaVersion: att-config/v2.11\ntools:\n  find:\n    name: Find\n    description: test\n    command: 'echo ${CASE.caseId}'\n    arguments: {}\n").getBytes("UTF-8"));
        assertThrows(IllegalArgumentException.class,()->loadMigrated(hiddenContext));
        Path bad=tempDir.resolve("bad.yaml"); Files.write(bad,"stages: []\n".getBytes("UTF-8"));
        assertThrows(IllegalArgumentException.class,()->loadMigrated(bad));
    }


    @Test void rejectsLegacyGroupSshCredentialsDuringPackageToolMigration() throws Exception {
        Path group = tempDir.resolve("config/tools/database.yaml");
        Files.createDirectories(group.getParent());
        Files.write(group, ("schemaVersion: att-tool-group/v2.9\nid: database\nname: Database\n"
                + "description: Legacy direct SSH binding\n"
                + "ssh: {host: db.example, user: att, port: 2222}\ntools:\n"
                + "  select: {name: Select, description: Query row, command: [echo, ok]}\n").getBytes("UTF-8"));
        Path config = tempDir.resolve("config/config.yaml");
        Files.write(config, ("schemaVersion: att-config/v2.11\n"
                + "toolGroups: [config/tools/database.yaml]\n").getBytes("UTF-8"));
        IllegalArgumentException unsupported=assertThrows(IllegalArgumentException.class,
                () -> att.TestPackageTools.migrate(config,tempDir));
        assertTrue(unsupported.getMessage().contains("Legacy Tool Group direct SSH credentials"),unsupported.getMessage());
    }

    @Test void rejectsInvalidArgNameDefinitions() throws Exception {
        String prefix = "schemaVersion: att-config/v2.11\ntools:\n  sample:\n    name: Sample\n    description: Sample\n";
        Path embedded = tempDir.resolve("embedded.yaml");
        Files.write(embedded, (prefix + "    command: [echo, 'value=${value}']\n    arguments:\n      value: {name: Value, description: Value, required: false, argName: --value}\n").getBytes("UTF-8"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> loadMigrated(embedded)).getMessage() != null);

        Path duplicate = tempDir.resolve("duplicate-arg-name.yaml");
        Files.write(duplicate, (prefix + "    command: [echo, '${value}', '${input.value}']\n    arguments:\n      value: {name: Value, description: Value, required: false, argName: --value}\n").getBytes("UTF-8"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> loadMigrated(duplicate)).getMessage() != null);

        Path unused = tempDir.resolve("unused-arg-name.yaml");
        Files.write(unused, (prefix + "    command: [echo]\n    arguments:\n      value: {name: Value, description: Value, required: false, argName: --value}\n").getBytes("UTF-8"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> loadMigrated(unused)).getMessage() != null);

        Path invalidMode = tempDir.resolve("invalid-arg-name-mode.yaml");
        Files.write(invalidMode, (prefix + "    command: [echo, '${value}']\n    arguments:\n      value: {name: Value, description: Value, required: false, argName: --value, argNameMode: sometimes}\n").getBytes("UTF-8"));
        assertThrows(IllegalArgumentException.class, () -> loadMigrated(invalidMode));
    }

    @Test void reportsToolConfigurationCodeFileFieldAndRepairHint() throws Exception {
        Path config = tempDir.resolve("bad-tool.yaml");
        Files.write(config, ("schemaVersion: att-config/v2.11\n" +
                "tools:\n  sample:\n    name: Sample\n    description: Sample\n" +
                "    command: [echo, '${missing}']\n" +
                "    stdoutFormat: text\n" +
                "    arguments:\n      value: {name: Value, description: Value, required: true}\n").getBytes("UTF-8"));

        att.validation.DiagnosticException error = assertThrows(att.validation.DiagnosticException.class,
                () -> loadMigrated(config));

        assertEquals(att.validation.DiagnosticCodes.TOOL_INVALID, error.code());
        assertEquals("$ATT_PACKAGE_ROOT/tools/sample.yaml", error.file());
        assertTrue(error.field().contains("tools"));
        assertTrue(error.detail().contains("missing"));
        assertNotNull(error.suggestion());
    }

    @Test void loadsMultipleDelimitedArgumentsAndArgNameModes() throws Exception {
        Path config = tempDir.resolve("multiple-delimited.yaml");
        Files.write(config, ("schemaVersion: att-config/v2.11\n" +
                "tools:\n  capture:\n    name: Capture\n    description: Capture lists\n" +
                "    command: [capture, '${keywords}', '${types}']\n" +
                "    stdoutFormat: text\n" +
                "    arguments:\n" +
                "      keywords: {name: Keywords, description: Search words, required: true, delimit: ',', argName: --keyword, argNameMode: repeat}\n" +
                "      types: {name: Types, description: Transaction types, required: true, delimit: '|', argName: --types}\n").getBytes("UTF-8"));

        ToolConfig tool = loadMigrated(config).tool("capture");

        assertEquals(",", tool.arguments().get("keywords").delimit());
        assertEquals("repeat", tool.arguments().get("keywords").argNameMode());
        assertEquals("|", tool.arguments().get("types").delimit());
        assertEquals("once", tool.arguments().get("types").argNameMode());
    }

    @Test void v26RejectsLegacyDelimitAndReservedQualifiedBuiltInNames() throws Exception {
        Path delimiter = write("v26-delimit.yaml", "schemaVersion: att-config/v2.11\ntools:\n  capture:\n    name: Capture\n    description: Capture\n    command: [capture, '${values}']\n    arguments:\n      values: {name: Values, description: Values, required: true, delimit: ','}\n");
        assertEquals(",",loadMigrated(delimiter).tool("capture").arguments().get("values").delimit());

        Path configDirectory = tempDir.resolve("config");
        Files.createDirectories(configDirectory.resolve("tools"));
        Files.write(configDirectory.resolve("tools/str.yaml"), ("schemaVersion: att-tool-group/v2.9\nid: str\nname: Strings\ndescription: Strings\ntools:\n  custom:\n    name: Custom\n    description: Reserved package\n    command: [echo]\n").getBytes("UTF-8"));
        Path reserved = configDirectory.resolve("reserved-qualified.yaml");
        Files.write(reserved, "schemaVersion: att-config/v2.11\ntoolGroups: [config/tools/str.yaml]\n".getBytes("UTF-8"));
        assertThrows(IllegalArgumentException.class, () -> loadMigrated(reserved));
    }

    @Test void rejectsDuplicateGroupIdsUnsafePathsAndReservedGlobalNames() throws Exception {
        Path configDirectory = tempDir.resolve("config"); Files.createDirectories(configDirectory.resolve("tools"));
        String group = "schemaVersion: att-tool-group/v2.9\nid: duplicate\nname: Group\ndescription: Group\ntools:\n  echo:\n    name: Echo\n    description: Echo\n    command: [echo]\n";
        Files.write(configDirectory.resolve("tools/one.yaml"), group.getBytes("UTF-8"));
        Files.write(configDirectory.resolve("tools/two.yaml"), group.getBytes("UTF-8"));
        Path duplicate = configDirectory.resolve("duplicate.yaml");
        Files.write(duplicate, "schemaVersion: att-config/v2.11\ntoolGroups: [config/tools/one.yaml, config/tools/two.yaml]\n".getBytes("UTF-8"));
        assertThrows(IllegalArgumentException.class, () -> loadMigrated(duplicate));
        Path unsafe = configDirectory.resolve("unsafe.yaml");
        Files.write(unsafe, "schemaVersion: att-config/v2.11\ntoolGroups: [../outside.yaml]\n".getBytes("UTF-8"));
        assertThrows(IllegalArgumentException.class, () -> loadMigrated(unsafe));
        Path reserved = configDirectory.resolve("reserved.yaml");
        Files.write(reserved, ("schemaVersion: att-config/v2.11\ntools:\n  nvl:\n    name: NVL\n    description: reserved\n    command: [echo]\n").getBytes("UTF-8"));
        assertThrows(IllegalArgumentException.class, () -> loadMigrated(reserved));
    }

    @Test void loadsPerformanceHardeningLimitsAndWorkbookDisableMode() throws Exception {
        Path config = tempDir.resolve("performance.yaml");
        Files.write(config, ("schemaVersion: att-config/v2.11\n" +
                "execution:\n  processOutput: {memoryLimitBytes: 4096, artifactLimitBytes: 8192}\n" +
                "report:\n  mode: none\n  html: {caseLogInlineLimitBytes: 2048}\n  junit: {caseLogEmbedThresholdBytes: 1024}\n").getBytes("UTF-8"));
        FrameworkConfig loaded = loadMigrated(config);
        assertEquals(4096, loaded.processOutput().memoryLimitBytes());
        assertEquals(8192, loaded.processOutput().artifactLimitBytes());
        assertEquals("none", loaded.report().mode());
        assertEquals(2048, loaded.report().htmlCaseLogInlineLimitBytes());
        assertThrows(IllegalArgumentException.class, () -> loadMigrated(write("bad-performance.yaml", "schemaVersion: att-config/v2.11\nexecution: {processOutput: {memoryLimitBytes: 4096, artifactLimitBytes: 2048}}\n")));
    }

    private FrameworkConfig loadMigrated(Path path) throws Exception {
        return loadMigrated(path,tempDir,null);
    }
    private FrameworkConfig loadMigrated(Path path,Path root) throws Exception {
        return loadMigrated(path,root,null);
    }
    private FrameworkConfig loadMigrated(Path path,Path root,String environment) throws Exception {
        att.TestPackageTools.migrate(path,root);
        return new FrameworkConfigLoader().load(path,root,environment);
    }

    private Path write(String name, String content) throws Exception { Path file = tempDir.resolve(name); Files.write(file, content.getBytes("UTF-8")); return file; }
}
