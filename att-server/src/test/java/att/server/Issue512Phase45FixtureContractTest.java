package att.server;

import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Validates only the safe, local fixtures prepared for #512 Phases 4 and 5. */
class Issue512Phase45FixtureContractTest {
    private static final Path FIXTURE = Path.of("att-server/src/test/resources/issue-512/phase4-5");

    @Test void phaseFourAndFiveYamlFixturesMatchPublishedSchemas() throws Exception {
        verifyYaml("packages/payments/package.yaml", "schemas/history/att-package-v1.schema.json");
        verifyYaml("runtime/config/config.yaml", "schemas/history/att-config-v2.12.schema.json");
        verifyYaml("packages/payments/templates/PHASE4_SMOKE/template.yaml", "schemas/att-template-v3.6.schema.json");
        verifyYaml("packages/payments/load/phase4-positive.yaml", "schemas/att-load-v1.9.schema.json");
        verifyYaml("packages/payments/load/phase5-soak.yaml", "schemas/att-load-v1.9.schema.json");
        verifyYaml("migration-4.6.2/package.yaml", "schemas/history/att-package-v1.schema.json");
        verifyYaml("migration-4.6.2/testcase/issue512_synthetic.yaml", "schemas/att-sidecar-v2.2.schema.json");
        verifyYaml("migration-4.6.2/templates/ISSUE512_SYNTHETIC/template.yaml", "schemas/att-template-v3.6.schema.json");
    }

    @Test void syntheticMigrationWorkbookMatchesItsSidecarColumnsAndContainsNoExternalTarget() throws Exception {
        Path workbookPath = FIXTURE.resolve("migration-4.6.2/testcase/issue512_synthetic.xlsx");
        assertTrue(Files.size(workbookPath) < 64 * 1024, "The checked-in workbook is a minimal synthetic fixture");

        try (InputStream input = Files.newInputStream(workbookPath);
             Workbook workbook = WorkbookFactory.create(input)) {
            var sheet = workbook.getSheet("Cases");
            assertTrue(sheet != null);
            assertEquals(1, sheet.getLastRowNum());
            DataFormatter formatter = new DataFormatter();
            var headers = sheet.getRow(0);
            assertEquals(List.of("CaseID", "Tags", "Template", "Message"), List.of(
                    formatter.formatCellValue(headers.getCell(0)),
                    formatter.formatCellValue(headers.getCell(1)),
                    formatter.formatCellValue(headers.getCell(2)),
                    formatter.formatCellValue(headers.getCell(3))));
            var sample = sheet.getRow(1);
            assertEquals(List.of("SYN-001", "smoke", "ISSUE512_SYNTHETIC", "SYNTHETIC ONLY"), List.of(
                    formatter.formatCellValue(sample.getCell(0)),
                    formatter.formatCellValue(sample.getCell(1)),
                    formatter.formatCellValue(sample.getCell(2)),
                    formatter.formatCellValue(sample.getCell(3))));
        }

        String sidecar = Files.readString(FIXTURE.resolve("migration-4.6.2/testcase/issue512_synthetic.yaml"));
        String template = Files.readString(FIXTURE.resolve("migration-4.6.2/templates/ISSUE512_SYNTHETIC/template.yaml"));
        assertTrue(sidecar.contains("caseId: CaseID"));
        assertTrue(sidecar.contains("tags: Tags"));
        assertTrue(sidecar.contains("dataColumns: message=Message"));
        assertTrue(sidecar.contains("template: ISSUE512_SYNTHETIC"));
        assertTrue(template.contains("ISSUE512_SYNTHETIC_ONLY"));
        assertFalse(template.contains("http://"));
        assertFalse(template.contains("https://"));
    }

    @Test void loadFixturesAreOneUserLocalTargetsWithFailureOnlyEvidence() throws Exception {
        Map<?, ?> positive = yaml("packages/payments/load/phase4-positive.yaml");
        Map<?, ?> soak = yaml("packages/payments/load/phase5-soak.yaml");
        assertEquals("1s", load(workload(positive)).get("duration"));
        assertEquals("24h", load(workload(soak)).get("duration"));
        assertEquals(1, load(workload(positive)).get("users"));
        assertEquals(1, load(workload(soak)).get("users"));
        assertEquals(Map.of("mode", "failures"), positive.get("evidence"));
        assertEquals(Map.of("mode", "failures"), soak.get("evidence"));
        assertEquals("template", ServerRuntime.JSON.valueToTree(workload(positive).get("target")).path("type").asText());
        assertEquals("template", ServerRuntime.JSON.valueToTree(workload(soak).get("target")).path("type").asText());
    }

    private static Map<?, ?> workload(Map<?, ?> descriptor) {
        return (Map<?, ?>) ((List<?>) descriptor.get("workloads")).get(0);
    }

    private static Map<?, ?> load(Map<?, ?> workload) {
        return (Map<?, ?>) workload.get("load");
    }

    private static void verifyYaml(String relativePath, String schemaPath) throws Exception {
        Object value = yamlValue(FIXTURE.resolve(relativePath));
        att.validation.JsonSchemaVerifier.verifyJson(Path.of(schemaPath), ServerRuntime.JSON.writeValueAsString(value));
    }

    private static Map<?, ?> yaml(String relativePath) throws Exception {
        return (Map<?, ?>) yamlValue(FIXTURE.resolve(relativePath));
    }

    private static Object yamlValue(Path path) throws Exception {
        try (InputStream input = Files.newInputStream(path)) {
            return new Yaml(new SafeConstructor(new LoaderOptions())).load(input);
        }
    }
}
