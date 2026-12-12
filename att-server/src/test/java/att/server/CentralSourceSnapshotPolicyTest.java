package att.server;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CentralSourceSnapshotPolicyTest {
    @Test void keepsRevisionLimitsAndChangeSetCompatibilityAliases() {
        assertEquals(20000, CentralSourceSnapshotPolicy.MAX_REVISION_FILES);
        assertEquals(512L * 1024L * 1024L, CentralSourceSnapshotPolicy.MAX_REVISION_BYTES);
        assertEquals(64L * 1024L * 1024L, CentralSourceSnapshotPolicy.MAX_REVISION_FILE_BYTES);
        assertEquals(CentralSourceSnapshotPolicy.MAX_REVISION_FILES, ChangeSetPublisher.MAX_REVISION_FILES);
        assertEquals(CentralSourceSnapshotPolicy.MAX_REVISION_BYTES, ChangeSetPublisher.MAX_REVISION_BYTES);
        assertEquals(CentralSourceSnapshotPolicy.MAX_REVISION_FILE_BYTES, ChangeSetPublisher.MAX_REVISION_FILE_BYTES);
    }

    @Test void keepsCentralSnapshotAndAuthoringBoundaries() {
        assertTrue(CentralSourceSnapshotPolicy.centralPath("config/config.yaml"));
        assertFalse(CentralSourceSnapshotPolicy.centralPath("config/source-references.yaml"),
                "inspection metadata remains outside the authorable central Config paths");
        assertTrue(CentralSourceSnapshotPolicy.centralSnapshotFile("config/source-references.yaml"));
        assertTrue(CentralSourceSnapshotPolicy.centralSnapshotReferenceFile("config/tools/runner.sh"));
        assertFalse(CentralSourceSnapshotPolicy.centralSnapshotReferenceFile("config/schemas/private.json"));
        assertTrue(CentralSourceSnapshotPolicy.centralSnapshotFile("CONFIG\\TOOLS\\runner.PY"));
        assertTrue(CentralSourceSnapshotPolicy.centralSnapshotDirectory(""));
        assertTrue(CentralSourceSnapshotPolicy.centralSnapshotDirectory("config/tools"));
        assertFalse(CentralSourceSnapshotPolicy.centralSnapshotDirectory("config/schemas"));
        assertFalse(CentralSourceSnapshotPolicy.centralSnapshotDirectory("output"));
    }

    @Test void preservesPreExtractionNestedExclusionWorkbookAndNormalizationOutcomes() {
        // These expected outcomes come from the original ChangeSetPublisher predicates,
        // independent of the compatibility-delegate equivalence test below.
        assertFalse(CentralSourceSnapshotPolicy.centralSnapshotDirectory("config/tools/team/private"));
        assertFalse(CentralSourceSnapshotPolicy.centralSnapshotDirectory("config/environments/prod/secrets"));
        assertFalse(CentralSourceSnapshotPolicy.centralSnapshotDirectory("config/tools/team/.git"));
        assertFalse(CentralSourceSnapshotPolicy.centralSnapshotReferenceFile(
                "config/tools/team/private/credentials.yaml"));
        assertFalse(CentralSourceSnapshotPolicy.centralSnapshotReferenceFile(
                "config/environments/prod/security/policy.json"));

        assertTrue(CentralSourceSnapshotPolicy.centralSnapshotFile("config/tools/workbooks/settlement.xlsx"));
        assertTrue(CentralSourceSnapshotPolicy.centralSnapshotFile("config/tools/workbooks/settlement.xls"));
        assertFalse(CentralSourceSnapshotPolicy.centralSnapshotReferenceFile("config/tools/workbooks/settlement.xlsx"));
        assertFalse(CentralSourceSnapshotPolicy.centralSnapshotReferenceFile("config/tools/workbooks/settlement.xls"));

        assertTrue(CentralSourceSnapshotPolicy.centralPath("config/tools/runner.py"));
        assertFalse(CentralSourceSnapshotPolicy.centralPath("CONFIG/TOOLS/runner.py"));
        assertTrue(CentralSourceSnapshotPolicy.centralSnapshotFile("CONFIG\\TOOLS\\runner.PY"));
        assertTrue(CentralSourceSnapshotPolicy.centralSnapshotReferenceFile("CONFIG\\TOOLS\\runner.PY"));
        assertFalse(CentralSourceSnapshotPolicy.centralSnapshotDirectory("CONFIG\\TOOLS\\team\\logs"));
        assertTrue(CentralSourceSnapshotPolicy.centralSnapshotDirectory("CONFIG\\TOOLS\\team"));
        assertTrue(CentralSourceSnapshotPolicy.centralReferencedTextExtension("runner.PY"));
        assertFalse(CentralSourceSnapshotPolicy.centralReferencedTextExtension("settlement.XLSX"));
    }

    @Test void existingChangeSetEntryPointsDelegateWithoutChangingTheirResults() {
        List<String> paths = List.of("", "config", "config/config.yaml", "config/source-references.yaml",
                "config/tools/runner.sh", "config/schemas/private.json", "CONFIG\\TOOLS\\runner.PY",
                "output/server.log", "att-server.yaml");
        for (String path : paths) {
            assertEquals(CentralSourceSnapshotPolicy.centralPath(path), ChangeSetPublisher.centralPath(path), path);
            assertEquals(CentralSourceSnapshotPolicy.centralSnapshotFile(path), ChangeSetPublisher.centralSnapshotFile(path), path);
            assertEquals(CentralSourceSnapshotPolicy.centralSnapshotReferenceFile(path),
                    ChangeSetPublisher.centralSnapshotReferenceFile(path), path);
            assertEquals(CentralSourceSnapshotPolicy.centralSnapshotDirectory(path),
                    ChangeSetPublisher.centralSnapshotDirectory(path), path);
            assertEquals(CentralSourceSnapshotPolicy.centralReferencedTextExtension(path),
                    ChangeSetPublisher.centralReferencedTextExtension(path), path);
        }
    }
}
