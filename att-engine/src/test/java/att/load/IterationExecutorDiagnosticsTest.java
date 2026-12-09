package att.load;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.*;

class IterationExecutorDiagnosticsTest {
    @Test void unexpectedIterationFailureKeepsItsCauseWhilePublicDiagnosticStaysSafe() {
        IOException cause=new IOException("token: visible-canary at /tmp/private-package/input.txt");
        IllegalStateException failure=new IllegalStateException("LOAD execution failed",cause);
        failure.addSuppressed(new IOException("password=visible-canary"));

        att.validation.DiagnosticException diagnostic=IterationExecutor.failureDiagnostic(failure);
        String publicText=diagnostic.toDiagnostic().toMap().toString();
        String protectedTrace=IterationExecutor.protectedFailureTrace("load-run-7","iteration-9",failure,
                Paths.get("/tmp/private-package"));

        assertSame(failure,diagnostic.getCause());
        assertEquals("ATT-RUN-001",diagnostic.code());
        assertFalse(publicText.contains("visible-canary"),publicText);
        assertFalse(publicText.contains("/tmp/private-package"),publicText);
        assertTrue(protectedTrace.contains("runId=load-run-7"));
        assertTrue(protectedTrace.contains("iterationId=iteration-9"));
        assertTrue(protectedTrace.contains("stage=load.iteration"));
        assertTrue(protectedTrace.contains("Caused by:"));
        assertTrue(protectedTrace.contains("Suppressed:"));
        assertFalse(protectedTrace.contains("visible-canary"),protectedTrace);
        assertFalse(protectedTrace.contains("/tmp/private-package"),protectedTrace);
    }
}
