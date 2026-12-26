package att.api;

import att.testcase.TestCaseDefinitionResolver;
import att.testcase.TestCaseDefinitionResolver.Selected;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class NativeCaseTest {
    @TempDir Path temp;
    private Path packageRoot, config;
    private final Path path = Paths.get("testcase/sample/testcase.yaml");
    private final DefaultAttService service = new DefaultAttService();
    private final TestCaseDefinitionResolver resolver = new TestCaseDefinitionResolver();
    private static final String HEADER = "schemaVersion: att-testcase/v1\nid: sample\nflow: payment.transfer.v1\n";
    private static final String ROWS = HEADER + "dataSource:\n  type: inline\n  records:\n";

    private void write(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes("UTF-8"));
    }

    @BeforeEach void setup() throws Exception {
        packageRoot = temp.resolve("packages/demo");
        config = temp.resolve("runtime/config/config.yaml");
        write(config, "schemaVersion: att-config/v2.13\nenvironment: SIT\nenvironments:\n  SIT: {}\n");
        write(packageRoot.resolve("templates/flows/main/flow.yaml"),
                "schemaVersion: att-flow/v3.6\nid: payment.transfer.v1\nname: Main\ndescription: Parent\nactions:\n"
                + "  nested: {type: flow, use: payment.child.v1}\n");
        write(packageRoot.resolve("templates/flows/child/flow.yaml"),
                "schemaVersion: att-flow/v3.6\nid: payment.child.v1\nname: Child\ndescription: Check\nactions:\n"
                + "  show: {type: log, message: 'MARK=${EXEC.INPUT.payload.retries} id=${EXEC.ID} run=${EXEC.RUN_ID} case=${META.SOURCE.caseId}'}\n"
                + "  check: {type: assert, assert: '${EXEC.INPUT.payload.retries} >= 2'}\n");
    }

    private RunResult execute(Set<String> ids) throws Exception {
        return service.run(new RunRequest(packageRoot,config,null,temp.resolve("out"),"batch",
                Collections.singletonList(path),null,ids,null,null,false,false,false,false));
    }

    private ValidateResult validate(Set<String> ids) throws Exception {
        return service.validate(new ValidateRequest(packageRoot,config,null,Collections.singletonList(path),
                null,ids,null,null,false,"selected"));
    }

    @Test void completeSelectionOutlivesPreviewWithoutExposingUnselectedRows() throws Exception {
        StringBuilder yaml = new StringBuilder(ROWS);
        List<String> expected = new ArrayList<>();
        for (int i=0;i<=TestCaseDefinitionResolver.PREVIEW_LIMIT;i++) {
            yaml.append("    - {recordId: r"+i+", data: {payload: {retries: "+(i+2)+"}, nullable: null}}\n");
            expected.add("sample.r"+i);
        }
        write(packageRoot.resolve(path),yaml+"    - {recordId: hidden, data: {secret: NEVER_EXPOSE}}\n");
        List<String> reverse = new ArrayList<>(expected);
        Collections.reverse(reverse);
        Set<String> ids = new LinkedHashSet<>(reverse);
        ValidateResult checked = validate(ids);
        assertEquals("PASS",checked.status(),checked.toMap().toString());
        assertEquals(expected,checked.summary().get("selectedCaseIds"));
        assertEquals(TestCaseDefinitionResolver.PREVIEW_LIMIT,((List<?>)checked.summary().get("preview")).size());
        assertFalse(checked.toMap().toString().contains("NEVER_EXPOSE"));
        assertFalse(Files.exists(temp.resolve("out")));
        Selected first = resolver.resolve(packageRoot,path,ids).get(0);
        assertTrue(first.inputs.containsKey("nullable"));
        assertNull(first.inputs.get("nullable"));
        assertFalse(first.inputs.containsKey("absent"));
        RunResult run = execute(ids);
        assertEquals("PASS",run.status(),run.toMap().toString());
        List<?> results = (List<?>)run.summary().get("caseResults");
        assertEquals(expected.size(),results.size());
        for(int i=0;i<results.size();i++) {
            Map<?,?> result = (Map<?,?>)results.get(i);
            assertEquals(expected.get(i), result.get("caseId"));
            Path log = temp.resolve("out/batch").resolve((String)result.get("executionId")).resolve("case.log");
            Map<?,?> evidence = (Map<?,?>)att.config.YamlSupport.load(log.resolveSibling("result.yaml"));
            assertEquals(expected.get(i),evidence.get("caseId"));
            assertEquals(result.get("executionId"),evidence.get("executionId"));
            assertTrue(new String(Files.readAllBytes(log),"UTF-8").contains("MARK="+(i+2)
                    +" id="+result.get("executionId")+" run=batch case="+expected.get(i)));
        }
    }

    @Test void nativeRunSharesCountersTimeAndTestdataUntilTheNextRun() throws Exception {
        write(packageRoot.resolve("package.yaml"),"schemaVersion: att-package/v1\ntestdata: {descriptors: [testdata/accounts.yaml]}\n");
        write(packageRoot.resolve("testdata/accounts.yaml"),"schemaVersion: att-testdata/v1.0\nid: accounts\n"
                + "records: [{accountId: first}, {accountId: second}]\nselection: {strategy: sequential, exhaustion: error}\n");
        write(packageRoot.resolve(path),ROWS
                + "    - {recordId: a, data: {}}\n    - {recordId: b, data: {}}\n    - {recordId: c, data: {}}\n"
                + "inputs: {account: {value: '@{accounts.accountId}'}}\n");
        write(packageRoot.resolve("templates/flows/child/flow.yaml"),
                "schemaVersion: att-flow/v3.6\nid: payment.child.v1\nname: Child\ndescription: Check\nactions:\n"
                + "  named: {type: assign, name: payment, expression: \"#{seq.next('payment', 10)}\"}\n"
                + "  counter: {type: assign, name: counter, expression: '#{seq.next()}'}\n"
                + "  show: {type: log, message: 'ALLOC=${EXEC.INPUT.account}/${EXEC.VARS.payment}/${EXEC.VARS.counter} run=${EXEC.RUN_ID} start=${EXEC.RUN_STARTED_AT} end'}\n");
        Set<String> executions = new HashSet<>();
        for (String runId : Arrays.asList("batch", "again")) {
            List<ExecutionEvent> events = new ArrayList<>();
            boolean exhaust = "batch".equals(runId);
            Set<String> selection = exhaust ? null : new LinkedHashSet<>(Arrays.asList("sample.b","sample.a"));
            RunResult run = service.run(new RunRequest(packageRoot,config,null,temp.resolve("out"),runId,
                    Collections.singletonList(path),null,selection,null,null,false,false,false,false,
                    null,"reject",false,events::add));
            assertEquals(exhaust ? "ERROR" : "PASS",run.status(),run.toMap().toString());
            if (exhaust) {
                assertEquals("sample.c",run.caseFailures().get(0).get("caseId"));
                assertTrue(run.diagnostics().get(0).toJson().contains("selection exhausted"),run.diagnostics().get(0).toJson());
            }
            List<?> results = (List<?>)run.summary().get("caseResults");
            assertEquals(exhaust ? 3 : 2,results.size());
            Set<String> starts = new HashSet<>();
            assertFalse(events.stream().anyMatch(event -> event.type()==ExecutionEvent.Type.DEBUG));
            for (int i=0;i<results.size();i++) {
                Map<?,?> result = (Map<?,?>)results.get(i);
                String id = (String)result.get("caseId");
                String execution = (String)result.get("executionId");
                assertTrue(executions.add(execution));
                List<String> lifecycle = new ArrayList<>();
                boolean logged = false;
                for (ExecutionEvent event : events) {
                    if (!id.equals(event.caseId())) continue;
                    assertEquals(runId,event.runId());
                    assertEquals(execution,event.data().get("executionId"));
                    if (event.type()==ExecutionEvent.Type.CASE_LOG) logged = true;
                    else lifecycle.add(event.data().get("event")+"="+event.status());
                }
                assertTrue(logged,id);
                assertEquals(Arrays.asList("CASE_STARTED=START","CASE_FINISHED="+(i==2?"ERROR":"PASS")),lifecycle);
                Path file = temp.resolve("out").resolve(runId).resolve((String)result.get("caseLog"));
                String log = new String(Files.readAllBytes(file),"UTF-8");
                assertFalse(log.contains("DEBUG ERROR"));
                assertFalse(log.contains("debugFlow"));
                if (i==2) { assertFalse(log.contains("ALLOC=")); continue; }
                String expected = i==0 ? "first/0000000001/1" : "second/0000000002/2";
                String prefix = "ALLOC="+expected+" run="+runId+" start=";
                assertTrue(log.contains(prefix),log);
                int start = log.indexOf(prefix)+prefix.length();
                starts.add(log.substring(start,log.indexOf(" end",start)));
            }
            assertEquals(1,starts.size());
        }

        Path debug = packageRoot.resolve("templates/flows/main/debug.yaml");
        write(debug,"schemaVersion: att-debug/v1.2\ninputs: {account: '@{accounts.accountId}'}\n");
        for (String id : Arrays.asList("debug-one","debug-two")) {
            List<ExecutionEvent> events = new ArrayList<>();
            DebugResult result = service.debug(new DebugRequest(packageRoot,config,null,temp.resolve("out"),id,
                    "flow","payment.transfer.v1",debug,false,events::add));
            assertEquals("PASS",result.status(),result.toMap().toString());
            assertTrue(events.stream().anyMatch(event -> event.type()==ExecutionEvent.Type.DEBUG));
            String log = new String(Files.readAllBytes(Paths.get(result.paths().get("log"))),"UTF-8");
            assertTrue(log.contains("ALLOC=first/0000000001/1"),log);
        }
    }

    @Test void retiredTargetsCannotCreateOutput() throws Exception {
        Path workbook = packageRoot.resolve("testcase/legacy.xlsx");
        write(workbook, "must never be parsed");
        assertEquals(2, service.run(new RunRequest(packageRoot, config, null, temp.resolve("out"), "old",
                Collections.singletonList(workbook), null, null, null, null, false, false, false, false)).exitCode());
        for (String type : Arrays.asList("template", "stage", "case"))
            assertThrows(IllegalArgumentException.class, () -> service.debug(new DebugRequest(
                    packageRoot, config, null, temp.resolve("out"), "old", type, "payment.transfer.v1", null, false)));
        assertFalse(Files.exists(temp.resolve("out")));
    }

    @Test void invalidBatchNeverStartsFirstCase() throws Exception {
        String first = ROWS+"    - {recordId: a, data: {payload: {retries: 2}}}\n";
        for(String yaml:Arrays.asList(first+"    - {recordId: A, data: {}}\n",
                first+"    - {recordId: b, data: {}}\ninputs: {payload: {from: DATA.payload}}\n",
                first+"inputs: {payload: {from: DATA.payload, value: 2}}\n",
                first.replace("payment.transfer","missing.flow"), ROWS+"    []\n",first+"id: other\n")) {
            write(packageRoot.resolve(path),yaml);
            assertEquals(2,validate(null).exitCode(),yaml);
            assertEquals(2,execute(null).exitCode(),yaml);
            assertFalse(Files.exists(temp.resolve("out")));
        }
        write(packageRoot.resolve(path),first);
        assertEquals(2,execute(Collections.singleton("sample.unknown")).exitCode());
        assertFalse(Files.exists(temp.resolve("out")));
    }

    @Test void duplicateDefinitionsAndOutsideRootAreRejected() throws Exception {
        String yaml = HEADER+"inputs: {payload: {retries: 2}}\n";
        write(packageRoot.resolve(path),yaml);
        write(packageRoot.resolve("testcase/other/testcase.yaml"),yaml.replace("sample","SAMPLE"));
        assertEquals(2,execute(null).exitCode());
        Path outside = Paths.get("other/testcase.yaml");
        write(packageRoot.resolve(outside),yaml.replace("sample","other"));
        assertThrows(Exception.class,()->resolver.resolve(packageRoot,outside,Collections.emptySet()));
        assertFalse(Files.exists(temp.resolve("out")));
    }

    @Test void failedAssertionIsAttributable() throws Exception {
        write(packageRoot.resolve(path), HEADER+"inputs: {payload: {retries: 1}}\n");
        RunResult result = execute(Collections.singleton("sample.default"));
        assertEquals(1,result.exitCode(),result.toMap().toString());
        assertEquals("sample.default",result.caseFailures().get(0).get("caseId"));
    }

    @Test void excelPreservesTypesPhysicalRowsAndWorkbook() throws Exception {
        Path file = writeExcelWorkbook("cases.xlsx");
        byte[] original = Files.readAllBytes(file);
        write(packageRoot.resolve(path),excelDefinition("testdata/cases.xlsx"));
        List<Selected> all = resolver.resolve(packageRoot,path,Collections.<String>emptySet());
        assertEquals(3,all.size());
        Selected first = all.get(0);
        assertEquals("fpp.transfer.excel.alpha",first.id);
        assertEquals("source-1",first.source.recordId());
        assertEquals(Arrays.asList("smoke","common"),first.tags);
        assertEquals("Cases",first.source.sheet());
        assertEquals(3,first.source.row().intValue());
        assertEquals("12.5%",first.inputs.get("amount"));
        assertEquals("first, note",first.inputs.get("note"));
        assertEquals(Boolean.TRUE,((Map<?,?>)first.inputs.get("payload")).get("enabled"));
        assertEquals(2,((Map<?,?>)first.inputs.get("payload")).get("retries"));
        Set<String> ids = new LinkedHashSet<>(Arrays.asList(all.get(2).id, first.id));
        assertEquals(Arrays.asList(first.id,all.get(2).id),validate(ids).summary().get("selectedCaseIds"));
        assertEquals(2,execute(ids).summary().get("passed"));
        assertArrayEquals(original, Files.readAllBytes(file));
    }

    private String excelDefinition(String workbookPath) {
        return "schemaVersion: att-testcase/v1\n"
                + "id: fpp.transfer.excel\nflow: payment.transfer.v1\n"
                + "caseIdExpression: \"${DATA.stableKey}\"\n"
                + "dataSource:\n  type: excel\n  path: " + workbookPath + "\n  sheet: Cases\n"
                + "  headerRows: 2\n  caseId: Case ID\n  tags: Tags\n"
                + "  dataColumns: 'stableKey=Stable Key, amount=Amount, payload=\"Payload(yaml)\"(yaml), note=\"Note, details\"'\n";
    }

    private Path writeExcelWorkbook(String name) throws Exception {
        Path path = packageRoot.resolve("testdata").resolve(name);
        Files.createDirectories(path.getParent());
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            org.apache.poi.ss.usermodel.Sheet sheet = workbook.createSheet("Cases");
            Row firstHeader = sheet.createRow(0);
            String[] groupHeaders = {"Identity", "Labels", "Identity", "Values", "Values", "Values"};
            for (int index = 0; index < groupHeaders.length; index++) firstHeader.createCell(index).setCellValue(groupHeaders[index]);
            Row secondHeader = sheet.createRow(1);
            String[] headers = {"Case ID", "Tags", "Stable Key", "Amount", "Payload(yaml)", "Note, details"};
            for (int index = 0; index < headers.length; index++) secondHeader.createCell(index).setCellValue(headers[index]);
            CellStyle percent = workbook.createCellStyle();
            percent.setDataFormat(workbook.createDataFormat().getFormat("0.0%"));
            String[][] values = {
                    {"source-1", "smoke, common", "alpha", "0.125", "enabled: true\nretries: 2", "first, note"},
                    {"source-2", "common, regression", "beta", "0.25", "enabled: false\nretries: 3", "second"},
                    {"source-3", "nightly", "gamma", "0.5", "enabled: true\nretries: 4", "third"}
            };
            for (int rowIndex = 0; rowIndex < values.length; rowIndex++) {
                Row row = sheet.createRow(rowIndex + 2);
                row.createCell(0).setCellValue(values[rowIndex][0]);
                row.createCell(1).setCellValue(values[rowIndex][1]);
                row.createCell(2).setCellValue(values[rowIndex][2]);
                row.createCell(3).setCellValue(Double.parseDouble(values[rowIndex][3]));
                row.getCell(3).setCellStyle(percent);
                row.createCell(4).setCellValue(values[rowIndex][4]);
                row.createCell(5).setCellValue(values[rowIndex][5]);
            }
            try (java.io.OutputStream output = Files.newOutputStream(path)) { workbook.write(output); }
        }
        return path;
    }

}
