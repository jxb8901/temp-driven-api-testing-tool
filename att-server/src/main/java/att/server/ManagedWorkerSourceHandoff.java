package att.server;

import java.io.IOException;
import java.util.Objects;

/**
 * Typed managed-source authority for one accepted Job. The handle is never a filesystem path,
 * and {@code sourceDigest} is the #449 logical selected-closure digest rather than a second
 * tree checksum. {@code filePlansSha256}/{@code filePlansSize} carry the durable approved
 * compiled-plan identity from promotion/ownership; dispatch must populate the Worker
 * request from this identity, never from a checksum recomputed over the payload.
 */
record ManagedWorkerSourceHandoff(String jobId, String handle, String sourceDigest,
                                  String filePlansSha256, long filePlansSize) {
    private static final String JOB_ID_PATTERN = "J[A-F0-9]{16}";
    private static final String HANDLE_PATTERN = "M[a-f0-9]{32}";
    private static final String DIGEST_PATTERN = "[a-f0-9]{64}";

    ManagedWorkerSourceHandoff {
        if (jobId == null || !jobId.matches(JOB_ID_PATTERN))
            throw new IllegalArgumentException("Managed Worker Job id is invalid");
        if (handle == null || !handle.matches(HANDLE_PATTERN))
            throw new IllegalArgumentException("Managed Worker handle is invalid");
        if (sourceDigest == null || !sourceDigest.matches(DIGEST_PATTERN))
            throw new IllegalArgumentException("Managed Worker source digest is invalid");
        boolean absent = filePlansSha256 == null && filePlansSize == -1L;
        boolean present = filePlansSha256 != null && filePlansSha256.matches(DIGEST_PATTERN)
                && filePlansSize >= 1 && filePlansSize <= 128L * 1024L * 1024L;
        if (!absent && !present)
            throw new IllegalArgumentException("Managed Worker file-plan identity is invalid");
    }

    static ManagedWorkerSourceHandoff from(ManagedSourcePromotionStore.FinalizedCandidate candidate)
            throws IOException {
        Objects.requireNonNull(candidate, "finalized candidate");
        try {
            return new ManagedWorkerSourceHandoff(candidate.jobId(), candidate.handle(),
                    candidate.sourceDigest(), candidate.filePlansSha256(), candidate.filePlansSize());
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Managed Worker handoff identity is invalid", invalid);
        }
    }
}
