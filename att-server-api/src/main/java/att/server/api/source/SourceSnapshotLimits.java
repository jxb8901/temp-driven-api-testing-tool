package att.server.api.source;

/** Shared byte limits for immutable Worker source snapshot metadata. */
public final class SourceSnapshotLimits {
    public static final int MAX_METADATA_BYTES = 1024 * 1024;

    private SourceSnapshotLimits() { }
}
