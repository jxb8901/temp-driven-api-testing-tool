/* Author: Jeffrey + ChatGPT */
package att.migrate;

import att.TestSchemas;
import att.config.FrameworkConfig;
import att.config.FrameworkConfigLoader;
import att.flow.FlowRegistry;
import att.testcase.TestCaseDefinitionResolver;
import att.validation.SchemaFiles;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PackageMigratorTest {
    @TempDir Path temp;

    @Test void goldenSingleStageMigratesToFlowAndDefinitionWithSourceWorkbook() throws Exception {
        Path home = temp.resolve("att-home");
        Path pkg = home.resolve("packages/migrate_golden");
        Path output = temp.resolve("out-golden");
        writeMinimalConfig(home);
        writeGoldenPackage(pkg);
        TestSchemas.install(pkg);

        FrameworkConfig config = loadConfig(home, pkg);
        byte[] sourceBytes = Files.readAllBytes(pkg.resolve("testcase/quick_start.xlsx"));
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            MigrationResult result = new PackageMigrator(pkg, config, false, output).migrate();
            assertTrue(result.success(), result.toMap().toString());
            assertTrue(Files.isRegularFile(output.resolve("flows/QUICK_START/flow.yaml")));
            assertTrue(Files.isRegularFile(output.resolve("testcase/quickStart/testcase.yaml")));
            assertTrue(Files.isRegularFile(output.resolve("testdata/quick_start.xlsx")));
            assertFalse(Files.exists(output.resolve("testcase/quick_start.xlsx")));
            assertFalse(Files.exists(output.resolve("testcase/quick_start.yaml")));
            assertFalse(Files.exists(output.resolve("templates/QUICK_START/template.yaml")));

            String definition = Files.readString(output.resolve("testcase/quickStart/testcase.yaml"));
            assertTrue(definition.contains("schemaVersion: att-testcase/v1"));
            assertTrue(definition.contains("template: sourceWorkbook"));
            assertTrue(definition.contains("flow: QUICK_START.v1"));
            assertArrayEquals(sourceBytes, Files.readAllBytes(output.resolve("testdata/quick_start.xlsx")));
            assertArrayEquals(sourceBytes, Files.readAllBytes(pkg.resolve("testcase/quick_start.xlsx")),
                    "Source workbook bytes must remain unchanged");

            String flow = Files.readString(output.resolve("flows/QUICK_START/flow.yaml"));
            assertTrue(flow.contains("schemaVersion: att-flow/v3.6"));
            assertTrue(flow.contains("id: QUICK_START.v1"));
            assertTrue(flow.contains("name: QUICK_START"));

            assertEquals("quickStart.default.QS-1", firstKey(result.caseIdMappings()));
            assertEquals("quickStart.QS-1", result.caseIdMappings().get("quickStart.default.QS-1"));

            FrameworkConfig outputConfig = loadConfig(home, output);
            FlowRegistry flows = new FlowRegistry(output, outputConfig, true);
            assertTrue(flows.ids().contains("QUICK_START.v1"));
            assertTrue(flows.ids().contains("common.compose.v1"));
            new TestCaseDefinitionResolver(SchemaFiles.resolveVersion(output, "att-testcase/v1"))
                    .resolve(output.resolve("testcase/quickStart/testcase.yaml"), "migrate_golden", output,
                            outputConfig.templatesRoot(), new TestCaseDefinitionResolver.Options());
        } finally {
            restoreHome(previousHome);
        }
    }

    @Test void unicodeTemplateNameAndNestedFlowArePreserved() throws Exception {
        Path home = temp.resolve("att-home-unicode");
        Path pkg = home.resolve("packages/migrate_unicode");
        Path output = temp.resolve("out-unicode");
        writeMinimalConfig(home);
        writeUnicodeNestedPackage(pkg);
        TestSchemas.install(pkg);
        FrameworkConfig config = loadConfig(home, pkg);
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            MigrationResult result = new PackageMigrator(pkg, config, false, output).migrate();
            assertTrue(result.success(), result.toMap().toString());
            String flow = Files.readString(output.resolve("flows/DEMO/NESTED/flow.yaml"));
            assertTrue(flow.contains("name: 中文嵌套示例"));
            assertTrue(flow.contains("use: common.identity.v1"));
            assertTrue(Files.isRegularFile(output.resolve("flows/common/identity/flow.yaml")));
        } finally {
            restoreHome(previousHome);
        }
    }

    @Test void multiStageAndMixedTemplateAreBlocked() throws Exception {
        Path home = temp.resolve("att-home-neg");
        Path pkg = home.resolve("packages/migrate_neg");
        writeMinimalConfig(home);
        writeNegativePackage(pkg);
        TestSchemas.install(pkg);
        FrameworkConfig config = loadConfig(home, pkg);
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            MigrationResult dryRun = new PackageMigrator(pkg, config, true, null).migrate();
            assertFalse(dryRun.success(), dryRun.toMap().toString());
            assertTrue(dryRun.resources().stream().anyMatch(item ->
                    item.status() == MigrationStatus.BLOCKED && item.reason() != null
                            && item.reason().contains("exactly one Stage")));
            assertTrue(dryRun.resources().stream().anyMatch(item ->
                    item.status() == MigrationStatus.BLOCKED && item.reason() != null
                            && item.reason().contains("Mixed Template")));
            assertTrue(Files.exists(pkg.resolve("testcase/multi.xlsx")));
            assertTrue(Files.exists(pkg.resolve("testcase/mixed.xlsx")));
        } finally {
            restoreHome(previousHome);
        }
    }

    @Test void dryRunLeavesSourceUntouchedAndRemappingIsDeterministic() throws Exception {
        Path home = temp.resolve("att-home-dry");
        Path pkg = home.resolve("packages/migrate_dry");
        Path out1 = temp.resolve("out-dry-1");
        Path out2 = temp.resolve("out-dry-2");
        writeMinimalConfig(home);
        writeGoldenPackage(pkg);
        TestSchemas.install(pkg);
        FrameworkConfig config = loadConfig(home, pkg);
        String fingerprint = fingerprint(pkg);
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            MigrationResult dry = new PackageMigrator(pkg, config, true, null).migrate();
            assertTrue(dry.success(), dry.toMap().toString());
            assertEquals(fingerprint, fingerprint(pkg), "Dry-run must not mutate the source Package");

            MigrationResult first = new PackageMigrator(pkg, config, false, out1).migrate();
            MigrationResult second = new PackageMigrator(pkg, config, false, out2).migrate();
            assertTrue(first.success());
            assertTrue(second.success());
            assertEquals(first.caseIdMappings(), second.caseIdMappings());
            assertEquals(Files.readString(out1.resolve("flows/QUICK_START/flow.yaml")),
                    Files.readString(out2.resolve("flows/QUICK_START/flow.yaml")));
            assertEquals(Files.readString(out1.resolve("testcase/quickStart/testcase.yaml")),
                    Files.readString(out2.resolve("testcase/quickStart/testcase.yaml")));
            assertEquals(fingerprint, fingerprint(pkg), "Write migrate must not mutate the source Package");
        } finally {
            restoreHome(previousHome);
        }
    }

    @Test void resolvePackageRootRequiresAttHomeChild() throws Exception {
        Path home = temp.resolve("att-home-resolve");
        Path pkg = home.resolve("packages/demo");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("package.yaml"), "schemaVersion: att-package/v1\n");
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            assertEquals(pkg.toRealPath(), PackageMigrator.resolvePackageRoot("demo"));
            assertThrows(IllegalArgumentException.class, () -> PackageMigrator.resolvePackageRoot("../demo"));
        } finally {
            restoreHome(previousHome);
        }
    }

    private static FrameworkConfig loadConfig(Path home, Path pkg) throws Exception {
        return new FrameworkConfigLoader().load(home.resolve("config/config.yaml"), pkg, pkg, null);
    }

    private static void writeMinimalConfig(Path home) throws Exception {
        Files.createDirectories(home.resolve("config"));
        Files.writeString(home.resolve("config/config.yaml"),
                "schemaVersion: att-config/v2.13\noutputDirectory: output\nenvironment: SIT\n"
                        + "templates: {root: templates}\ntestcase: {root: testcase}\n",
                StandardCharsets.UTF_8);
    }

    private static void writeGoldenPackage(Path pkg) throws Exception {
        Files.createDirectories(pkg.resolve("templates/QUICK_START"));
        Files.createDirectories(pkg.resolve("flows/common/compose"));
        Files.createDirectories(pkg.resolve("testcase"));
        Files.writeString(pkg.resolve("package.yaml"),
                "schemaVersion: att-package/v1\nmetadata:\n  name: Migrate Golden\n", StandardCharsets.UTF_8);
        Files.writeString(pkg.resolve("templates/QUICK_START/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: QUICK_START\n"
                        + "description: Offline migrate golden fixture.\n"
                        + "actions:\n  capture:\n    type: assign\n    name: amount\n"
                        + "    expression: \"${EXEC.INPUT.amount}\"\n"
                        + "  verify:\n    type: assert\n"
                        + "    assert: \"#{${EXEC.VARS.amount} == ${EXEC.INPUT.expected}}\"\n"
                        + "    expected: \"${EXEC.INPUT.expected}\"\n"
                        + "    actual: \"${EXEC.VARS.amount}\"\n", StandardCharsets.UTF_8);
        Files.writeString(pkg.resolve("flows/common/compose/flow.yaml"),
                "schemaVersion: att-flow/v3.6\nid: common.compose.v1\nname: Compose\n"
                        + "description: Nested dependency retained by copy.\n"
                        + "actions:\n  mark:\n    type: assign\n    name: nested\n    expression: \"ok\"\n",
                StandardCharsets.UTF_8);
        writeWorkbook(pkg.resolve("testcase/quick_start.xlsx"), "QuickStart",
                new String[]{"Case ID", "Tags", "Name", "Amount", "Expected", "Template"},
                new String[][]{
                        {"QS-1", "smoke", "One", "10", "10", "QUICK_START"},
                        {"QS-2", "smoke", "Two", "20", "20", "QUICK_START"}
                }, 2);
        Files.writeString(pkg.resolve("testcase/quick_start.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: quickStart\nexcel:\n  sheet: QuickStart\n  headerRows: 2\n"
                        + "  caseId: Case ID\n  tags: Tags\n"
                        + "  dataColumns: name=Name, amount=Amount, expected=Expected\n"
                        + "stages:\n  - key: main\n    template: Template\n    required: true\n    onFailure: stop\n    runWhen: normal\n"
                        + "report:\n  columns:\n    result: Test Result\n    durationMs: Duration(ms)\n"
                        + "    expectedResult: Expected Result\n    actualResult: Actual Result\n    runTime: Run Time\n",
                StandardCharsets.UTF_8);
    }

    private static void writeUnicodeNestedPackage(Path pkg) throws Exception {
        Files.createDirectories(pkg.resolve("templates/DEMO/NESTED"));
        Files.createDirectories(pkg.resolve("flows/common/identity"));
        Files.createDirectories(pkg.resolve("testcase"));
        Files.writeString(pkg.resolve("package.yaml"),
                "schemaVersion: att-package/v1\nmetadata:\n  name: Migrate Unicode\n", StandardCharsets.UTF_8);
        Files.writeString(pkg.resolve("templates/DEMO/NESTED/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: 中文嵌套示例\n"
                        + "description: Unicode display name with nested Flow.\n"
                        + "actions:\n  nested:\n    type: flow\n    use: common.identity.v1\n"
                        + "  done:\n    type: log\n    message: \"case=${EXEC.ID}\"\n", StandardCharsets.UTF_8);
        Files.writeString(pkg.resolve("flows/common/identity/flow.yaml"),
                "schemaVersion: att-flow/v3.6\nid: common.identity.v1\nname: Identity\n"
                        + "description: Nested dependency.\n"
                        + "actions:\n  echo:\n    type: assign\n    name: identity\n    expression: \"${EXEC.ID}\"\n",
                StandardCharsets.UTF_8);
        writeWorkbook(pkg.resolve("testcase/nested.xlsx"), "Cases",
                new String[]{"ID", "Tags", "Template"},
                new String[][]{{"N1", "nested", "中文嵌套示例"}}, 1);
        Files.writeString(pkg.resolve("testcase/nested.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: nested\nexcel:\n  sheet: Cases\n  headerRows: 1\n"
                        + "  caseId: ID\n  tags: Tags\n"
                        + "stages:\n  - key: main\n    template: Template\n    required: true\n",
                StandardCharsets.UTF_8);
    }

    private static void writeNegativePackage(Path pkg) throws Exception {
        Files.createDirectories(pkg.resolve("templates/A"));
        Files.createDirectories(pkg.resolve("templates/B"));
        Files.createDirectories(pkg.resolve("testcase"));
        Files.writeString(pkg.resolve("package.yaml"),
                "schemaVersion: att-package/v1\nmetadata:\n  name: Migrate Negative\n", StandardCharsets.UTF_8);
        Files.writeString(pkg.resolve("templates/A/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: A\ndescription: A\nactions:\n  log:\n    type: log\n    message: a\n",
                StandardCharsets.UTF_8);
        Files.writeString(pkg.resolve("templates/B/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: B\ndescription: B\nactions:\n  log:\n    type: log\n    message: b\n",
                StandardCharsets.UTF_8);
        writeWorkbook(pkg.resolve("testcase/multi.xlsx"), "Cases",
                new String[]{"ID", "Tags", "Stage1", "Stage2"},
                new String[][]{{"M1", "multi", "A", "B"}}, 1);
        Files.writeString(pkg.resolve("testcase/multi.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: multi\nexcel:\n  sheet: Cases\n  headerRows: 1\n"
                        + "  caseId: ID\n  tags: Tags\n"
                        + "stages:\n  - key: one\n    template: Stage1\n    required: true\n"
                        + "  - key: two\n    template: Stage2\n    required: true\n",
                StandardCharsets.UTF_8);
        writeWorkbook(pkg.resolve("testcase/mixed.xlsx"), "Cases",
                new String[]{"ID", "Tags", "Template"},
                new String[][]{{"X1", "mixed", "A"}, {"X2", "mixed", "B"}}, 1);
        Files.writeString(pkg.resolve("testcase/mixed.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: mixed\nexcel:\n  sheet: Cases\n  headerRows: 1\n"
                        + "  caseId: ID\n  tags: Tags\n"
                        + "stages:\n  - key: main\n    template: Template\n    required: true\n",
                StandardCharsets.UTF_8);
    }

    private static void writeWorkbook(Path path, String sheetName, String[] headers, String[][] rows, int headerRows)
            throws Exception {
        try (XSSFWorkbook workbook = new XSSFWorkbook(); OutputStream output = Files.newOutputStream(path)) {
            Sheet sheet = workbook.createSheet(sheetName);
            for (int header = 0; header < headerRows; header++) {
                Row row = sheet.createRow(header);
                for (int col = 0; col < headers.length; col++) {
                    if (header == headerRows - 1) row.createCell(col).setCellValue(headers[col]);
                    else row.createCell(col).setCellValue("H" + header);
                }
            }
            for (int i = 0; i < rows.length; i++) {
                Row row = sheet.createRow(headerRows + i);
                for (int col = 0; col < rows[i].length; col++) row.createCell(col).setCellValue(rows[i][col]);
            }
            workbook.write(output);
        }
    }

    private static String fingerprint(Path root) throws Exception {
        StringBuilder out = new StringBuilder();
        try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
            walk.sorted().forEach(path -> {
                try {
                    out.append(root.relativize(path)).append(':');
                    if (Files.isRegularFile(path)) out.append(Files.size(path)).append(':')
                            .append(Files.getLastModifiedTime(path).toMillis());
                    out.append('\n');
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
        }
        return out.toString();
    }

    private static String firstKey(Map<String, String> map) {
        return map.keySet().iterator().next();
    }

    private static void restoreHome(String previousHome) {
        if (previousHome == null) System.clearProperty("att.home");
        else System.setProperty("att.home", previousHome);
    }
}
