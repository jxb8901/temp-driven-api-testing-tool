package att.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class JobOwnedSourceCapacityTest {
    @TempDir Path temp;

    @Test void physicallyPresentPublishedAndStagingTreesStayChargedUntilReclaimed() throws Exception {
        Path jobs = Files.createDirectories(temp.resolve("jobs"));
        Path existingJob = Files.createDirectories(jobs.resolve("J-EXISTING"));
        Path source = Files.createDirectories(existingJob.resolve("source/package"));
        Files.write(source.resolve("script.sh"), "abc".getBytes(StandardCharsets.UTF_8));
        Path staging = Files.createDirectories(existingJob.resolve(".source-stage-unfinished/package"));
        Files.write(staging.resolve("copy.sh"), "de".getBytes(StandardCharsets.UTF_8));
        Path incomingJob = Files.createDirectories(jobs.resolve("J-INCOMING"));

        try (JobOwnedSourceCapacity.Reservation ignored = JobOwnedSourceCapacity.reserve(
                jobs, incomingJob, 4, 1, 20, 4, 1, () -> 5)) {
            // Three retained bytes and two staging bytes count while still physically present.
        }
        assertEquals("ATT-JOB-SOURCE-CAPACITY", assertThrows(JobOwnedSourceCapacity.CapacityException.class,
                () -> JobOwnedSourceCapacity.reserve(jobs, incomingJob, 16, 1, 20, 4, 1, () -> 17)).code);

        Files.delete(staging.resolve("copy.sh"));
        Files.delete(staging);
        try (JobOwnedSourceCapacity.Reservation ignored = JobOwnedSourceCapacity.reserve(
                jobs, incomingJob, 16, 1, 20, 4, 1, () -> 17)) {
            // Only the published source tree remains charged after staging reclamation.
        }
    }

    @Test void incompleteOrUnknownSourceTreesFailAdmissionClosed() throws Exception {
        Path jobs = Files.createDirectories(temp.resolve("jobs-uncertain"));
        Path job = Files.createDirectories(jobs.resolve("J-UNCERTAIN"));
        Path stage = Files.createDirectories(job.resolve(".source-stage-uncertain"));
        Files.write(stage.resolve("visible.txt"), new byte[] { 1 });
        try { Files.createSymbolicLink(stage.resolve("external"), temp); }
        catch (UnsupportedOperationException | java.io.IOException | SecurityException unsupported) {
            Assumptions.assumeTrue(false, "Symbolic links are unavailable on this test filesystem");
        }
        Path incoming = Files.createDirectories(jobs.resolve("J-INCOMING"));

        assertEquals("ATT-JOB-SOURCE-CAPACITY-UNCERTAIN", assertThrows(JobOwnedSourceCapacity.CapacityException.class,
                () -> JobOwnedSourceCapacity.reserve(jobs, incoming, 0, 0, 20, 4, 0, () -> Long.MAX_VALUE)).code);
    }

    @Test void freeSpaceHeadroomIsRequiredForTheIncomingCapture() throws Exception {
        Path jobs = Files.createDirectories(temp.resolve("jobs-space"));
        Path job = Files.createDirectories(jobs.resolve("J-SPACE"));

        assertEquals("ATT-JOB-SOURCE-DISK-HEADROOM", assertThrows(JobOwnedSourceCapacity.CapacityException.class,
                () -> JobOwnedSourceCapacity.reserve(jobs, job, 10, 1, 20, 4, 5, () -> 14)).code);
    }
}
