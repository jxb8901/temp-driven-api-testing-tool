package att.resource;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class NativeExcelDataColumnsSupportTest {
    @Test void validatesAndReplacesOnlyNativeExcelMappingScalarAfterUnicodeText() {
        String definition="# supplementary Unicode before the mapping: 🚀\n"
                +"schemaVersion: att-testcase/v1\nid: native.case\nflow: checkout.v1\n"
                +"dataSource:\n  type: excel\n  path: testcase/cases.xlsx\n  sheet: Cases\n"
                +"  headerRows: 1\n  caseId: ID\n  dataColumns: id=ID, amount=Amount, password=Password\n";
        String logicalPath="testcase/native/testcase.yaml";
        String mapping="id=ID, amount=Amount, password=Password";

        assertEquals(mapping,NativeExcelDataColumnsSupport.source(logicalPath,definition));
        String marker="ATT_NATIVE_EXCEL_DATA_COLUMNS_REDACTION_MARKER";
        assertEquals(definition.replace("dataColumns: "+mapping,"dataColumns: "+marker),
                NativeExcelDataColumnsSupport.replace(logicalPath,definition,marker));

        String nested=definition.replace("dataColumns: "+mapping,"dataColumns:\n    customerPin: 1234");
        assertNull(NativeExcelDataColumnsSupport.source(logicalPath,nested),
                "Only a parser-accepted scalar receives the narrow source-text redaction exemption");
        assertEquals(definition,NativeExcelDataColumnsSupport.replace("templates/native/definition.yaml",definition,marker),
                "The exemption is limited to Native testcase definition paths");
    }
}
