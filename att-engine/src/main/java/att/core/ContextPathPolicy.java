/* Author: Jeffrey + ChatGPT */
package att.core;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/** Shared classification rules for Context paths. */
public final class ContextPathPolicy {
    public enum Scope {
        CANONICAL_INPUT, CANONICAL_VARS, CANONICAL_ACTIONS, CANONICAL_META,
        LEGACY_STAGE_EVIDENCE, LEGACY_ALIAS, TRANSIENT_TOOL, TRANSIENT_DB, ACTION_OUTPUT, OTHER
    }

    private static final Set<String> CANONICAL_ROOTS = roots("EXEC", "META");
    private static final Set<String> EXPRESSION_ROOTS = roots("EXEC", "META", "CASE", "RUN", "ACTIONS", "TOOL", "DB", "output");
    private ContextPathPolicy() { }

    public static boolean isExplicitRoot(String root) { return root != null && EXPRESSION_ROOTS.contains(root); }
    public static boolean isCanonicalRoot(String root) { return root != null && CANONICAL_ROOTS.contains(root); }
    public static boolean isUnsupportedStagePath(String path) {
        String field = firstSegment(path == null ? "" : path);
        return "STAGE".equals(field) || "STAGES".equals(field);
    }
    public static boolean requiresStage(String path) {
        java.util.List<CaseRuntimeContext.Segment> parts = CaseRuntimeContext.parsePath(
                CaseRuntimeContext.requiredReferencePath(path));
        if (parts.isEmpty()) return false;
        String root = parts.get(0).key;
        String child = parts.size() > 1 ? parts.get(1).key : null;
        return isUnsupportedStagePath(root)
                || ("META".equals(root) && "TEMPLATE".equals(child))
                || (("CASE".equals(root) || "EXEC".equals(root)) && isUnsupportedStagePath(child));
    }

    public static boolean isUnsupportedExecPath(String path) {
        String field = firstSegment(path == null ? "" : path);
        return "TOOL".equals(field) || "DB".equals(field) || "MQ".equals(field) || "OUTPUT".equals(field)
                || "CALL".equals(field) || "INVOCATION".equals(field) || "TESTDATA".equals(field)
                || "DATA".equals(field) || "FIXTURE".equals(field) || isUnsupportedStagePath(path);
    }
    public static boolean isForbiddenTestdataPath(String path) {
        String root = firstSegment(path == null ? "" : path).toUpperCase(java.util.Locale.ROOT);
        if ("TESTDATA".equals(root)) return true;
        String normalized = path == null ? "" : path.toUpperCase(java.util.Locale.ROOT);
        return normalized.startsWith("EXEC.TESTDATA.") || normalized.startsWith("EXEC.TESTDATA[")
                || normalized.startsWith("EXEC.DATA.") || normalized.startsWith("EXEC.DATA[")
                || normalized.startsWith("EXEC.FIXTURE.") || normalized.startsWith("EXEC.FIXTURE[");
    }
    public static boolean isFrameworkOwnedExecField(String field) {
        if (field == null) return false;
        return "ID".equals(field) || "RUN_ID".equals(field) || "STARTED_AT".equals(field)
                || "RUN_STARTED_AT".equals(field)
                || "OUTPUT_DIR".equals(field) || "INPUT".equals(field) || "VARS".equals(field)
                || "ACTIONS".equals(field) || "LOAD".equals(field);
    }
    public static boolean isCanonicalExecField(String field) { return isFrameworkOwnedExecField(field); }
    public static boolean isCanonicalMetaField(String field) {
        return "SOURCE".equals(field) || "TARGET".equals(field)
                || "TEMPLATE".equals(field) || "FLOW".equals(field) || "TOOL".equals(field)
                || "DBHELPER".equals(field) || "MQHELPER".equals(field)
                || "HTTPHELPER".equals(field);
    }
    public static Scope classify(String path) {
        if (path == null || path.isEmpty()) return Scope.OTHER;
        if (path.startsWith("EXEC.INPUT.") || path.startsWith("EXEC.INPUT[")) return Scope.CANONICAL_INPUT;
        if (path.startsWith("EXEC.VARS.") || path.startsWith("EXEC.VARS[")) return Scope.CANONICAL_VARS;
        if (path.startsWith("EXEC.ACTIONS.") || path.startsWith("EXEC.ACTIONS[")) return Scope.CANONICAL_ACTIONS;
        if (path.equals("META") || path.startsWith("META.")) return Scope.CANONICAL_META;
        if (path.equals("CASE.STAGES") || path.startsWith("CASE.STAGES.") || path.startsWith("CASE.STAGES[")) return Scope.LEGACY_STAGE_EVIDENCE;
        if (path.equals("TOOL") || path.startsWith("TOOL.") || path.startsWith("TOOL[")) return Scope.TRANSIENT_TOOL;
        if (path.equals("DB") || path.startsWith("DB.") || path.startsWith("DB[")) return Scope.TRANSIENT_DB;
        if (path.equals("output") || path.startsWith("output.") || path.startsWith("output[")) return Scope.ACTION_OUTPUT;
        if (path.startsWith("CASE.") || path.startsWith("CASE[") || path.startsWith("RUN.")
                || path.startsWith("RUN[") || path.startsWith("ACTIONS.") || path.startsWith("ACTIONS[")) return Scope.LEGACY_ALIAS;
        return Scope.OTHER;
    }
    public static boolean isValidationValueAvailable(String path) {
        Scope scope = classify(path);
        return scope == Scope.CANONICAL_INPUT
                || (path != null && (path.startsWith("META.SOURCE.") || path.startsWith("META.SOURCE[")
                || path.startsWith("META.TARGET.") || path.startsWith("META.TARGET[")))
                || (path != null && path.startsWith("CASE.") && !isLegacyStageEvidence(path) && !"CASE.outputDirectory".equals(path));
    }
    public static boolean isRuntimeDependent(String path) {
        Scope scope = classify(path);
        if (scope == Scope.LEGACY_STAGE_EVIDENCE || scope == Scope.CANONICAL_ACTIONS
                || scope == Scope.TRANSIENT_TOOL || scope == Scope.TRANSIENT_DB || scope == Scope.ACTION_OUTPUT) return true;
        if (scope == Scope.LEGACY_ALIAS && path.startsWith("ACTIONS.")) return true;
        return "CASE.outputDirectory".equals(path) || "EXEC.LOAD".equals(path)
                || (path != null && path.startsWith("EXEC.LOAD."))
                || (path != null && (path.startsWith("META.TEMPLATE.") || path.startsWith("META.FLOW.")
                || path.startsWith("META.TOOL.") || path.startsWith("META.DBHELPER.") || path.startsWith("META.MQHELPER.")
                || path.startsWith("META.HTTPHELPER.")));
    }
    public static boolean isLegacyStageEvidence(String path) { return classify(path) == Scope.LEGACY_STAGE_EVIDENCE; }
    public static String firstSegment(String path) {
        int dot = path.indexOf('.'); int bracket = path.indexOf('['); int end = dot < 0 ? path.length() : dot;
        if (bracket >= 0 && bracket < end) end = bracket; return path.substring(0, end);
    }
    private static Set<String> roots(String... values) {
        return Collections.unmodifiableSet(new LinkedHashSet<String>(Arrays.asList(values)));
    }
}
