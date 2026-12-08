package att.validation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Execution provenance, separate from the file containing the invalid value. */
public final class DiagnosticContext {
    public static final DiagnosticContext EMPTY = new DiagnosticContext(null, null, null, null, Collections.<String>emptyList());
    private final String caseFile, caseId, stage, flowId, caseSheet;
    private final Integer caseRow;
    private final List<String> callChain;

    public DiagnosticContext(String caseFile, String caseId, String stage, String flowId, List<String> callChain) {
        this(caseFile, caseId, stage, flowId, callChain, null, null);
    }

    /** Keeps the physical file separate from the Excel location used to present a Case. */
    public DiagnosticContext(String caseFile, String caseId, String stage, String flowId,
                             List<String> callChain, String caseSheet, Integer caseRow) {
        this.caseFile = caseFile; this.caseId = caseId; this.stage = stage; this.flowId = flowId;
        this.caseSheet = caseSheet; this.caseRow = caseRow;
        this.callChain = Collections.unmodifiableList(new ArrayList<String>(callChain == null ? Collections.<String>emptyList() : callChain));
    }

    public DiagnosticContext withFallback(DiagnosticContext fallback) {
        if (fallback == null) return this;
        return new DiagnosticContext(first(caseFile, fallback.caseFile), first(caseId, fallback.caseId),
                first(stage, fallback.stage), first(flowId, fallback.flowId), callChain.isEmpty() ? fallback.callChain : callChain,
                first(caseSheet, fallback.caseSheet), caseRow == null ? fallback.caseRow : caseRow);
    }

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        if (caseFile != null) map.put("caseFile", caseLocation());
        if (caseFile != null && (caseSheet != null || caseRow != null)) map.put("casePath", caseFile);
        if (caseSheet != null) map.put("caseSheet", caseSheet);
        if (caseRow != null) map.put("caseRow", caseRow);
        if (caseId != null) map.put("caseId", caseId);
        if (stage != null) map.put("stage", stage);
        if (flowId != null) map.put("flowId", flowId);
        if (!callChain.isEmpty()) map.put("callChain", callChain);
        return map;
    }
    public String caseFile() { return caseFile; }
    public String casePath() { return caseFile; }
    /** Returns the filesystem path, excluding a legacy presentation-only !Sheet:row suffix. */
    public String physicalCaseFile() {
        if (caseFile == null || caseSheet != null || caseRow != null) return caseFile;
        int marker = caseFile.lastIndexOf('!');
        if (marker < 0) return caseFile;
        int colon = caseFile.lastIndexOf(':');
        if (colon <= marker + 1 || colon == caseFile.length() - 1) return caseFile;
        for (int i = colon + 1; i < caseFile.length(); i++) if (!Character.isDigit(caseFile.charAt(i))) return caseFile;
        return caseFile.substring(0, marker);
    }
    public String caseSheet() { return caseSheet; }
    public Integer caseRow() { return caseRow; }
    public String caseLocation() {
        if (caseFile == null || caseSheet == null || caseRow == null) return caseFile;
        return caseFile + "!" + caseSheet + ":" + caseRow;
    }
    public String caseId() { return caseId; }
    public String stage() { return stage; }
    public String flowId() { return flowId; }
    public List<String> callChain() { return callChain; }
    private static String first(String value, String fallback) { return value == null ? fallback : value; }
}
