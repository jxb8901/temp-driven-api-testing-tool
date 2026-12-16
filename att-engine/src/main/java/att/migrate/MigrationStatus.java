/* Author: Jeffrey + ChatGPT */
package att.migrate;

/** Per-resource migration disposition. */
public enum MigrationStatus {
    READY,
    CONVERTED,
    BLOCKED,
    OUT_OF_SCOPE
}
