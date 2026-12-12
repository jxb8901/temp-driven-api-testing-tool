package att.server;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Shared limits and path policy for the bounded central Config source snapshot.
 * Kept separate from ChangeSetPublisher because runtime stores also consume it.
 */
final class CentralSourceSnapshotPolicy {
    static final int MAX_REVISION_FILES = 20000;
    static final long MAX_REVISION_BYTES = 512L * 1024L * 1024L;
    static final long MAX_REVISION_FILE_BYTES = 64L * 1024L * 1024L;

    static final Set<String> TEXT_EXTENSIONS = Set.of("yaml", "yml", "xml", "json", "csv", "tsv", "txt", "sql",
            "properties", "md", "xlsx", "xls");
    private static final Set<String> CENTRAL_REFERENCE_EXTENSIONS = Set.of("yaml", "yml", "xml", "json", "csv", "tsv", "txt", "sql",
            "properties", "md", "sh", "bash", "py", "js", "ts", "groovy", "rb", "pl", "ps1", "bat", "cmd", "xsd", "wsdl", "html",
            "graphql", "gql");
    private static final Set<String> EXCLUDED_DIRECTORY_PARTS = Set.of("secrets", "credentials", "private", "auth", "roles", "security",
            "bootstrap", "schemas", "output", "jobs", "cache", "node_modules", ".npm", ".yarn", ".git", ".att", "target", "logs",
            "reports", "results", "artifacts", "work", "server");

    private CentralSourceSnapshotPolicy() { }

    static boolean centralPath(String path) {
        if ("config/config.yaml".equals(path)) return true;
        return path.startsWith("config/environments/") || path.startsWith("config/tools/")
                || path.startsWith("config/toolgroups/") || path.startsWith("config/tool-groups/")
                || path.startsWith("config/dbhelpers/") || path.startsWith("config/mqhelpers/")
                || path.startsWith("config/httphelpers/") || path.startsWith("config/sshhelpers/");
    }

    /** The bounded, value-free source closure retained for central Config revisions. */
    static boolean centralSnapshotFile(String path) {
        String normalized = path.replace('\\', '/').toLowerCase(Locale.ROOT);
        // The reference index is inspection metadata, not an authorable Config category.
        return "config/source-references.yaml".equals(normalized)
                || centralPath(normalized) && centralReferencedTextExtension(normalized)
                || !excludedDirectory(normalized) && authorableCentralExtension(normalized);
    }

    static boolean centralSnapshotReferenceFile(String path) {
        String normalized = path.replace('\\', '/').toLowerCase(Locale.ROOT);
        return normalized.startsWith("config/") && !excludedDirectory(normalized)
                && centralReferencedTextExtension(normalized);
    }

    static boolean centralReferencedTextExtension(String path) {
        String value = path.toLowerCase(Locale.ROOT);
        int dot = value.lastIndexOf('.');
        return dot >= 0 && CENTRAL_REFERENCE_EXTENSIONS.contains(value.substring(dot + 1));
    }

    /** Directory traversal predicate paired with centralSnapshotFile. */
    static boolean centralSnapshotDirectory(String path) {
        String normalized = path.replace('\\', '/').toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) return true;
        if (excludedDirectory(normalized)) return false;
        if ("config".equals(normalized)) return true;
        for (String prefix : List.of("config/environments", "config/tools", "config/toolgroups",
                "config/tool-groups", "config/dbhelpers", "config/mqhelpers", "config/httphelpers",
                "config/sshhelpers")) {
            if (normalized.equals(prefix) || normalized.startsWith(prefix + "/")) return true;
        }
        return false;
    }

    static boolean excludedDirectory(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (!lower.equals("config") && !lower.startsWith("config/")) return true;
        for (String part : lower.split("/")) if (EXCLUDED_DIRECTORY_PARTS.contains(part)) return true;
        return false;
    }

    private static boolean authorableCentralExtension(String path) {
        if ("package.yaml".equals(path)) return false;
        int dot = path.lastIndexOf('.');
        if (dot < 0 || dot == path.length() - 1) return false;
        return TEXT_EXTENSIONS.contains(path.substring(dot + 1)) && centralPath(path);
    }
}
