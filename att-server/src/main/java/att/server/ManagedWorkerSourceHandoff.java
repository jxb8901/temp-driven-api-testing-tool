package att.server;

import java.io.IOException;
import java.util.Objects;

/**
 * Typed managed-source authority for one accepted Job. The handle is never a filesystem path,
 * and {@code sourceDigest} is the #449 logical selected-closure digest rather than a second
 * tree checksum.
 */
record ManagedWorkerSourceHandoff(String jobId, String handle, String sourceDigest) {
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
    }

    static ManagedWorkerSourceHandoff from(ManagedSourcePromotionStore.FinalizedCandidate candidate)
            throws IOException {
        Objects.requireNonNull(candidate, "finalized candidate");
        try {
            return new ManagedWorkerSourceHandoff(candidate.jobId(), candidate.handle(),
                    candidate.sourceDigest());
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Managed Worker handoff identity is invalid", invalid);
        }
    }
}
