package att.server;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ApiServletLimitDiagnosticTest {
    @Test void admissionAndInspectionHttpFailuresCarrySubmissionTaxonomy() throws Exception {
        assertContract(413,"ATT-SERVER-REQUEST-TOO-LARGE","server.maxRequestBytes");
        assertContract(413,"ATT-SERVER-INSPECTION-RESPONSE-TOO-LARGE","server.inspection.maxResponseBytes");
        assertContract(429,"ATT-SERVER-DRAFT-CAPACITY","server.drafts.capacity");
        assertContract(503,"ATT-SERVER-INSPECTION-CAPACITY","server.inspection.capacity");
        assertContract(504,"ATT-SERVER-INSPECTION-TIMEOUT","server.inspection.timeoutMs");
    }

    @Test void unavailableArchiveHasSeparateArchiveOutcomeAndKeepsHttpConflictStatus() throws Exception {
        CapturingResponse capture=new CapturingResponse();
        ApiServlet.error(capture.response(),409,"ATT-SERVER-ARCHIVE-UNAVAILABLE",
                "Artifact archive is pending, failed, or unavailable","request-safe");
        JsonNode response=ServerRuntime.JSON.readTree(capture.body());
        assertEquals(409,capture.status);
        assertTrue(response.path("diagnostics").isMissingNode(),
                "a state-less generic error must not guess that an archive failed");
        assertFalse(response.toString().contains("/private/"));
    }

    @Test void validationErrorRetainsBoundedTypedDiagnosticsAndRequestCorrelation() throws Exception {
        List<Map<String,Object>> diagnostics=new ArrayList<>();
        for(int index=0;index<40;index++) {
            Map<String,Object> diagnostic=new LinkedHashMap<>();
            diagnostic.put("code","ATT-CFG-"+index);diagnostic.put("summary","configuration rejected");
            diagnostic.put("detail","password=do-not-publish");
            diagnostic.put("sourceFile","/Users/att/secrets/config.yaml");diagnostic.put("line",index+1);
            diagnostic.put("typed",Boolean.TRUE);diagnostics.add(diagnostic);
        }
        CapturingResponse capture=new CapturingResponse();
        ApiServlet.error(capture.response(),400,"ATT-SERVER-VALIDATION-FAILED","Configuration validation failed","request-531",diagnostics);
        JsonNode response=ServerRuntime.JSON.readTree(capture.body());
        assertEquals("request-531",response.path("requestId").asText());
        assertTrue(response.path("diagnosticsTruncated").asBoolean());
        assertEquals(9,response.path("diagnosticsOmitted").asInt());
        assertEquals(32,response.path("diagnostics").size());
        JsonNode first=response.path("diagnostics").get(0);
        assertEquals("ATT-CFG-0",first.path("code").asText());
        assertTrue(first.path("typed").asBoolean());
        assertEquals("request-531",first.path("requestId").asText());
        assertFalse(response.toString().contains("do-not-publish"));
        assertFalse(response.toString().contains("/Users/att"));
        assertTrue(response.toString().contains("[REDACTED_SECRET]"));
    }

    @Test void unsupportedSchemaDiagnosticKeepsActionableLocationAndSuggestion() throws Exception {
        Map<String,Object> diagnostic=new LinkedHashMap<>();
        diagnostic.put("code","ATT-PKG-001");diagnostic.put("severity","ERROR");
        diagnostic.put("summary","Schema version is not registered");
        diagnostic.put("detail","schemaVersion=att-config/v2.14");
        diagnostic.put("sourceFile","config/config.yaml");diagnostic.put("line",1);diagnostic.put("sourceColumn",1);
        diagnostic.put("endLine",1);diagnostic.put("endColumn",27);diagnostic.put("typed",Boolean.TRUE);
        diagnostic.put("suggestion","Use a schemaVersion registered by this ATT package.");
        CapturingResponse capture=new CapturingResponse();
        ApiServlet.error(capture.response(),422,"ATT-CFG-001","Configuration inspection failed","request-531",List.of(diagnostic));
        JsonNode response=ServerRuntime.JSON.readTree(capture.body());
        JsonNode item=response.path("diagnostics").get(0);
        assertEquals(422,capture.status);
        assertEquals("request-531",response.path("requestId").asText());
        assertEquals("ATT-CFG-001",response.path("error").path("code").asText(),
                "Persisting the diagnostic in the operational log must not change the API error contract");
        assertEquals("Configuration inspection failed",response.path("error").path("summary").asText());
        assertEquals("ATT-PKG-001",item.path("code").asText());
        assertEquals("Schema version is not registered",item.path("summary").asText());
        assertEquals("schemaVersion=att-config/v2.14",item.path("detail").asText());
        assertEquals("config/config.yaml",item.path("sourceFile").asText());
        assertEquals(1,item.path("line").asInt());assertEquals(1,item.path("sourceColumn").asInt());
        assertEquals("Use a schemaVersion registered by this ATT package.",item.path("suggestion").asText());
        assertTrue(item.path("typed").asBoolean());
    }

    private static void assertContract(int status,String code,String limitName) throws Exception {
        CapturingResponse capture=new CapturingResponse();
        ApiServlet.error(capture.response(),status,code,"The bounded operation cannot be completed now","request-safe");
        JsonNode response=ServerRuntime.JSON.readTree(capture.body());
        JsonNode diagnostic=response.path("diagnostics").path(0);
        assertEquals(status,capture.status,code);
        assertEquals(code,response.path("error").path("code").asText());
        assertEquals("SUBMISSION_REJECTED",diagnostic.path("outcome").asText());
        assertEquals(limitName,diagnostic.path("limitName").asText());
        assertEquals("admission",diagnostic.path("stage").asText());
        assertFalse(response.toString().contains("/private/"));
    }

    private static final class CapturingResponse {
        private final ByteArrayOutputStream output=new ByteArrayOutputStream();
        private int status;
        private final ServletOutputStream stream=new ServletOutputStream() {
            @Override public boolean isReady(){return true;}
            @Override public void setWriteListener(WriteListener listener) { }
            @Override public void write(int value){output.write(value);}
        };
        HttpServletResponse response(){
            return (HttpServletResponse)Proxy.newProxyInstance(HttpServletResponse.class.getClassLoader(),
                    new Class<?>[]{HttpServletResponse.class},(proxy,method,args)->{
                        if("setStatus".equals(method.getName())){status=(Integer)args[0];return null;}
                        if("getOutputStream".equals(method.getName()))return stream;
                        if(method.getReturnType()==boolean.class)return false;
                        if(method.getReturnType()==int.class)return 0;
                        if(method.getReturnType()==long.class)return 0L;
                        return null;
                    });
        }
        byte[] body(){return output.toByteArray();}
    }
}
