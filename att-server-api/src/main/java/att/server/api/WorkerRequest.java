package att.server.api;

import java.util.List;
import java.util.Map;
import att.server.api.source.SourceManagementContracts.RevisionSet;

/** Versioned wire request. Paths are interpreted relative to packageRoot when not absolute. */
public class WorkerRequest {
    /** Protocol used for ordinary Worker requests. */
    public static final String PROTOCOL_V1 = "att-worker/v1";
    /** Fail-closed protocol required when the Server supplies an accepted source snapshot. */
    public static final String SOURCE_SNAPSHOT_PROTOCOL = "att-worker/v2";
    /** Direct Worker access to one durably owned managed source tree. */
    public static final String MANAGED_SOURCE_PROTOCOL = "att-worker/v3";
    /** Direct Worker access to the immutable source tree owned by this Job. */
    public static final String JOB_OWNED_SOURCE_PROTOCOL = "att-worker/v4";
    /** Internal one-shot prewarm envelope. The Server overwrites caller values. */
    public Map<String,String> executionEnvironment;
    /** Trusted Server policy, snapshotted for each new Job. */
    public Integer liveOutputMaxEntryChars;
    public Integer liveOutputMaxEntryLines;
    public String protocolVersion;
    public String jobId;
    /** API request correlation for protected Worker diagnostics; never returned in public summaries. */
    public String requestId;
    /** Read-only source provenance for correlated Worker validation diagnostics. */
    public String inspectionSourceRole;
    /** Source revision identity/digest when the Server already has it. */
    public String inspectionSourceRevision;
    public String command;
    /** Optional RUN diagnostic detail; null preserves legacy event behavior. */
    public Boolean diagnosticMode;
    public String packageRoot;
    public String config;
    /** Internal archive path for the v2 snapshot protocol; absent for v4 Job-owned trees. */
    public String sourceSnapshotArchivePath;
    /** SHA-256 of the v2 source archive; absent for v4 Job-owned trees. */
    public String sourceSnapshotArchiveSha256;
    /** Server-materialized immutable source tree for v2 or this Job's captured tree for v4. */
    public String sourceSnapshotDirectory;
    /** Config path relative to the Config namespace root inside sourceSnapshotDirectory. */
    public String sourceSnapshotConfigPath;
    /** Internal opaque managed-source handle. Never accepted from a public request body. */
    public String managedSourceHandle;
    /** Internal #449 logical source digest paired with {@code managedSourceHandle}. */
    public String managedSourceDigest;
    /** SHA-256 of the approved File-expression plans stored beside the owned source tree. */
    public String managedFilePlansSha256;
    public String environment;
    /** Internal Server-approved value-free configuration snapshot. */
    public Map<String,Object> configurationProvenance;
    public String registeredPackageId;
    /** Internal identity for the trusted Package Registry snapshot used by this inspection. */
    public String packageRegistryRevision;
    /** In-memory live-source refresh epoch; never supplied by public request bodies or persisted. */
    public String inspectionCacheEpoch;
    public String outputDirectory;
    public String runId;
    public String debugId;
    public Map<String,Object> target;
    public String scenario;
    public Map<String,Object> inlineLoadScenario;
    public List<String> suites;
    public String suiteDirectory;
    public List<String> caseIds;
    /** Server-validated native RUN selector; never accepted directly from public /jobs/run requests. */
    public String nativeCaseDefinitionId;
    /** Definition-local Case IDs selected by a validated att-execution/v2 draft. */
    public List<String> nativeResolvedCaseIds;
    /** Exact package-relative testcase.yaml frozen by draft validation and included in the accepted source closure. */
    public String nativeCaseSourcePath;
    /** Server-validated implicit Suite selectors; public callers cannot set these Worker fields directly. */
    public List<String> nativeSuiteDefinitionIds;
    public List<String> nativeSuiteQualifiedCaseIds;
    public List<String> nativeSuiteTags;
    public List<String> nativeSuiteExcludeTags;
    public Boolean nativeSuiteAll;
    /** Source Job/run and exact failed Qualified Case IDs frozen by Native Suite draft validation. */
    public Map<String,Object> nativeSuiteRetry;
    /** Exact package-relative Definition sources frozen by Suite draft validation, keyed by Definition ID. */
    public Map<String,String> nativeSuiteSourcePaths;
    public List<String> tags;
    public List<String> excludeTags;
    public Boolean all;
    public Boolean rerunFailed;
    public Boolean dryRun;
    public Boolean failFast;
    public String validationScope;
    /** Server policy filter for installation-wide, profile-aware static validation. */
    public List<String> validationAllowedEnvironments;
    public String debugInput;
    public Map<String,Object> inlineDebugInput;
    public Map<String,Object> inlineLoadInput;
    public String loadModel;
    public Map<String,Object> loadOverrides;
    public Map<String,Object> workloadExecution;
    public List<String> quickLoadTestdata;
    public Boolean unsafeFailureDetails;
    public Map<String,String> load;
    public List<String> overrides;
    /** Internal, bounded private Manifest candidate for source validation; never an execution overlay. */
    public String packageManifestSource;
    public String inspectionAction;
    public String inspectionType;
    /** Internal Server-to-Worker Engine operation. Public request handlers never copy caller values here. */
    public String sourceOperation;
    /** Private Server-created directory used only for bounded inspection artifact handoff. */
    public String sourceOperationArtifactDirectory;
    public String sourceOperationPackageId;
    public String sourceOperationEnvironment;
    public RevisionSet sourceOperationRevisions;
    public String sourceOperationValidationFingerprint;
    public String sourceOperationExpectedExecutionRevisionDigest;
    public String sourceOperationExpectedSchemaRegistryDigest;
    public String sourceOperationExpectedManifestDigest;
    /** EffectiveExecutionConfig identity from the pinned Server admission snapshot. */
    public String sourceOperationExpectedConfigurationIdentity;
    /** SourceCandidateValidator semantic effective fingerprint when already approved. */
    public String sourceOperationExpectedEffectiveFingerprint;
    public String sourceOperationBaselineConfigPath;
    public String sourceOperationWorkbookPath;
    /** Selection-only copies; never include request payloads or credentials. */
    public List<WorkerRequest> sourceExecutionSelections;
    public String sourceOperationLoadScenarioPath;
    public Map<String,Object> sourceOperationInlineLoadScenario;
    public String inspectionEnvironment;
    public String inspectionOtherEnvironment;
    public String inspectionSection;
    public Boolean inspectionIncludeInherited;
    public Boolean inspectionIncludeAllFields;
    public Boolean inspectionSharedConfiguration;
    public String inspectionPath;
    public String inspectionOrigin;
    /** Server-issued token for a Configuration-source file reference. */
    public String inspectionReferenceId;
    public String inspectionResourceId;
    public String inspectionTargetId;
    public String draftResourceId;
    /** Retained for decoding older private Worker requests; no Worker dispatch accepts authoring-source. */
    @Deprecated
    public String authoringSourceKind;
    @Deprecated
    public String authoringResourceType;
    @Deprecated
    public String authoringSourceSelector;
    public String inspectionQuery;
    public String inspectionSort;
    public String inspectionDirection;
    /** Bounded editor-owned Test Case YAML used only by the read-only native-case preview inspection. */
    public String nativeCasePreviewSource;
    public Integer inspectionOffset;
    public Integer inspectionLimit;
    /** Canonical execution-bound revision identity. For managed v3 it is the approved mounted source digest. */
    public String expectedExecutionRevisionDigest;
    /** @deprecated Legacy alias for expectedExecutionRevisionDigest. */
    @Deprecated
    public String expectedRevisionDigest;
    /** Server-computed identity for the matching Local Runtime's embedded schemas. */
    public String expectedSchemaRegistryDigest;
    public List<String> safeTextSources;
    /** Exact canonical external script files approved by the Server for this package. */
    public List<String> externalTextSources;
    /** Canonical roots against which externalTextSources are independently checked. */
    public List<String> externalSourceRoots;
    public Integer maxSourceBytes;
    public Integer maxResponseBytes;
    public Boolean sourceBrowsingEnabled;
    public String sourceBrowsingPolicy;
    public List<String> sourceDenyGlobs;
    public Boolean redactionEnabled;
    public List<String> sensitivePaths;
    public List<String> sensitiveFieldPatterns;

    /**
     * Resolves old and new wire fields to one execution identity. Keeping the legacy field populated
     * lets this request remain readable by older Worker binaries during rolling upgrades.
     */
    public void normalizeExpectedExecutionRevisionDigest() {
        if (expectedExecutionRevisionDigest != null && expectedRevisionDigest != null
                && !expectedExecutionRevisionDigest.equals(expectedRevisionDigest))
            throw new IllegalArgumentException("Worker execution revision fields disagree");
        String revision = expectedExecutionRevisionDigest != null
                ? expectedExecutionRevisionDigest : expectedRevisionDigest;
        expectedExecutionRevisionDigest = revision;
        expectedRevisionDigest = revision;
    }

    public void setExpectedExecutionRevisionDigest(String revision) {
        expectedExecutionRevisionDigest = revision;
        expectedRevisionDigest = revision;
    }
}
