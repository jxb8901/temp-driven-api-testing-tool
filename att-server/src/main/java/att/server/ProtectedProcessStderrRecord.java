package att.server;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Projects process stderr onto records with receiver-defined labels and bounded numeric metadata. */
final class ProtectedProcessStderrRecord {
    private static final String IDENTIFIER = "(?:[A-Za-z0-9._-]{1,128}|unavailable)";
    private static final String JAVA_NAME = "[A-Za-z_$][A-Za-z0-9_$]*(?:\\.[A-Za-z_$][A-Za-z0-9_$]*){0,31}";
    private static final String CLASS_NAME = JAVA_NAME;
    private static final Pattern WORKER_RECORD = Pattern.compile(
            "^ATT-WORKER-DIAG/1 type=(stdout-redirect|stdout-redirect-truncated|protected-failure)"
                    + " requestId=" + IDENTIFIER + " jobId=" + IDENTIFIER + " packageId=" + IDENTIFIER
                    + " environment=" + IDENTIFIER + " stage=(" + IDENTIFIER + ")"
                    + " cause=(none|" + CLASS_NAME + ") bytes=([0-9]{1,20})$");

    private ProtectedProcessStderrRecord() { }

    /** Returns a safe canonical record, or null when the input is unclassifiable. */
    static String protect(String raw) {
        if (raw == null || raw.length() > 16 * 1024) return null;
        Matcher worker = WORKER_RECORD.matcher(raw);
        if (worker.matches()) {
            String type = worker.group(1);
            return "ATT-WORKER-DIAG/1 type=" + type + " stage=process.stderr-record"
                    + " cause=omitted bytes=" + worker.group(4);
        }
        return null;
    }
}
