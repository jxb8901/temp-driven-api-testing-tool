package att.server;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Projects process stderr onto records whose retained fields have a fixed safe grammar. */
final class ProtectedProcessStderrRecord {
    private static final String IDENTIFIER = "(?:[A-Za-z0-9._-]{1,128}|unavailable)";
    private static final String JAVA_NAME = "[A-Za-z_$][A-Za-z0-9_$]*(?:\\.[A-Za-z_$][A-Za-z0-9_$]*){0,31}";
    private static final String CLASS_NAME = JAVA_NAME;
    private static final Pattern WORKER_RECORD = Pattern.compile(
            "^ATT-WORKER-DIAG/1 type=(stdout-redirect|stdout-redirect-truncated|protected-failure)"
                    + " requestId=" + IDENTIFIER + " jobId=" + IDENTIFIER + " packageId=" + IDENTIFIER
                    + " environment=" + IDENTIFIER + " stage=(" + IDENTIFIER + ")"
                    + " cause=(none|" + CLASS_NAME + ") bytes=([0-9]{1,20})$");
    private static final Pattern STACK_FRAME = Pattern.compile(
            "^\\s*at\\s+(" + JAVA_NAME + ")\\.([A-Za-z_$][A-Za-z0-9_$]*)"
                    + "\\(([A-Za-z0-9_.-]{1,128}\\.java)(?::([0-9]{1,9}))?\\)$");
    private static final Pattern CAUSE = Pattern.compile(
            "^(?:Caused by: |Suppressed: )?(" + CLASS_NAME + ")(?:\\s*:.*)?$");

    private ProtectedProcessStderrRecord() { }

    /** Returns a safe canonical record, or null when the input is unclassifiable. */
    static String protect(String raw) {
        if (raw == null || raw.length() > 16 * 1024) return null;
        Matcher worker = WORKER_RECORD.matcher(raw);
        if (worker.matches()) return "ATT-WORKER-DIAG/1 type=" + worker.group(1)
                + " stage=" + worker.group(2) + " cause=" + worker.group(3) + " bytes=" + worker.group(4);

        Matcher frame = STACK_FRAME.matcher(raw);
        if (frame.matches()) {
            String location = frame.group(3) + (frame.group(4) == null ? "" : ":" + frame.group(4));
            return "stack at " + frame.group(1) + "." + frame.group(2) + "(" + location + ")";
        }

        Matcher cause = CAUSE.matcher(raw);
        if (cause.matches()) return "exception type=" + cause.group(1) + " message=omitted";
        return null;
    }
}
