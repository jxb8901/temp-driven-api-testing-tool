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
import java.util.List;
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
            assertTrue(Files.isRegularFile(output.resolve("templates/QUICK_START/template.yaml")),
                    "Templates are retained conservatively");

            String definition = readUtf8(output.resolve("testcase/quickStart/testcase.yaml"));
            assertTrue(definition.contains("schemaVersion: att-testcase/v1"));
            assertTrue(definition.contains("template: sourceWorkbook"));
            assertTrue(definition.contains("flow: QUICK_START.v1"));
            assertArrayEquals(sourceBytes, Files.readAllBytes(output.resolve("testdata/quick_start.xlsx")));
            assertArrayEquals(sourceBytes, Files.readAllBytes(pkg.resolve("testcase/quick_start.xlsx")),
                    "Source workbook bytes must remain unchanged");

            String flow = readUtf8(output.resolve("flows/QUICK_START/flow.yaml"));
            assertTrue(flow.contains("schemaVersion: att-flow/v3.6"));
            assertTrue(flow.contains("id: QUICK_START.v1"));
            assertTrue(flow.contains("name: QUICK_START"));

            assertEquals("quickStart.default.QS-1", firstKey(result.caseIdMappings()));
            assertEquals("quickStart.QS-1", result.caseIdMappings().get("quickStart.default.QS-1"));

            FrameworkConfig outputConfig = loadConfig(home, output);
            assertEquals("Test Result", outputConfig.report().columns().get("result"));
            assertEquals("Duration(ms)", outputConfig.report().columns().get("durationMs"));
            assertEquals("Run Time", outputConfig.report().columns().get("runTime"));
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
            String flow = readUtf8(output.resolve("flows/DEMO/NESTED/flow.yaml"));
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
            assertEquals(readUtf8(out1.resolve("flows/QUICK_START/flow.yaml")),
                    readUtf8(out2.resolve("flows/QUICK_START/flow.yaml")));
            assertEquals(readUtf8(out1.resolve("testcase/quickStart/testcase.yaml")),
                    readUtf8(out2.resolve("testcase/quickStart/testcase.yaml")));
            assertEquals(fingerprint, fingerprint(pkg), "Write migrate must not mutate the source Package");
        } finally {
            restoreHome(previousHome);
        }
    }

    @Test void resolvePackageRootRequiresAttHomeChild() throws Exception {
        Path home = temp.resolve("att-home-resolve");
        Path pkg = home.resolve("packages/demo");
        Files.createDirectories(pkg);
        writeUtf8(pkg.resolve("package.yaml"), "schemaVersion: att-package/v1\n");
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            assertEquals(pkg.toRealPath(), PackageMigrator.resolvePackageRoot("demo"));
            assertThrows(IllegalArgumentException.class, () -> PackageMigrator.resolvePackageRoot("../demo"));
        } finally {
            restoreHome(previousHome);
        }
    }

    @Test void multiSheetSuitePlansOneDefinitionPerGroup() throws Exception {
        Path home = temp.resolve("att-home-multisheet");
        Path pkg = home.resolve("packages/migrate_multisheet");
        Path output = temp.resolve("out-multisheet");
        writeMinimalConfig(home);
        writeMultiSheetPackage(pkg);
        TestSchemas.install(pkg);
        FrameworkConfig config = loadConfig(home, pkg);
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            MigrationResult dry = new PackageMigrator(pkg, config, true, null).migrate();
            assertTrue(dry.success(), dry.toMap().toString());
            MigrationResult result = new PackageMigrator(pkg, config, false, output).migrate();
            assertTrue(result.success(), result.toMap().toString());
            assertTrue(Files.isRegularFile(output.resolve("testdata/multi_sheet.xlsx")));
            assertTrue(Files.isRegularFile(output.resolve(MigrateIds.definitionDirectory(
                    MigrateIds.definitionIdFromWorkbookIdAndGroup("multiSheet", "one"))).resolve("testcase.yaml")));
            assertTrue(Files.isRegularFile(output.resolve(MigrateIds.definitionDirectory(
                    MigrateIds.definitionIdFromWorkbookIdAndGroup("multiSheet", "two"))).resolve("testcase.yaml")));
            assertEquals(2, result.caseIdMappings().size(), result.caseIdMappings().toString());
        } finally {
            restoreHome(previousHome);
        }
    }

    @Test void multiSheetYamlOverlaysKeepLegacyInputsAndSourceWorkbookReports() throws Exception {
        Path home = temp.resolve("att-home-multisheet-overlay");
        Path pkg = home.resolve("packages/migrate_multisheet_overlay");
        Path output = temp.resolve("out-multisheet-overlay");
        writeMinimalConfig(home);
        writeMultiSheetOverlayPackage(pkg);
        TestSchemas.install(pkg);
        FrameworkConfig config = loadConfig(home, pkg);
        byte[] originalWorkbook = Files.readAllBytes(pkg.resolve("testcase/grouped.xlsx"));
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            FrameworkConfig legacySuite = new att.config.SuiteConfigResolver(pkg, config)
                    .resolve(pkg.resolve("testcase/grouped.xlsx"));
            List<att.core.TestCase> legacyCases = new att.excel.ExcelTestSuiteLoader(legacySuite)
                    .load(pkg.resolve("testcase/grouped.xlsx"));
            assertEquals("101", legacyCases.get(0).caseData().get("amount"),
                    "The fixture gives the base Excel input a conflicting value.");
            assertEquals(Integer.valueOf(7), legacyCases.get(0).stage("main").values().get("amount"),
                    "Legacy Stage selector YAML must take precedence over the base Excel input.");
            new att.snapshot.TestcaseSnapshotService().write(pkg.resolve("testcase/grouped.xlsx"), legacySuite, legacyCases);
            att.core.RunSummary legacy = new att.core.FrameworkEngine(pkg, config).run(
                    att.core.ExecutionOptionsTestSupport.parse(new String[]{
                            "run", "--suite", "testcase/grouped.xlsx", "--run-id", "LEGACY-GROUPED-MIGRATE"}));
            assertEquals(2, legacy.passed() + legacy.failed());
            assertEquals(2, legacy.passed());
            assertEquals(0, legacy.failed());

            MigrationResult migrated = new PackageMigrator(pkg, config, false, output).migrate();
            assertTrue(migrated.success(), migrated.toMap().toString());
            assertEquals(2, migrated.caseIdMappings().size(), migrated.caseIdMappings().toString());
            String oneDefinitionId = MigrateIds.definitionIdFromWorkbookIdAndGroup("grouped", "one");
            String twoDefinitionId = MigrateIds.definitionIdFromWorkbookIdAndGroup("grouped", "two");
            assertEquals(oneDefinitionId + ".A1",
                    migrated.caseIdMappings().get("grouped.one.A1"));
            assertEquals(twoDefinitionId + ".B1",
                    migrated.caseIdMappings().get("grouped.two.B1"));
            assertArrayEquals(originalWorkbook, Files.readAllBytes(pkg.resolve("testcase/grouped.xlsx")),
                    "Migration must preserve the original workbook bytes.");

            FrameworkConfig outputConfig = loadConfig(home, output);
            Map<String, String> runIdsBySheet = new java.util.LinkedHashMap<String, String>();
            runIdsBySheet.put("Cases", "NATIVE-GROUPED-ONE");
            runIdsBySheet.put("Extra", "NATIVE-GROUPED-TWO");
            for (Map.Entry<String, String> group : runIdsBySheet.entrySet()) {
                String definitionId = "Cases".equals(group.getKey()) ? oneDefinitionId : twoDefinitionId;
                Path definition = output.resolve(MigrateIds.definitionDirectory(definitionId)).resolve("testcase.yaml");
                att.testcase.TestCaseResolutionResult resolution = new att.testcase.TestCaseDefinitionResolver(
                        SchemaFiles.resolveVersion(output, "att-testcase/v1")).resolve(definition, "grouped", output,
                        outputConfig.templatesRoot(), new att.testcase.TestCaseDefinitionResolver.Options());
                assertEquals(1, resolution.selectedCases().size());
                Map<String, Object> inputs = resolution.selectedCases().get(0).inputs();
                assertEquals("Cases".equals(group.getKey()) ? Integer.valueOf(7) : Integer.valueOf(9), inputs.get("amount"));
                if ("Cases".equals(group.getKey())) assertTrue(inputs.get("payload") instanceof Map, String.valueOf(inputs.get("payload")));
                else assertTrue(inputs.get("payload") instanceof List, String.valueOf(inputs.get("payload")));
                assertTrue(inputs.containsKey("nullable"));
                assertNull(inputs.get("nullable"));
                assertEquals("Cases".equals(group.getKey()) ? "two: # tag" : "ready #2", inputs.get("note"));
                assertEquals("PASS", inputs.get("ExpectedCtStus"));
                assertEquals("Cases".equals(group.getKey()) ? Integer.valueOf(5678) : Integer.valueOf(9876),
                        inputs.get("cinNo"));
                assertTrue(inputs.get("ExpectedResult") instanceof Map, String.valueOf(inputs.get("ExpectedResult")));
                assertEquals(Integer.valueOf("Cases".equals(group.getKey()) ? 0 : 1),
                        ((Map<?, ?>) inputs.get("ExpectedResult")).get("code"));
                assertEquals(2, resolution.selectedCases().get(0).sourceProvenance().row().intValue());
                @SuppressWarnings("unchecked")
                Map<String, Object> flow = (Map<String, Object>) att.config.YamlSupport.load(output.resolve(
                        MigrateIds.flowDirectoryFromId(MigrateIds.flowIdFromTemplatePath(
                                "Cases".equals(group.getKey()) ? "A" : "B")))
                        .resolve("flow.yaml"));
                @SuppressWarnings("unchecked")
                Map<String, Object> actions = (Map<String, Object>) flow.get("actions");
                assertEquals(java.util.Arrays.asList("before", "show", "after"),
                        new java.util.ArrayList<String>(actions.keySet()), "Flow action order must match the Legacy Template.");
                att.core.RunSummary nativeRun = new att.core.FrameworkEngine(output, outputConfig)
                        .runNativeCases(resolution, group.getValue(), null, false, false, null);
                assertEquals(1, nativeRun.passed());
                assertEquals(0, nativeRun.failed());
                Path report = output.resolve("output").resolve(group.getValue())
                        .resolve("workbooks/native-cases.source-workbook.xlsx");
                assertTrue(Files.isRegularFile(report), "sourceWorkbook XLSX report must be written for " + group.getKey());
                @SuppressWarnings("unchecked")
                Map<String, Object> manifest = (Map<String, Object>) new org.yaml.snakeyaml.Yaml().load(
                        readUtf8(output.resolve("output").resolve(group.getValue()).resolve("run.yaml")));
                @SuppressWarnings("unchecked")
                Map<String, Object> run = (Map<String, Object>) manifest.get("run");
                @SuppressWarnings("unchecked")
                Map<String, Object> sourceReport = (Map<String, Object>) run.get("sourceWorkbookReport");
                assertEquals("written", sourceReport.get("status"));
                try (java.io.InputStream input = Files.newInputStream(report);
                     XSSFWorkbook workbook = new XSSFWorkbook(input)) {
                    Sheet sheet = workbook.getSheet(group.getKey());
                    assertNotNull(sheet);
                    assertEquals("A2&\"-calc\"", sheet.getRow(1).getCell(3).getCellFormula());
                    assertEquals("Cases".equals(group.getKey()) ? "A1" : "B1",
                            sheet.getRow(1).getCell(0).getStringCellValue());
                    boolean hasResult = false;
                    Row header = sheet.getRow(0);
                    for (int column = 0; column < header.getLastCellNum(); column++) {
                        if ("Test Result".equals(header.getCell(column) == null ? null : header.getCell(column).getStringCellValue())) {
                            assertEquals("PASS", sheet.getRow(1).getCell(column).getStringCellValue());
                            hasResult = true;
                            break;
                        }
                    }
                    assertTrue(hasResult, "report must keep result on the matching physical row");
                }
            }
            assertArrayEquals(originalWorkbook, Files.readAllBytes(pkg.resolve("testcase/grouped.xlsx")));
        } finally {
            restoreHome(previousHome);
        }
    }

    @Test void stageSelectorOverlayMissingForOneCaseBlocksWithoutPublishing() throws Exception {
        Path home = temp.resolve("att-home-overlay-absent");
        Path pkg = home.resolve("packages/migrate_overlay_absent");
        Path output = temp.resolve("out-overlay-absent");
        writeMinimalConfig(home);
        writeOverlayAbsencePackage(pkg);
        TestSchemas.install(pkg);
        FrameworkConfig config = loadConfig(home, pkg);
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            MigrationResult result = new PackageMigrator(pkg, config, false, output).migrate();
            assertFalse(result.success(), result.toMap().toString());
            assertFalse(Files.exists(output), "An overlay that cannot preserve absent input semantics must not publish.");
            assertTrue(result.resources().stream().anyMatch(item -> item.status() == MigrationStatus.BLOCKED
                    && item.reason() != null && item.reason().contains("absent")), result.toMap().toString());
        } finally {
            restoreHome(previousHome);
        }
    }

    @Test void legacyResolvedNestedInputIsObservedAndBlocksUnsafePartialMigration() throws Exception {
        Path home = temp.resolve("att-home-dynamic-overlay");
        Path pkg = home.resolve("packages/migrate_dynamic_overlay");
        Path output = temp.resolve("out-dynamic-overlay");
        writeMinimalConfig(home);
        writeDynamicOverlayPackage(pkg);
        TestSchemas.install(home);
        TestSchemas.install(pkg);
        FrameworkConfig config = loadConfig(home, pkg);
        byte[] originalDynamicWorkbook = Files.readAllBytes(pkg.resolve("testcase/dynamic.xlsx"));
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            Path dynamicWorkbook = pkg.resolve("testcase/dynamic.xlsx");
            FrameworkConfig legacySuiteConfig = new att.config.SuiteConfigResolver(pkg, config).resolve(dynamicWorkbook);
            new att.snapshot.TestcaseSnapshotService().write(dynamicWorkbook, legacySuiteConfig,
                    new att.excel.ExcelTestSuiteLoader(legacySuiteConfig).load(dynamicWorkbook));
            att.core.RunSummary legacy = new att.core.FrameworkEngine(pkg, config).run(
                    att.core.ExecutionOptionsTestSupport.parse(new String[]{
                            "run", "--suite", "testcase/dynamic.xlsx", "--run-id", "LEGACY-DYNAMIC-OVERLAY"}));
            assertEquals(1, legacy.total());
            assertEquals(1, legacy.passed(), "Legacy Stage input must resolve the nested Case reference before execution.");
            assertEquals(att.core.ResultStatus.PASS, legacy.results().get(0).validations().get(0).status());

            MigrationResult plan = new PackageMigrator(pkg, config, true, null).migrate();
            assertFalse(plan.success(), plan.toMap().toString());
            assertTrue(plan.resources().stream().anyMatch(item -> "suite".equals(item.kind())
                    && item.status() == MigrationStatus.READY && "testcase/static.xlsx".equals(item.sourcePath())),
                    "The unrelated static suite remains eligible in the partial migration plan.");

            MigrationResult migrated = new PackageMigrator(pkg, config, false, output).migrate();
            assertFalse(migrated.success(), migrated.toMap().toString());
            MigrationResourceReport blocked = migrated.resources().stream()
                    .filter(item -> "suite".equals(item.kind()) && item.status() == MigrationStatus.BLOCKED
                            && "testcase/dynamic.xlsx".equals(item.sourcePath()))
                    .findFirst().orElseThrow(() -> new AssertionError(migrated.toMap().toString()));
            assertEquals("dynamic.default.dynamicCase", blocked.details().get("caseId"));
            assertEquals(Integer.valueOf(2), blocked.details().get("row"));
            assertEquals("payload", blocked.details().get("inputKey"));
            assertTrue(blocked.reason().contains("cannot be proven equivalent"), blocked.reason());
            assertFalse(blocked.toMap().toString().contains("SYNTHETIC-RESOLVED-INPUT"),
                    "Planning diagnostics must not disclose input values.");
            assertFalse(blocked.toMap().toString().contains("CASE.baseValue"),
                    "Planning diagnostics must not echo authored dynamic expressions.");
            assertTrue(migrated.resources().stream().anyMatch(item -> "package".equals(item.kind())
                    && item.status() == MigrationStatus.BLOCKED
                    && item.reason().contains("Refusing partial output")), migrated.toMap().toString());
            assertFalse(Files.exists(output),
                    "Do not publish a partial Package when retaining a blocked dynamic Legacy suite would bypass complete Package validation.");
            assertArrayEquals(originalDynamicWorkbook, Files.readAllBytes(pkg.resolve("testcase/dynamic.xlsx")),
                    "Planning and blocked migration must leave the source workbook unchanged.");
        } finally {
            restoreHome(previousHome);
        }
    }

    @Test void rawCaseReferenceStillBlocksWhenStaticStageValueOverridesTheSameKey() throws Exception {
        Path home = temp.resolve("att-home-case-map-override");
        Path pkg = home.resolve("packages/migrate_case_map_override");
        Path output = temp.resolve("out-case-map-override");
        writeMinimalConfig(home);
        writeCaseReferenceOverridePackage(pkg);
        TestSchemas.install(home);
        TestSchemas.install(pkg);
        FrameworkConfig config = loadConfig(home, pkg);
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            Path workbook = pkg.resolve("testcase/override.xlsx");
            FrameworkConfig suiteConfig = new att.config.SuiteConfigResolver(pkg, config).resolve(workbook);
            new att.snapshot.TestcaseSnapshotService().write(workbook, suiteConfig,
                    new att.excel.ExcelTestSuiteLoader(suiteConfig).load(workbook));
            att.core.RunSummary legacy = new att.core.FrameworkEngine(pkg, config).run(
                    att.core.ExecutionOptionsTestSupport.parse(new String[]{
                            "run", "--suite", "testcase/override.xlsx", "--run-id", "LEGACY-CASE-MAP-OVERRIDE"}));
            assertEquals(1, legacy.passed(),
                    "Legacy resolves the Case map before the static Stage value takes precedence for the same key.");

            MigrationResult migrated = new PackageMigrator(pkg, config, false, output).migrate();
            assertFalse(migrated.success(), migrated.toMap().toString());
            MigrationResourceReport blocked = migrated.resources().stream()
                    .filter(item -> "suite".equals(item.kind()) && item.status() == MigrationStatus.BLOCKED
                            && "testcase/override.xlsx".equals(item.sourcePath()))
                    .findFirst().orElseThrow(() -> new AssertionError(migrated.toMap().toString()));
            assertEquals("override.default.OVR1", blocked.details().get("caseId"));
            assertEquals(Integer.valueOf(2), blocked.details().get("row"));
            assertEquals("payload", blocked.details().get("inputKey"));
            assertFalse(blocked.toMap().toString().contains("SYNTHETIC-CASE-RAW"),
                    "Migration diagnostics must not log raw Case input values.");
            assertFalse(Files.exists(output), "The unresolved Case map must block publication.");
        } finally {
            restoreHome(previousHome);
        }
    }

    @Test void dryRunBlocksNumericCaseIdWithoutWritingOutput() throws Exception {
        Path home = temp.resolve("att-home-numeric-id");
        Path pkg = home.resolve("packages/migrate_numeric_id");
        Path output = temp.resolve("out-numeric-id");
        writeMinimalConfig(home);
        writeNumericCaseIdPackage(pkg);
        TestSchemas.install(pkg);
        FrameworkConfig config = loadConfig(home, pkg);
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            MigrationResult dry = new PackageMigrator(pkg, config, true, null).migrate();
            assertFalse(dry.success(), dry.toMap().toString());
            assertTrue(dry.resources().stream().anyMatch(item ->
                    item.status() == MigrationStatus.BLOCKED
                            && item.reason() != null
                            && item.reason().contains("literal string cell")
                            && item.reason().contains("sheet 'Cases'")
                            && item.reason().contains("row 2")
                            && item.reason().contains("column 1")), dry.toMap().toString());
            assertFalse(Files.exists(output), "Dry-run must never publish --output");
            MigrationResult write = new PackageMigrator(pkg, config, false, output).migrate();
            assertFalse(write.success(), write.toMap().toString());
            assertFalse(Files.exists(output), "Blocked numeric Case ID must not publish --output");
        } finally {
            restoreHome(previousHome);
        }
    }

    @Test void dryRunBlocksFormulaResultHeaderForSourceWorkbook() throws Exception {
        Path home = temp.resolve("att-home-formula-report");
        Path pkg = home.resolve("packages/migrate_formula_report");
        Path output = temp.resolve("out-formula-report");
        writeMinimalConfig(home);
        writeFormulaResultHeaderPackage(pkg);
        TestSchemas.install(pkg);
        FrameworkConfig config = loadConfig(home, pkg);
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            MigrationResult dry = new PackageMigrator(pkg, config, true, null).migrate();
            assertFalse(dry.success(), dry.toMap().toString());
            assertTrue(dry.resources().stream().anyMatch(item ->
                    item.status() == MigrationStatus.BLOCKED
                            && item.reason() != null
                            && item.reason().contains("formula")
                            && item.reason().contains("Test Result")
                            && item.reason().contains("sheet 'Cases'")), dry.toMap().toString());
            assertFalse(Files.exists(output), "Dry-run must never publish --output");
        } finally {
            restoreHome(previousHome);
        }
    }

    @Test void stageOnlyDataColumnOverlappingReportHeaderIsBlocked() throws Exception {
        Path home = temp.resolve("att-home-stage-overlap");
        Path pkg = home.resolve("packages/migrate_stage_overlap");
        Path output = temp.resolve("out-stage-overlap");
        writeMinimalConfig(home);
        writeStageOnlyReportOverlapPackage(pkg);
        TestSchemas.install(pkg);
        FrameworkConfig config = loadConfig(home, pkg);
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            MigrationResult dry = new PackageMigrator(pkg, config, true, null).migrate();
            assertFalse(dry.success(), dry.toMap().toString());
            assertTrue(dry.resources().stream().anyMatch(item ->
                    item.status() == MigrationStatus.BLOCKED
                            && item.reason() != null
                            && item.reason().contains("Amount")
                            && item.reason().contains("sheet 'Cases'")
                            && item.reason().contains("overwrite")), dry.toMap().toString());
            assertFalse(Files.exists(output), "Dry-run must never publish --output");
            MigrationResult write = new PackageMigrator(pkg, config, false, output).migrate();
            assertFalse(write.success(), write.toMap().toString());
            assertFalse(Files.exists(output), "Stage/report header overlap must not publish --output");
        } finally {
            restoreHome(previousHome);
        }
    }

    @Test void stageOnlyDataColumnsMigrateIntoNativeDefinition() throws Exception {
        Path home = temp.resolve("att-home-stage-columns");
        Path pkg = home.resolve("packages/migrate_stage_columns");
        Path output = temp.resolve("out-stage-columns");
        writeMinimalConfig(home);
        writeStageOnlyDataColumnsPackage(pkg);
        TestSchemas.install(pkg);
        FrameworkConfig config = loadConfig(home, pkg);
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            MigrationResult dry = new PackageMigrator(pkg, config, true, null).migrate();
            assertTrue(dry.success(), dry.toMap().toString());
            assertTrue(dry.resources().stream().anyMatch(item ->
                    "package-validation".equals(item.kind())
                            && item.reason() != null
                            && item.reason().contains("disposable dry-run staging")), dry.toMap().toString());
            MigrationResult write = new PackageMigrator(pkg, config, false, output).migrate();
            assertTrue(write.success(), write.toMap().toString());
            String definition = readUtf8(output.resolve("testcase/stageCols/testcase.yaml"));
            assertTrue(definition.contains("amount=Amount"), definition);
            assertTrue(definition.contains("template: sourceWorkbook"), definition);
            assertTrue(Files.isRegularFile(output.resolve("flows/A/flow.yaml")));
        } finally {
            restoreHome(previousHome);
        }
    }

    @Test void destinationCollisionIsBlockedBeforeWrite() throws Exception {
        Path home = temp.resolve("att-home-collide");
        Path pkg = home.resolve("packages/migrate_collide");
        Path output = temp.resolve("out-collide");
        writeMinimalConfig(home);
        writeCollisionPackage(pkg);
        TestSchemas.install(pkg);
        FrameworkConfig config = loadConfig(home, pkg);
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            MigrationResult dry = new PackageMigrator(pkg, config, true, null).migrate();
            assertFalse(dry.success(), dry.toMap().toString());
            assertTrue(dry.resources().stream().anyMatch(item ->
                    item.status() == MigrationStatus.BLOCKED && item.reason() != null
                            && item.reason().toLowerCase(java.util.Locale.ROOT).contains("collid")), dry.toMap().toString());
            MigrationResult write = new PackageMigrator(pkg, config, false, output).migrate();
            assertFalse(write.success());
            assertFalse(Files.exists(output), "Collision must refuse writing the output Package");
        } finally {
            restoreHome(previousHome);
        }
    }

    @Test void sharedTemplateAcrossTwoWorkbooksMigratesOnce() throws Exception {
        Path home = temp.resolve("att-home-shared-template");
        Path pkg = home.resolve("packages/migrate_shared");
        Path output = temp.resolve("out-shared");
        writeMinimalConfig(home);
        writeSharedTemplatePackage(pkg);
        TestSchemas.install(pkg);
        FrameworkConfig config = loadConfig(home, pkg);
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            MigrationResult dry = new PackageMigrator(pkg, config, true, null).migrate();
            assertTrue(dry.success(), dry.toMap().toString());
            MigrationResult write = new PackageMigrator(pkg, config, false, output).migrate();
            assertTrue(write.success(), write.toMap().toString());
            assertTrue(Files.isRegularFile(output.resolve("flows/SHARED/flow.yaml")));
            assertTrue(Files.isRegularFile(output.resolve("testcase/suiteOne/testcase.yaml")));
            assertTrue(Files.isRegularFile(output.resolve("testcase/suiteTwo/testcase.yaml")));
            long sharedFlowCount = java.nio.file.Files.walk(output.resolve("flows"))
                    .filter(path -> path.endsWith("SHARED/flow.yaml")).count();
            assertEquals(1L, sharedFlowCount);
        } finally {
            restoreHome(previousHome);
        }
    }

    @Test void nestedFlowLegacyInputReferenceIsBlocked() throws Exception {
        Path home = temp.resolve("att-home-nested-legacy");
        Path pkg = home.resolve("packages/migrate_nested_legacy");
        writeMinimalConfig(home);
        writeNestedLegacyInputPackage(pkg);
        TestSchemas.install(pkg);
        FrameworkConfig config = loadConfig(home, pkg);
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            MigrationResult dry = new PackageMigrator(pkg, config, true, null).migrate();
            assertFalse(dry.success(), dry.toMap().toString());
            assertTrue(dry.resources().stream().anyMatch(item ->
                    item.status() == MigrationStatus.BLOCKED && item.reason() != null
                            && item.reason().contains("EXEC.INPUT.name")), dry.toMap().toString());
        } finally {
            restoreHome(previousHome);
        }
    }

    @Test void customReportOverrideBlockedWhenNativeDefinitionExists() throws Exception {
        Path home = temp.resolve("att-home-report-native");
        Path pkg = home.resolve("packages/migrate_report_native");
        writeMinimalConfig(home);
        writeGoldenPackage(pkg);
        Files.createDirectories(pkg.resolve("testcase/existing"));
        writeUtf8(pkg.resolve("testcase/existing/testcase.yaml"),
                "schemaVersion: att-testcase/v1\nid: existing.native\nflow: common.compose.v1\n"
                        + "inputs: {value: 1}\n");
        writeUtf8(pkg.resolve("testcase/quick_start.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: quickStart\nexcel:\n  sheet: QuickStart\n  headerRows: 2\n"
                        + "  caseId: Case ID\n  tags: Tags\n"
                        + "  dataColumns: name=Name, amount=Amount, expected=Expected\n"
                        + "stages:\n  - key: main\n    template: Template\n    required: true\n    onFailure: stop\n    runWhen: normal\n"
                        + "report:\n  columns:\n    result: 測試結果\n");
        TestSchemas.install(pkg);
        FrameworkConfig config = loadConfig(home, pkg);
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            MigrationResult dry = new PackageMigrator(pkg, config, true, null).migrate();
            assertFalse(dry.success(), dry.toMap().toString());
            assertTrue(dry.resources().stream().anyMatch(item ->
                    item.status() == MigrationStatus.BLOCKED && item.reason() != null
                            && item.reason().contains("retained consumers")), dry.toMap().toString());
        } finally {
            restoreHome(previousHome);
        }
    }

    @Test void blockedSuiteReportMappingDoesNotLeakIntoEligiblePlan() throws Exception {
        Path home = temp.resolve("att-home-report-leak");
        Path pkg = home.resolve("packages/migrate_report_leak");
        writeMinimalConfig(home);
        writeReportLeakPackage(pkg);
        TestSchemas.install(pkg);
        FrameworkConfig config = loadConfig(home, pkg);
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            MigrationResult dry = new PackageMigrator(pkg, config, true, null).migrate();
            assertFalse(dry.success(), dry.toMap().toString());
            assertTrue(dry.resources().stream().anyMatch(item ->
                    item.status() == MigrationStatus.BLOCKED && item.reason() != null
                            && item.reason().contains("exactly one Stage")), dry.toMap().toString());
            assertFalse(dry.resources().stream().anyMatch(item ->
                    item.reason() != null && item.reason().contains("Conflicting Legacy report column")),
                    dry.toMap().toString());
            assertTrue(dry.resources().stream().anyMatch(item ->
                    item.status() == MigrationStatus.BLOCKED && item.reason() != null
                            && item.reason().contains("retained consumers")), dry.toMap().toString());
        } finally {
            restoreHome(previousHome);
        }
    }

    @Test void loadTargetKeepsTemplateAndDoesNotMisparseInlineMaps() throws Exception {
        Path home = temp.resolve("att-home-load");
        Path pkg = home.resolve("packages/migrate_load");
        Path output = temp.resolve("out-load");
        writeMinimalConfig(home);
        writeGoldenPackage(pkg);
        Files.createDirectories(pkg.resolve("load"));
        writeUtf8(pkg.resolve("load/scenario.yaml"),
                "schemaVersion: att-load/v1.6\nworkloads:\n"
                        + "- id: w1\n  target: {type: template, id: QUICK_START}\n"
                        + "  load: {users: 1, duration: 20ms}\n");
        TestSchemas.install(pkg);
        FrameworkConfig config = loadConfig(home, pkg);
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            MigrationResult result = new PackageMigrator(pkg, config, false, output).migrate();
            assertTrue(result.success(), result.toMap().toString());
            assertTrue(Files.isRegularFile(output.resolve("templates/QUICK_START/template.yaml")));
            assertTrue(result.resources().stream().anyMatch(item ->
                    item.status() == MigrationStatus.OUT_OF_SCOPE && item.reason() != null
                            && item.reason().contains("LOAD")), result.toMap().toString());
        } finally {
            restoreHome(previousHome);
        }
    }

    @Test void pairedOfflineExecutionWritesSourceWorkbookReport() throws Exception {
        Path home = temp.resolve("att-home-e2e");
        Path pkg = home.resolve("packages/migrate_e2e");
        Path output = temp.resolve("out-e2e");
        writeMinimalConfig(home);
        writeGoldenPackage(pkg);
        TestSchemas.install(pkg);
        FrameworkConfig config = loadConfig(home, pkg);
        byte[] originalWorkbook = Files.readAllBytes(pkg.resolve("testcase/quick_start.xlsx"));
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            MigrationResult migrated = new PackageMigrator(pkg, config, false, output).migrate();
            assertTrue(migrated.success(), migrated.toMap().toString());

            String flow = readUtf8(output.resolve("flows/QUICK_START/flow.yaml"));
            assertTrue(flow.indexOf("nested:") < flow.indexOf("capture:"), flow);
            assertTrue(flow.indexOf("capture:") < flow.indexOf("verify:"), flow);
            assertTrue(flow.contains("use: common.compose.v1"), flow);

            FrameworkConfig suite = new att.config.SuiteConfigResolver(pkg, config)
                    .resolve(pkg.resolve("testcase/quick_start.xlsx"));
            new att.snapshot.TestcaseSnapshotService().write(pkg.resolve("testcase/quick_start.xlsx"), suite,
                    new att.excel.ExcelTestSuiteLoader(suite).load(pkg.resolve("testcase/quick_start.xlsx")));

            att.core.RunSummary legacy = new att.core.FrameworkEngine(pkg, config).run(
                    att.core.ExecutionOptionsTestSupport.parse(new String[]{
                            "run", "--suite", "testcase/quick_start.xlsx", "--run-id", "LEGACY-MIGRATE-E2E"}));
            assertEquals(2, legacy.passed() + legacy.failed());
            assertEquals(1, legacy.passed());
            assertEquals(1, legacy.failed());

            FrameworkConfig outputConfig = loadConfig(home, output);
            assertEquals("Test Result", outputConfig.report().columns().get("result"));
            assertEquals("Duration(ms)", outputConfig.report().columns().get("durationMs"));
            att.testcase.TestCaseDefinitionResolver resolver = new TestCaseDefinitionResolver(
                    SchemaFiles.resolveVersion(output, "att-testcase/v1"));
            att.testcase.TestCaseResolutionResult resolution = resolver.resolve(
                    output.resolve("testcase/quickStart/testcase.yaml"), "migrate_e2e", output,
                    outputConfig.templatesRoot(), new TestCaseDefinitionResolver.Options());
            assertEquals(2, resolution.selectedCases().size());
            att.core.RunSummary nativeRun = new att.core.FrameworkEngine(output, outputConfig)
                    .runNativeCases(resolution, "NATIVE-MIGRATE-E2E", null, false, false, null);
            assertEquals(1, nativeRun.passed());
            assertEquals(1, nativeRun.failed());
            assertEquals(legacy.passed(), nativeRun.passed());
            assertEquals(legacy.failed(), nativeRun.failed());

            Path report = output.resolve("output/NATIVE-MIGRATE-E2E/workbooks/native-cases.source-workbook.xlsx");
            assertTrue(Files.isRegularFile(report), "source-workbook report must be written");
            @SuppressWarnings("unchecked")
            Map<String, Object> manifest = (Map<String, Object>) new org.yaml.snakeyaml.Yaml().load(
                    readUtf8(output.resolve("output/NATIVE-MIGRATE-E2E/run.yaml")));
            @SuppressWarnings("unchecked")
            Map<String, Object> run = (Map<String, Object>) manifest.get("run");
            @SuppressWarnings("unchecked")
            Map<String, Object> sourceReport = (Map<String, Object>) run.get("sourceWorkbookReport");
            assertEquals("written", sourceReport.get("status"),
                    "source-workbook report is required; standard XLSX fallback alone is not enough");
            assertArrayEquals(originalWorkbook, Files.readAllBytes(pkg.resolve("testcase/quick_start.xlsx")));
            assertArrayEquals(originalWorkbook, Files.readAllBytes(output.resolve("testdata/quick_start.xlsx")));
            try (java.io.InputStream input = Files.newInputStream(report);
                 org.apache.poi.xssf.usermodel.XSSFWorkbook book = new org.apache.poi.xssf.usermodel.XSSFWorkbook(input)) {
                org.apache.poi.ss.usermodel.Sheet sheet = book.getSheet("QuickStart");
                assertNotNull(sheet);
                assertEquals("A3&\"-calc\"", sheet.getRow(2).getCell(6).getCellFormula());
                assertEquals("Test Result", sheet.getRow(1).getCell(7).getStringCellValue());
                assertEquals("Duration(ms)", sheet.getRow(1).getCell(8).getStringCellValue());
                assertEquals("PASS", sheet.getRow(2).getCell(7).getStringCellValue());
                assertEquals("FAIL", sheet.getRow(3).getCell(7).getStringCellValue());
            }
        } finally {
            restoreHome(previousHome);
        }
    }

    @Test void customReportColumnHeaderIsPreservedInPackageManifest() throws Exception {
        Path home = temp.resolve("att-home-report-cols");
        Path pkg = home.resolve("packages/migrate_report_cols");
        Path output = temp.resolve("out-report-cols");
        writeMinimalConfig(home);
        writeGoldenPackage(pkg);
        writeUtf8(pkg.resolve("testcase/quick_start.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: quickStart\nexcel:\n  sheet: QuickStart\n  headerRows: 2\n"
                        + "  caseId: Case ID\n  tags: Tags\n"
                        + "  dataColumns: name=Name, amount=Amount, expected=Expected\n"
                        + "stages:\n  - key: main\n    template: Template\n    required: true\n    onFailure: stop\n    runWhen: normal\n"
                        + "report:\n  columns:\n    result: 測試結果\n    durationMs: Duration(ms)\n"
                        + "    expectedResult: Expected Result\n    actualResult: Actual Result\n");
        TestSchemas.install(pkg);
        FrameworkConfig config = loadConfig(home, pkg);
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            MigrationResult result = new PackageMigrator(pkg, config, false, output).migrate();
            assertTrue(result.success(), result.toMap().toString());
            String packageYaml = readUtf8(output.resolve("package.yaml"));
            assertTrue(packageYaml.contains("defaults:"), packageYaml);
            assertTrue(packageYaml.contains("測試結果"), packageYaml);
            FrameworkConfig outputConfig = loadConfig(home, output);
            assertEquals("測試結果", outputConfig.report().columns().get("result"));
            assertEquals("Duration(ms)", outputConfig.report().columns().get("durationMs"));
            assertEquals("Case Log", outputConfig.report().columns().get("caseLog"));
        } finally {
            restoreHome(previousHome);
        }
    }

    @Test void legacyInputNameReferenceIsBlocked() throws Exception {
        Path home = temp.resolve("att-home-input-name");
        Path pkg = home.resolve("packages/migrate_input_name");
        writeMinimalConfig(home);
        writeGoldenPackage(pkg);
        writeUtf8(pkg.resolve("templates/QUICK_START/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: QUICK_START\n"
                        + "description: Uses legacy selector name.\n"
                        + "actions:\n  show:\n    type: log\n    message: \"${EXEC.INPUT.name}\"\n");
        TestSchemas.install(pkg);
        FrameworkConfig config = loadConfig(home, pkg);
        String previousHome = System.getProperty("att.home");
        try {
            System.setProperty("att.home", home.toString());
            MigrationResult dry = new PackageMigrator(pkg, config, true, null).migrate();
            assertFalse(dry.success(), dry.toMap().toString());
            assertTrue(dry.resources().stream().anyMatch(item ->
                    item.status() == MigrationStatus.BLOCKED && item.reason() != null
                            && item.reason().contains("EXEC.INPUT.name")), dry.toMap().toString());
        } finally {
            restoreHome(previousHome);
        }
    }

    private static FrameworkConfig loadConfig(Path home, Path pkg) throws Exception {
        return new FrameworkConfigLoader().load(home.resolve("config/config.yaml"), pkg, pkg, null);
    }

    private static void writeMinimalConfig(Path home) throws Exception {
        Files.createDirectories(home.resolve("config"));
        writeUtf8(home.resolve("config/config.yaml"),
                "schemaVersion: att-config/v2.13\noutputDirectory: output\nenvironment: SIT\n"
                        + "templates: {root: templates}\ntestcase: {root: testcase}\n");
    }

    private static void writeGoldenPackage(Path pkg) throws Exception {
        Files.createDirectories(pkg.resolve("templates/QUICK_START"));
        Files.createDirectories(pkg.resolve("flows/common/compose"));
        Files.createDirectories(pkg.resolve("testcase"));
        writeUtf8(pkg.resolve("package.yaml"),
                "schemaVersion: att-package/v1\nmetadata:\n  name: Migrate Golden\n");
        writeUtf8(pkg.resolve("templates/QUICK_START/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: QUICK_START\n"
                        + "description: Offline migrate golden fixture.\n"
                        + "actions:\n  nested:\n    type: flow\n    use: common.compose.v1\n"
                        + "  capture:\n    type: assign\n    name: amount\n"
                        + "    expression: \"${EXEC.INPUT.amount}\"\n"
                        + "  verify:\n    type: assert\n"
                        + "    assert: \"#{${EXEC.VARS.amount} == ${EXEC.INPUT.expected}}\"\n"
                        + "    expected: \"${EXEC.INPUT.expected}\"\n"
                        + "    actual: \"${EXEC.VARS.amount}\"\n");
        writeUtf8(pkg.resolve("flows/common/compose/flow.yaml"),
                "schemaVersion: att-flow/v3.6\nid: common.compose.v1\nname: Compose\n"
                        + "description: Nested dependency retained by copy.\n"
                        + "actions:\n  mark:\n    type: assign\n    name: nested\n    expression: \"ok\"\n");
        writeGoldenWorkbook(pkg.resolve("testcase/quick_start.xlsx"));
        writeUtf8(pkg.resolve("testcase/quick_start.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: quickStart\nexcel:\n  sheet: QuickStart\n  headerRows: 2\n"
                        + "  caseId: Case ID\n  tags: Tags\n"
                        + "  dataColumns: name=Name, amount=Amount, expected=Expected\n"
                        + "stages:\n  - key: main\n    template: Template\n    required: true\n    onFailure: stop\n    runWhen: normal\n"
                        + "report:\n  columns:\n    result: Test Result\n    durationMs: Duration(ms)\n"
                        + "    expectedResult: Expected Result\n    actualResult: Actual Result\n    runTime: Run Time\n");
    }

    private static void writeGoldenWorkbook(Path path) throws Exception {
        Files.createDirectories(path.getParent());
        try (XSSFWorkbook workbook = new XSSFWorkbook(); OutputStream output = Files.newOutputStream(path)) {
            Sheet sheet = workbook.createSheet("QuickStart");
            Row title = sheet.createRow(0);
            title.createCell(0).setCellValue("H0");
            Row header = sheet.createRow(1);
            String[] headers = {"Case ID", "Tags", "Name", "Amount", "Expected", "Template", "Calculated"};
            for (int col = 0; col < headers.length; col++) header.createCell(col).setCellValue(headers[col]);
            Row pass = sheet.createRow(2);
            pass.createCell(0).setCellValue("QS-1");
            pass.createCell(1).setCellValue("smoke");
            pass.createCell(2).setCellValue("One");
            pass.createCell(3).setCellValue("10");
            pass.createCell(4).setCellValue("10");
            pass.createCell(5).setCellValue("QUICK_START");
            pass.createCell(6).setCellFormula("A3&\"-calc\"");
            Row fail = sheet.createRow(3);
            fail.createCell(0).setCellValue("QS-2");
            fail.createCell(1).setCellValue("smoke");
            fail.createCell(2).setCellValue("Two");
            fail.createCell(3).setCellValue("20");
            fail.createCell(4).setCellValue("99");
            fail.createCell(5).setCellValue("QUICK_START");
            fail.createCell(6).setCellFormula("A4&\"-calc\"");
            workbook.write(output);
        }
    }

    private static void writeUnicodeNestedPackage(Path pkg) throws Exception {
        Files.createDirectories(pkg.resolve("templates/DEMO/NESTED"));
        Files.createDirectories(pkg.resolve("flows/common/identity"));
        Files.createDirectories(pkg.resolve("testcase"));
        writeUtf8(pkg.resolve("package.yaml"),
                "schemaVersion: att-package/v1\nmetadata:\n  name: Migrate Unicode\n");
        writeUtf8(pkg.resolve("templates/DEMO/NESTED/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: 中文嵌套示例\n"
                        + "description: Unicode display name with nested Flow.\n"
                        + "actions:\n  nested:\n    type: flow\n    use: common.identity.v1\n"
                        + "  done:\n    type: log\n    message: \"case=${EXEC.ID}\"\n");
        writeUtf8(pkg.resolve("flows/common/identity/flow.yaml"),
                "schemaVersion: att-flow/v3.6\nid: common.identity.v1\nname: Identity\n"
                        + "description: Nested dependency.\n"
                        + "actions:\n  echo:\n    type: assign\n    name: identity\n    expression: \"${EXEC.ID}\"\n");
        writeWorkbook(pkg.resolve("testcase/nested.xlsx"), "Cases",
                new String[]{"ID", "Tags", "Template"},
                new String[][]{{"N1", "nested", "中文嵌套示例"}}, 1);
        writeUtf8(pkg.resolve("testcase/nested.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: nested\nexcel:\n  sheet: Cases\n  headerRows: 1\n"
                        + "  caseId: ID\n  tags: Tags\n"
                        + "stages:\n  - key: main\n    template: Template\n    required: true\n");
    }

    private static void writeSharedTemplatePackage(Path pkg) throws Exception {
        Files.createDirectories(pkg.resolve("templates/SHARED"));
        Files.createDirectories(pkg.resolve("testcase"));
        writeUtf8(pkg.resolve("package.yaml"),
                "schemaVersion: att-package/v1\nmetadata:\n  name: Migrate Shared Template\n");
        writeUtf8(pkg.resolve("templates/SHARED/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: SHARED\ndescription: Shared by two suites.\n"
                        + "actions:\n  show:\n    type: log\n    message: \"ok\"\n");
        writeWorkbook(pkg.resolve("testcase/one.xlsx"), "Cases",
                new String[]{"ID", "Tags", "Template"},
                new String[][]{{"A1", "a", "SHARED"}}, 1);
        writeUtf8(pkg.resolve("testcase/one.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: suiteOne\nexcel:\n  sheet: Cases\n  headerRows: 1\n"
                        + "  caseId: ID\n  tags: Tags\n"
                        + "stages:\n  - key: main\n    template: Template\n    required: true\n");
        writeWorkbook(pkg.resolve("testcase/two.xlsx"), "Cases",
                new String[]{"ID", "Tags", "Template"},
                new String[][]{{"B1", "b", "SHARED"}}, 1);
        writeUtf8(pkg.resolve("testcase/two.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: suiteTwo\nexcel:\n  sheet: Cases\n  headerRows: 1\n"
                        + "  caseId: ID\n  tags: Tags\n"
                        + "stages:\n  - key: main\n    template: Template\n    required: true\n");
    }

    private static void writeNestedLegacyInputPackage(Path pkg) throws Exception {
        Files.createDirectories(pkg.resolve("templates/OUTER"));
        Files.createDirectories(pkg.resolve("flows/common/legacy_name"));
        Files.createDirectories(pkg.resolve("testcase"));
        writeUtf8(pkg.resolve("package.yaml"),
                "schemaVersion: att-package/v1\nmetadata:\n  name: Nested Legacy Input\n");
        writeUtf8(pkg.resolve("templates/OUTER/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: OUTER\ndescription: Calls nested Flow.\n"
                        + "actions:\n  nested:\n    type: flow\n    use: common.legacy_name.v1\n");
        writeUtf8(pkg.resolve("flows/common/legacy_name/flow.yaml"),
                "schemaVersion: att-flow/v3.6\nid: common.legacy_name.v1\nname: LegacyName\n"
                        + "description: Uses selector name.\n"
                        + "actions:\n  show:\n    type: log\n    message: \"${EXEC.INPUT['name']}\"\n");
        writeWorkbook(pkg.resolve("testcase/outer.xlsx"), "Cases",
                new String[]{"ID", "Tags", "Template"},
                new String[][]{{"O1", "o", "OUTER"}}, 1);
        writeUtf8(pkg.resolve("testcase/outer.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: outer\nexcel:\n  sheet: Cases\n  headerRows: 1\n"
                        + "  caseId: ID\n  tags: Tags\n"
                        + "stages:\n  - key: main\n    template: Template\n    required: true\n");
    }

    private static void writeReportLeakPackage(Path pkg) throws Exception {
        Files.createDirectories(pkg.resolve("templates/A"));
        Files.createDirectories(pkg.resolve("templates/B"));
        Files.createDirectories(pkg.resolve("testcase"));
        writeUtf8(pkg.resolve("package.yaml"),
                "schemaVersion: att-package/v1\nmetadata:\n  name: Report Leak\n");
        writeUtf8(pkg.resolve("templates/A/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: A\ndescription: A\nactions:\n  log:\n    type: log\n    message: a\n");
        writeUtf8(pkg.resolve("templates/B/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: B\ndescription: B\nactions:\n  log:\n    type: log\n    message: b\n");
        writeWorkbook(pkg.resolve("testcase/ok.xlsx"), "Cases",
                new String[]{"ID", "Tags", "Template"},
                new String[][]{{"OK1", "ok", "A"}}, 1);
        writeUtf8(pkg.resolve("testcase/ok.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: okSuite\nexcel:\n  sheet: Cases\n  headerRows: 1\n"
                        + "  caseId: ID\n  tags: Tags\n"
                        + "stages:\n  - key: main\n    template: Template\n    required: true\n"
                        + "report:\n  columns:\n    result: 測試結果\n");
        writeWorkbook(pkg.resolve("testcase/blocked.xlsx"), "Cases",
                new String[]{"ID", "Tags", "Stage1", "Stage2"},
                new String[][]{{"B1", "bad", "A", "B"}}, 1);
        writeUtf8(pkg.resolve("testcase/blocked.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: blockedSuite\nexcel:\n  sheet: Cases\n  headerRows: 1\n"
                        + "  caseId: ID\n  tags: Tags\n"
                        + "stages:\n  - key: one\n    template: Stage1\n    required: true\n"
                        + "  - key: two\n    template: Stage2\n    required: true\n"
                        + "report:\n  columns:\n    result: Other Result\n");
    }

    private static long countFilesNamed(Path root, String name) throws Exception {
        if (!Files.exists(root)) return 0L;
        try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
            return walk.filter(path -> name.equals(path.getFileName().toString())).count();
        }
    }

    private static void writeCollisionPackage(Path pkg) throws Exception {
        Files.createDirectories(pkg.resolve("templates/A"));
        Files.createDirectories(pkg.resolve("testdata"));
        Files.createDirectories(pkg.resolve("testcase"));
        writeUtf8(pkg.resolve("package.yaml"),
                "schemaVersion: att-package/v1\nmetadata:\n  name: Migrate Collision\n");
        writeUtf8(pkg.resolve("templates/A/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: A\ndescription: A\nactions:\n  log:\n    type: log\n    message: a\n");
        writeWorkbook(pkg.resolve("testdata/collide.xlsx"), "Keep",
                new String[]{"ID"}, new String[][]{{"K1"}}, 1);
        writeWorkbook(pkg.resolve("testcase/collide.xlsx"), "Cases",
                new String[]{"ID", "Tags", "Template"},
                new String[][]{{"C1", "c", "A"}}, 1);
        writeUtf8(pkg.resolve("testcase/collide.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: collide\nexcel:\n  sheet: Cases\n  headerRows: 1\n"
                        + "  caseId: ID\n  tags: Tags\n"
                        + "stages:\n  - key: main\n    template: Template\n    required: true\n");
    }

    private static void writeStageOnlyReportOverlapPackage(Path pkg) throws Exception {
        Files.createDirectories(pkg.resolve("templates/A"));
        Files.createDirectories(pkg.resolve("testcase"));
        writeUtf8(pkg.resolve("package.yaml"),
                "schemaVersion: att-package/v1\nmetadata:\n  name: Stage Report Overlap\n");
        writeUtf8(pkg.resolve("templates/A/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: A\ndescription: A\nactions:\n  log:\n    type: log\n    message: a\n");
        writeWorkbook(pkg.resolve("testcase/stage_overlap.xlsx"), "Cases",
                new String[]{"ID", "Tags", "Template", "Amount"},
                new String[][]{{"S1", "s", "A", "10"}}, 1);
        writeUtf8(pkg.resolve("testcase/stage_overlap.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: stageOverlap\nexcel:\n  sheet: Cases\n  headerRows: 1\n"
                        + "  caseId: ID\n  tags: Tags\n"
                        + "stages:\n  - key: main\n    template: Template\n    required: true\n"
                        + "    dataColumns: amount=Amount\n"
                        + "report:\n  columns:\n    result: Amount\n");
    }

    private static void writeStageOnlyDataColumnsPackage(Path pkg) throws Exception {
        Files.createDirectories(pkg.resolve("templates/A"));
        Files.createDirectories(pkg.resolve("testcase"));
        writeUtf8(pkg.resolve("package.yaml"),
                "schemaVersion: att-package/v1\nmetadata:\n  name: Stage Data Columns\n");
        writeUtf8(pkg.resolve("templates/A/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: A\ndescription: A\n"
                        + "actions:\n  show:\n    type: log\n    message: \"amount=${EXEC.INPUT.amount}\"\n");
        writeWorkbook(pkg.resolve("testcase/stage_cols.xlsx"), "Cases",
                new String[]{"ID", "Tags", "Template", "Amount"},
                new String[][]{{"S1", "s", "A", "42"}}, 1);
        writeUtf8(pkg.resolve("testcase/stage_cols.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: stageCols\nexcel:\n  sheet: Cases\n  headerRows: 1\n"
                        + "  caseId: ID\n  tags: Tags\n"
                        + "stages:\n  - key: main\n    template: Template\n    required: true\n"
                        + "    dataColumns: amount=Amount\n"
                        + "report:\n  columns:\n    result: Test Result\n");
    }

    private static void writeNumericCaseIdPackage(Path pkg) throws Exception {
        Files.createDirectories(pkg.resolve("templates/A"));
        Files.createDirectories(pkg.resolve("testcase"));
        writeUtf8(pkg.resolve("package.yaml"),
                "schemaVersion: att-package/v1\nmetadata:\n  name: Numeric Case ID\n");
        writeUtf8(pkg.resolve("templates/A/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: A\ndescription: A\nactions:\n  log:\n    type: log\n    message: a\n");
        try (XSSFWorkbook workbook = new XSSFWorkbook();
             OutputStream output = Files.newOutputStream(pkg.resolve("testcase/numeric.xlsx"))) {
            Sheet sheet = workbook.createSheet("Cases");
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue("ID");
            header.createCell(1).setCellValue("Tags");
            header.createCell(2).setCellValue("Template");
            Row row = sheet.createRow(1);
            row.createCell(0).setCellValue(123); // numeric cell: Legacy displays "123", Native requires STRING
            row.createCell(1).setCellValue("n");
            row.createCell(2).setCellValue("A");
            workbook.write(output);
        }
        writeUtf8(pkg.resolve("testcase/numeric.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: numericId\nexcel:\n  sheet: Cases\n  headerRows: 1\n"
                        + "  caseId: ID\n  tags: Tags\n"
                        + "stages:\n  - key: main\n    template: Template\n    required: true\n");
    }

    private static void writeFormulaResultHeaderPackage(Path pkg) throws Exception {
        Files.createDirectories(pkg.resolve("templates/A"));
        Files.createDirectories(pkg.resolve("testcase"));
        writeUtf8(pkg.resolve("package.yaml"),
                "schemaVersion: att-package/v1\nmetadata:\n  name: Formula Report Header\n");
        writeUtf8(pkg.resolve("templates/A/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: A\ndescription: A\nactions:\n  log:\n    type: log\n    message: a\n");
        try (XSSFWorkbook workbook = new XSSFWorkbook();
             OutputStream output = Files.newOutputStream(pkg.resolve("testcase/formula_report.xlsx"))) {
            Sheet sheet = workbook.createSheet("Cases");
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue("ID");
            header.createCell(1).setCellValue("Tags");
            header.createCell(2).setCellValue("Template");
            header.createCell(3).setCellValue("Test Result");
            Row row = sheet.createRow(1);
            row.createCell(0).setCellValue("F1");
            row.createCell(1).setCellValue("f");
            row.createCell(2).setCellValue("A");
            row.createCell(3).setCellFormula("A2");
            workbook.write(output);
        }
        writeUtf8(pkg.resolve("testcase/formula_report.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: formulaReport\nexcel:\n  sheet: Cases\n  headerRows: 1\n"
                        + "  caseId: ID\n  tags: Tags\n"
                        + "stages:\n  - key: main\n    template: Template\n    required: true\n"
                        + "report:\n  columns:\n    result: Test Result\n");
    }

    private static void writeMultiSheetPackage(Path pkg) throws Exception {
        Files.createDirectories(pkg.resolve("templates/A"));
        Files.createDirectories(pkg.resolve("testcase"));
        writeUtf8(pkg.resolve("package.yaml"),
                "schemaVersion: att-package/v1\nmetadata:\n  name: Migrate MultiSheet\n");
        writeUtf8(pkg.resolve("templates/A/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: A\ndescription: A\nactions:\n  log:\n    type: log\n    message: a\n");
        try (XSSFWorkbook workbook = new XSSFWorkbook(); OutputStream output = Files.newOutputStream(pkg.resolve("testcase/multi_sheet.xlsx"))) {
            for (String sheetName : new String[]{"Cases", "Extra"}) {
                Sheet sheet = workbook.createSheet(sheetName);
                Row header = sheet.createRow(0);
                header.createCell(0).setCellValue("ID");
                header.createCell(1).setCellValue("Tags");
                header.createCell(2).setCellValue("Template");
                Row row = sheet.createRow(1);
                row.createCell(0).setCellValue(sheetName + "1");
                row.createCell(1).setCellValue("t");
                row.createCell(2).setCellValue("A");
            }
            workbook.write(output);
        }
        writeUtf8(pkg.resolve("testcase/multi_sheet.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: multiSheet\nexcel:\n  sheet: one=Cases, two=Extra\n  headerRows: 1\n"
                        + "  caseId: ID\n  tags: Tags\n"
                        + "stages:\n  - key: main\n    template: Template\n    required: true\n");
    }

    private static void writeDynamicOverlayPackage(Path pkg) throws Exception {
        Files.createDirectories(pkg.resolve("templates/A"));
        Files.createDirectories(pkg.resolve("testcase"));
        writeUtf8(pkg.resolve("package.yaml"),
                "schemaVersion: att-package/v1\nmetadata:\n  name: Dynamic Overlay Fixture\n");
        writeUtf8(pkg.resolve("templates/A/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: A\ndescription: Dynamic input parity fixture\n"
                        + "actions:\n  verifyResolvedInput:\n    type: assert\n"
                        + "    assert: \"${EXEC.INPUT.payload.result} == 'SYNTHETIC-RESOLVED-INPUT'\"\n");
        writeDynamicOverlayWorkbook(pkg.resolve("testcase/dynamic.xlsx"), "dynamicCase",
                "name: A\npayload:\n  result: \"${CASE.baseValue}\"\n", true);
        writeUtf8(pkg.resolve("testcase/dynamic.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: dynamic\nexcel:\n  sheet: Cases\n  headerRows: 1\n"
                        + "  caseId: ID\n  tags: Tags\n  dataColumns: baseValue=Base Value\n"
                        + "stages:\n  - key: main\n    template: Template\n    required: true\n");
        writeDynamicOverlayWorkbook(pkg.resolve("testcase/static.xlsx"), "staticCase",
                "name: A\npayload:\n  result: SYNTHETIC-RESOLVED-INPUT\n", false);
        writeUtf8(pkg.resolve("testcase/static.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: static\nexcel:\n  sheet: Cases\n  headerRows: 1\n"
                        + "  caseId: ID\n  tags: Tags\n"
                        + "stages:\n  - key: main\n    template: Template\n    required: true\n");
    }

    private static void writeCaseReferenceOverridePackage(Path pkg) throws Exception {
        Files.createDirectories(pkg.resolve("templates/A"));
        Files.createDirectories(pkg.resolve("testcase"));
        writeUtf8(pkg.resolve("package.yaml"),
                "schemaVersion: att-package/v1\nmetadata:\n  name: Case Map Override Fixture\n");
        writeUtf8(pkg.resolve("templates/A/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: A\ndescription: Case map override fixture\n"
                        + "actions:\n  verifyStageOverride:\n    type: assert\n"
                        + "    assert: \"${EXEC.INPUT.payload} == 'SYNTHETIC-STAGE-OVERRIDE'\"\n");
        try (XSSFWorkbook workbook = new XSSFWorkbook();
             OutputStream output = Files.newOutputStream(pkg.resolve("testcase/override.xlsx"))) {
            Sheet sheet = workbook.createSheet("Cases");
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue("ID");
            header.createCell(1).setCellValue("Tags");
            header.createCell(2).setCellValue("Template");
            header.createCell(3).setCellValue("Password");
            header.createCell(4).setCellValue("Payload");
            Row row = sheet.createRow(1);
            row.createCell(0).setCellValue("OVR1");
            row.createCell(1).setCellValue("synthetic");
            row.createCell(2).setCellValue("name: A\npayload: SYNTHETIC-STAGE-OVERRIDE");
            row.createCell(3).setCellValue("SYNTHETIC-CASE-RAW");
            row.createCell(4).setCellValue("${CASE.password}");
            workbook.write(output);
        }
        writeUtf8(pkg.resolve("testcase/override.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: override\nexcel:\n  sheet: Cases\n  headerRows: 1\n"
                        + "  caseId: ID\n  tags: Tags\n"
                        + "  dataColumns: password=Password, payload=Payload\n"
                        + "stages:\n  - key: main\n    template: Template\n    required: true\n");
    }

    private static void writeDynamicOverlayWorkbook(Path path, String caseId, String selector,
                                                    boolean includeBaseValue) throws Exception {
        try (XSSFWorkbook workbook = new XSSFWorkbook(); OutputStream output = Files.newOutputStream(path)) {
            Sheet sheet = workbook.createSheet("Cases");
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue("ID");
            header.createCell(1).setCellValue("Tags");
            header.createCell(2).setCellValue("Template");
            if (includeBaseValue) header.createCell(3).setCellValue("Base Value");
            Row row = sheet.createRow(1);
            row.createCell(0).setCellValue(caseId);
            row.createCell(1).setCellValue("synthetic");
            row.createCell(2).setCellValue(selector);
            if (includeBaseValue) row.createCell(3).setCellValue("SYNTHETIC-RESOLVED-INPUT");
            workbook.write(output);
        }
    }

    private static void writeMultiSheetOverlayPackage(Path pkg) throws Exception {
        Files.createDirectories(pkg.resolve("templates/A"));
        Files.createDirectories(pkg.resolve("templates/B"));
        Files.createDirectories(pkg.resolve("testcase"));
        writeUtf8(pkg.resolve("package.yaml"),
                "schemaVersion: att-package/v1\nmetadata:\n  name: Multi Sheet Overlay Fixture\n");
        writeUtf8(pkg.resolve("templates/A/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: A\ndescription: First group fixture\n"
                        + "actions:\n  before: {type: log, message: before}\n"
                        + "  show: {type: log, message: \"${EXEC.INPUT.amount}\"}\n"
                        + "  after: {type: log, message: after}\n");
        writeUtf8(pkg.resolve("templates/B/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: B\ndescription: Second group fixture\n"
                        + "actions:\n  before: {type: log, message: before}\n"
                        + "  show: {type: log, message: \"${EXEC.INPUT.amount}\"}\n"
                        + "  after: {type: log, message: after}\n");
        try (XSSFWorkbook workbook = new XSSFWorkbook();
             OutputStream output = Files.newOutputStream(pkg.resolve("testcase/grouped.xlsx"))) {
            Sheet cases = workbook.createSheet("Cases");
            Sheet extra = workbook.createSheet("Extra");
            writeOverlaySheet(cases, "A1", "one", 101, "name: A\namount: 7\npayload: {flag: true}\nnullable: null\nnote: \"two: # tag\"\nExpectedCtStus: PASS\ncinNo: 5678\nExpectedResult: {code: 0, fields: [id, state]}");
            writeOverlaySheet(extra, "B1", "two", 202, "name: B\namount: 9\npayload: [ready, 2]\nnullable: null\nnote: 'ready #2'\nExpectedCtStus: PASS\ncinNo: 9876\nExpectedResult: {code: 1, fields: [case]}");
            workbook.write(output);
        }
        writeUtf8(pkg.resolve("testcase/grouped.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: grouped\nexcel:\n  sheet: one=Cases, two=Extra\n"
                        + "  headerRows: 1\n  caseId: ID\n  tags: Tags\n"
                        + "  dataColumns: amount=Base Amount\n"
                        + "stages:\n  - key: main\n    template: Template\n    required: true\n");
    }

    private static void writeOverlayAbsencePackage(Path pkg) throws Exception {
        Files.createDirectories(pkg.resolve("templates/A"));
        Files.createDirectories(pkg.resolve("testcase"));
        writeUtf8(pkg.resolve("package.yaml"),
                "schemaVersion: att-package/v1\nmetadata:\n  name: Overlay Absence Fixture\n");
        writeUtf8(pkg.resolve("templates/A/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: A\ndescription: Overlay absence fixture\n"
                        + "actions:\n  show:\n    type: log\n    message: \"${EXEC.INPUT.amount}\"\n");
        try (XSSFWorkbook workbook = new XSSFWorkbook();
             OutputStream output = Files.newOutputStream(pkg.resolve("testcase/absence.xlsx"))) {
            Sheet sheet = workbook.createSheet("Cases");
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue("ID");
            header.createCell(1).setCellValue("Tags");
            header.createCell(2).setCellValue("Template");
            Row first = sheet.createRow(1);
            first.createCell(0).setCellValue("A1");
            first.createCell(1).setCellValue("first");
            first.createCell(2).setCellValue("name: A\namount: 1");
            Row second = sheet.createRow(2);
            second.createCell(0).setCellValue("A2");
            second.createCell(1).setCellValue("second");
            second.createCell(2).setCellValue("A");
            workbook.write(output);
        }
        writeUtf8(pkg.resolve("testcase/absence.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: absence\nexcel:\n  sheet: Cases\n"
                        + "  headerRows: 1\n  caseId: ID\n  tags: Tags\n"
                        + "stages:\n  - key: main\n    template: Template\n    required: true\n");
    }

    private static void writeOverlaySheet(Sheet sheet, String caseId, String tag, int baseAmount, String selector) {
        Row header = sheet.createRow(0);
        header.createCell(0).setCellValue("ID");
        header.createCell(1).setCellValue("Tags");
        header.createCell(2).setCellValue("Template");
        header.createCell(3).setCellValue("Calc");
        header.createCell(4).setCellValue("Base Amount");
        Row row = sheet.createRow(1);
        row.createCell(0).setCellValue(caseId);
        row.createCell(1).setCellValue(tag);
        row.createCell(2).setCellValue(selector);
        row.createCell(3).setCellFormula("A2&\"-calc\"");
        row.createCell(4).setCellValue(baseAmount);
    }

    private static void writeNegativePackage(Path pkg) throws Exception {
        Files.createDirectories(pkg.resolve("templates/A"));
        Files.createDirectories(pkg.resolve("templates/B"));
        Files.createDirectories(pkg.resolve("testcase"));
        writeUtf8(pkg.resolve("package.yaml"),
                "schemaVersion: att-package/v1\nmetadata:\n  name: Migrate Negative\n");
        writeUtf8(pkg.resolve("templates/A/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: A\ndescription: A\nactions:\n  log:\n    type: log\n    message: a\n");
        writeUtf8(pkg.resolve("templates/B/template.yaml"),
                "schemaVersion: att-template/v3.6\nname: B\ndescription: B\nactions:\n  log:\n    type: log\n    message: b\n");
        writeWorkbook(pkg.resolve("testcase/multi.xlsx"), "Cases",
                new String[]{"ID", "Tags", "Stage1", "Stage2"},
                new String[][]{{"M1", "multi", "A", "B"}}, 1);
        writeUtf8(pkg.resolve("testcase/multi.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: multi\nexcel:\n  sheet: Cases\n  headerRows: 1\n"
                        + "  caseId: ID\n  tags: Tags\n"
                        + "stages:\n  - key: one\n    template: Stage1\n    required: true\n"
                        + "  - key: two\n    template: Stage2\n    required: true\n");
        writeWorkbook(pkg.resolve("testcase/mixed.xlsx"), "Cases",
                new String[]{"ID", "Tags", "Template"},
                new String[][]{{"X1", "mixed", "A"}, {"X2", "mixed", "B"}}, 1);
        writeUtf8(pkg.resolve("testcase/mixed.yaml"),
                "schemaVersion: att-sidecar/v2.2\nid: mixed\nexcel:\n  sheet: Cases\n  headerRows: 1\n"
                        + "  caseId: ID\n  tags: Tags\n"
                        + "stages:\n  - key: main\n    template: Template\n    required: true\n");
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

    private static String readUtf8(Path path) throws Exception {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static void writeUtf8(Path path, String text) throws Exception {
        Files.write(path, text.getBytes(StandardCharsets.UTF_8));
    }

    private static void restoreHome(String previousHome) {
        if (previousHome == null) System.clearProperty("att.home");
        else System.setProperty("att.home", previousHome);
    }
}
