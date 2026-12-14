package att.server;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CentralSourceSnapshotPolicyTest {
    @Test void keepsBoundedRevisionLimits() {
        assertEquals(20000, CentralSourceSnapshotPolicy.MAX_REVISION_FILES);
        assertEquals(512L * 1024L * 1024L, CentralSourceSnapshotPolicy.MAX_REVISION_BYTES);
        assertEquals(64L * 1024L * 1024L, CentralSourceSnapshotPolicy.MAX_REVISION_FILE_BYTES);
    }

    @Test void keepsCentralSnapshotAndReferenceBoundaries() {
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
        // These cases lock the normalization and exclusion boundaries used by source revision capture.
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

}
