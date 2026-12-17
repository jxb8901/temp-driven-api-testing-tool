/* Author: Jeffrey + ChatGPT */
package att.migrate;

import att.flow.FlowRegistry;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Deterministic ID helpers for Template→Flow and Suite→Definition migration. */
public final class MigrateIds {
    private static final Pattern LOCAL_CASE = Pattern.compile("^[A-Za-z0-9_-]{1,128}$");
    private static final Pattern DEFINITION = Pattern.compile("^[A-Za-z0-9_-]+(?:\\.[A-Za-z0-9_-]+)*$");
    private static final Pattern SEGMENT = Pattern.compile("[^A-Za-z0-9_-]+");

    private MigrateIds() { }

    public static String flowIdFromTemplatePath(String templatesRelativePath) {
        String relative = normalizeRelative(templatesRelativePath);
        List<String> segments = new ArrayList<String>();
        for (String part : relative.split("/")) {
            String sanitized = sanitizeSegment(part);
            if (!sanitized.isEmpty()) segments.add(sanitized);
        }
        if (segments.isEmpty()) segments.add("template_" + shortHash(relative));
        StringBuilder id = new StringBuilder();
        for (int i = 0; i < segments.size(); i++) {
            if (i > 0) id.append('.');
            id.append(segments.get(i));
        }
        id.append(".v1");
        String candidate = id.toString();
        if (!FlowRegistry.isCanonicalId(candidate)) {
            candidate = "migrated." + shortHash(relative) + ".v1";
        }
        if (!FlowRegistry.isCanonicalId(candidate))
            throw new IllegalArgumentException("Unable to derive a canonical Flow ID from template path: " + relative);
        return candidate;
    }

    public static String flowDirectoryFromId(String flowId) {
        if (!FlowRegistry.isCanonicalId(flowId)) throw new IllegalArgumentException("Invalid Flow ID: " + flowId);
        String withoutVersion = flowId.substring(0, flowId.lastIndexOf('.'));
        return "flows/" + withoutVersion.replace('.', '/');
    }

    public static String definitionIdFromWorkbookId(String workbookId) {
        String id = workbookId == null ? "" : workbookId.trim();
        if (DEFINITION.matcher(id).matches() && id.length() <= 126) return id;
        String sanitized = sanitizeSegment(id);
        if (sanitized.isEmpty()) sanitized = "suite_" + shortHash(id);
        if (!DEFINITION.matcher(sanitized).matches())
            throw new IllegalArgumentException("Unable to derive a Definition ID from workbook id: " + workbookId);
        return sanitized;
    }

    /** Stable Definition identity for one group when a Legacy workbook maps multiple sheets. */
    public static String definitionIdFromWorkbookIdAndGroup(String workbookId, String groupId) {
        String base = definitionIdFromWorkbookId(workbookId);
        String group = sanitizeSegment(groupId);
        if (group.isEmpty()) group = "group";
        if (group.length() > 32) group = group.substring(0, 32);
        String suffix = "." + group + "_" + identityHash(String.valueOf(workbookId) + "\n" + String.valueOf(groupId));
        int prefixLimit = 126 - suffix.length();
        if (prefixLimit < 1) throw new IllegalArgumentException("Unable to derive a Definition ID for workbook group: " + groupId);
        if (base.length() > prefixLimit) base = base.substring(0, prefixLimit);
        while (base.endsWith(".")) base = base.substring(0, base.length() - 1);
        if (base.isEmpty()) base = "suite";
        String candidate = base + suffix;
        if (!DEFINITION.matcher(candidate).matches() || candidate.length() > 126)
            throw new IllegalArgumentException("Unable to derive a Definition ID for workbook group: " + groupId);
        return candidate;
    }

    public static String definitionDirectory(String definitionId) {
        return "testcase/" + definitionId.replace('.', '/');
    }

    public static String workbookDataPath(String fileName) {
        String name = fileName == null ? "" : fileName.trim();
        if (!name.toLowerCase(Locale.ROOT).endsWith(".xlsx"))
            throw new IllegalArgumentException("Workbook file name must end with .xlsx: " + fileName);
        String base = name.substring(0, name.length() - 5);
        String sanitized = sanitizeSegment(base);
        if (sanitized.isEmpty()) sanitized = "workbook_" + shortHash(name);
        return "testdata/" + sanitized + ".xlsx";
    }

    public static boolean isNativeLocalCaseId(String value) {
        return value != null && LOCAL_CASE.matcher(value).matches();
    }

    public static String sanitizeSegment(String value) {
        if (value == null) return "";
        String collapsed = SEGMENT.matcher(value.trim()).replaceAll("_");
        while (collapsed.contains("__")) collapsed = collapsed.replace("__", "_");
        if (collapsed.startsWith("_")) collapsed = collapsed.substring(1);
        if (collapsed.endsWith("_")) collapsed = collapsed.substring(0, collapsed.length() - 1);
        return collapsed;
    }

    public static String normalizeRelative(String value) {
        if (value == null) return "";
        return value.trim().replace('\\', '/');
    }

    public static String shortHash(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(String.valueOf(value).getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < 4; i++) out.append(String.format(Locale.ROOT, "%02x", bytes[i]));
            return out.toString();
        } catch (Exception e) {
            throw new IllegalStateException("Unable to hash migration identity", e);
        }
    }

    private static String identityHash(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(String.valueOf(value).getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < 8; i++) out.append(String.format(Locale.ROOT, "%02x", bytes[i]));
            return out.toString();
        } catch (Exception e) {
            throw new IllegalStateException("Unable to hash migration identity", e);
        }
    }
}
