package att.server.api.source;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import att.security.SecretProtection;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** Versioned, value-free contracts shared by live validation, immutable execution snapshots, and runtime guards. */
public final class SourceManagementContracts {
    public static final String CONTRACT_VERSION = "att-source-management/v1";

    private SourceManagementContracts() { }

    public enum Domain { PACKAGE_SOURCE, CENTRAL_RUNTIME_CONFIG }


    public enum RevisionKind {
        PACKAGE_REGISTRATION, PACKAGE_SOURCE, BUSINESS_SOURCE, CHANGE_SET, PACKAGE_MANIFEST,
        CONFIG_SOURCE, EFFECTIVE_CONFIG, ENVIRONMENT, ENGINE_SCHEMA, EXECUTION_REVISION, SCHEDULE_SNAPSHOT
    }

    /** A typed identity. The value is an opaque revision token or digest, never authored source. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class RevisionIdentity {
        @JsonProperty(access = JsonProperty.Access.READ_ONLY)
        public final String schemaVersion = "att-source-revision/v1";
        public final RevisionKind kind;
        public final String scopeId;
        public final String qualifier;
        public final String revision;

        @JsonCreator
        public RevisionIdentity(@JsonProperty("kind") RevisionKind kind,
                                @JsonProperty("scopeId") String scopeId,
                                @JsonProperty("qualifier") String qualifier,
                                @JsonProperty("revision") String revision) {
            if (kind == null) throw new IllegalArgumentException("revision kind is required");
            this.kind = kind;
            this.scopeId = requiredToken(scopeId, "scopeId", 160);
            this.qualifier = optionalToken(qualifier, "qualifier", 160);
            this.revision = requiredToken(revision, "revision", 160);
        }

        public static RevisionIdentity of(RevisionKind kind, String scopeId, String revision) {
            return new RevisionIdentity(kind, scopeId, null, revision);
        }
    }

    /** Keeps independently changing revisions distinct; absent identities remain absent. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class RevisionSet {
        @JsonProperty(access = JsonProperty.Access.READ_ONLY)
        public final String schemaVersion = "att-source-revision-set/v1";
        public final RevisionIdentity packageRegistration;
        /** Canonical Package-owned content identity. */
        public final RevisionIdentity packageSourceRevision;
        /** @deprecated Compatibility alias for packageSourceRevision. */
        @Deprecated
        public final RevisionIdentity businessSource;
        /** Execution-bound identity; never use it as the Package source edit revision. */
        public final RevisionIdentity executionRevisionDigest;
        public final RevisionIdentity changeSet;
        public final RevisionIdentity manifest;
        public final RevisionIdentity configSource;
        public final RevisionIdentity effectiveConfig;
        public final RevisionIdentity environment;
        public final RevisionIdentity engineSchema;
        public final RevisionIdentity scheduleSnapshot;

        public RevisionSet(RevisionIdentity packageRegistration, RevisionIdentity businessSource,
                           RevisionIdentity changeSet, RevisionIdentity manifest,
                           RevisionIdentity configSource, RevisionIdentity effectiveConfig,
                           RevisionIdentity environment, RevisionIdentity engineSchema,
                           RevisionIdentity scheduleSnapshot) {
            this(packageRegistration, businessSource, changeSet, manifest, configSource, effectiveConfig,
                    environment, engineSchema, scheduleSnapshot, null, null);
        }

        @JsonCreator
        public RevisionSet(@JsonProperty("packageRegistration") RevisionIdentity packageRegistration,
                           @JsonProperty("businessSource") RevisionIdentity businessSource,
                           @JsonProperty("changeSet") RevisionIdentity changeSet,
                           @JsonProperty("manifest") RevisionIdentity manifest,
                           @JsonProperty("configSource") RevisionIdentity configSource,
                           @JsonProperty("effectiveConfig") RevisionIdentity effectiveConfig,
                           @JsonProperty("environment") RevisionIdentity environment,
                           @JsonProperty("engineSchema") RevisionIdentity engineSchema,
                           @JsonProperty("scheduleSnapshot") RevisionIdentity scheduleSnapshot,
                           @JsonProperty("packageSourceRevision") RevisionIdentity packageSourceRevision,
                           @JsonProperty("executionRevisionDigest") RevisionIdentity executionRevisionDigest) {
            this.packageRegistration = requireKind(packageRegistration, RevisionKind.PACKAGE_REGISTRATION, "packageRegistration");
            RevisionIdentity legacyBusiness = requireKind(businessSource, RevisionKind.BUSINESS_SOURCE, "businessSource");
            RevisionIdentity packageSource = requireKind(packageSourceRevision, RevisionKind.PACKAGE_SOURCE, "packageSourceRevision");
            if (packageSource == null && legacyBusiness != null)
                packageSource = new RevisionIdentity(RevisionKind.PACKAGE_SOURCE, legacyBusiness.scopeId,
                        legacyBusiness.qualifier, legacyBusiness.revision);
            if (legacyBusiness == null && packageSource != null)
                legacyBusiness = new RevisionIdentity(RevisionKind.BUSINESS_SOURCE, packageSource.scopeId,
                        packageSource.qualifier, packageSource.revision);
            if (legacyBusiness != null && packageSource != null
                    && (!legacyBusiness.scopeId.equals(packageSource.scopeId)
                    || !java.util.Objects.equals(legacyBusiness.qualifier, packageSource.qualifier)
                    || !legacyBusiness.revision.equals(packageSource.revision)))
                throw new IllegalArgumentException("businessSource must match packageSourceRevision");
            this.packageSourceRevision = packageSource;
            this.businessSource = legacyBusiness;
            this.executionRevisionDigest = requireKind(executionRevisionDigest, RevisionKind.EXECUTION_REVISION,
                    "executionRevisionDigest");
            this.changeSet = requireKind(changeSet, RevisionKind.CHANGE_SET, "changeSet");
            this.manifest = requireKind(manifest, RevisionKind.PACKAGE_MANIFEST, "manifest");
            this.configSource = requireKind(configSource, RevisionKind.CONFIG_SOURCE, "configSource");
            this.effectiveConfig = requireKind(effectiveConfig, RevisionKind.EFFECTIVE_CONFIG, "effectiveConfig");
            this.environment = requireKind(environment, RevisionKind.ENVIRONMENT, "environment");
            this.engineSchema = requireKind(engineSchema, RevisionKind.ENGINE_SCHEMA, "engineSchema");
            this.scheduleSnapshot = requireKind(scheduleSnapshot, RevisionKind.SCHEDULE_SNAPSHOT, "scheduleSnapshot");
        }

        public static RevisionSet empty() {
            return new RevisionSet(null, null, null, null, null, null, null, null, null);
        }

        public List<RevisionIdentity> present() {
            List<RevisionIdentity> result = new ArrayList<RevisionIdentity>();
            for (RevisionIdentity value : Arrays.asList(packageRegistration, packageSourceRevision, businessSource, changeSet,
                    manifest, configSource, effectiveConfig, environment, engineSchema, executionRevisionDigest,
                    scheduleSnapshot))
                if (value != null) result.add(value);
            return Collections.unmodifiableList(result);
        }
    }

    public enum DependencyKind {
        PACKAGE_RESOURCE, MANIFEST, LOAD_OVERLAY, TESTDATA, FILE, TOOL, HELPER,
        ENVIRONMENT_BINDING, ENGINE_SCHEMA, SCHEDULE
    }

    public enum ReferenceCertainty { KNOWN, UNKNOWN }

    /** Logical dependency metadata only; never contains descriptor values, credentials, or file contents. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class DependencyReference {
        @JsonProperty(access = JsonProperty.Access.READ_ONLY)
        public final String schemaVersion = "att-source-dependency/v1";
        public final DependencyKind kind;
        public final String packageId;
        public final String environment;
        public final String logicalId;
        public final String canonicalPath;
        public final String sourceFingerprint;
        public final String relationship;
        public final String callSite;
        public final ReferenceCertainty certainty;

        @JsonCreator
        public DependencyReference(@JsonProperty("kind") DependencyKind kind,
                                   @JsonProperty("packageId") String packageId,
                                   @JsonProperty("environment") String environment,
                                   @JsonProperty("logicalId") String logicalId,
                                   @JsonProperty("canonicalPath") String canonicalPath,
                                   @JsonProperty("sourceFingerprint") String sourceFingerprint,
                                   @JsonProperty("relationship") String relationship,
                                   @JsonProperty("callSite") String callSite,
                                   @JsonProperty("certainty") ReferenceCertainty certainty) {
            if (kind == null || certainty == null) throw new IllegalArgumentException("dependency kind and certainty are required");
            this.kind = kind;
            this.packageId = optionalToken(packageId, "packageId", 160);
            this.environment = optionalToken(environment, "environment", 64);
            this.logicalId = optionalToken(logicalId, "logicalId", 512);
            this.canonicalPath = safeLogicalPath(canonicalPath);
            this.sourceFingerprint = optionalDigest(sourceFingerprint, "sourceFingerprint");
            this.relationship = optionalToken(relationship, "relationship", 160);
            this.callSite = optionalToken(callSite, "callSite", 512);
            this.certainty = certainty;
        }
    }

    public enum ValidationState { VALID, INVALID, INCOMPLETE }
    public enum Severity { ERROR, WARNING, INFO }

    /** Safe diagnostic fields suitable for a client or audit record. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class ValidationDiagnostic {
        public final String code;
        public final Severity severity;
        public final String logicalPath;
        public final String field;
        public final Integer line;
        public final String message;
        public final String remedy;

        @JsonCreator
        public ValidationDiagnostic(@JsonProperty("code") String code,
                                    @JsonProperty("severity") Severity severity,
                                    @JsonProperty("logicalPath") String logicalPath,
                                    @JsonProperty("field") String field,
                                    @JsonProperty("line") Integer line,
                                    @JsonProperty("message") String message,
                                    @JsonProperty("remedy") String remedy) {
            if (severity == null) throw new IllegalArgumentException("diagnostic severity is required");
            this.code = safeCode(code);
            this.severity = severity;
            this.logicalPath = safeLogicalPath(logicalPath);
            this.field = optionalToken(field, "field", 512);
            this.line = line == null || line.intValue() < 1 ? null : line;
            this.message = safeText(message, 512);
            this.remedy = safeText(remedy, 512);
        }
    }

    /** Result of whole-candidate validation, including independently typed revision provenance. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class CandidateValidation {
        @JsonProperty(access = JsonProperty.Access.READ_ONLY)
        public final String schemaVersion = "att-source-candidate-validation/v1";
        public final Domain domain;
        public final String scopeId;
        public final ValidationState state;
        /** False when bounds or unresolved dependencies prevented whole-candidate coverage. */
        public final boolean coverageComplete;
        public final boolean executionEligible;
        public final String validationFingerprint;
        public final RevisionSet revisions;
        public final List<DependencyReference> dependencies;
        public final List<ValidationDiagnostic> diagnostics;

        public CandidateValidation(Domain domain, String scopeId, ValidationState state,
                                   boolean executionEligible, String validationFingerprint,
                                   RevisionSet revisions, List<DependencyReference> dependencies,
                                   List<ValidationDiagnostic> diagnostics) {
            this(domain, scopeId, state, state != ValidationState.INCOMPLETE, executionEligible,
                    validationFingerprint, revisions, dependencies, diagnostics);
        }

        @JsonCreator
        public CandidateValidation(@JsonProperty("domain") Domain domain,
                                   @JsonProperty("scopeId") String scopeId,
                                   @JsonProperty("state") ValidationState state,
                                   @JsonProperty("coverageComplete") boolean coverageComplete,
                                   @JsonProperty("executionEligible") boolean executionEligible,
                                   @JsonProperty("validationFingerprint") String validationFingerprint,
                                   @JsonProperty("revisions") RevisionSet revisions,
                                   @JsonProperty("dependencies") List<DependencyReference> dependencies,
                                   @JsonProperty("diagnostics") List<ValidationDiagnostic> diagnostics) {
            if (domain == null || state == null || revisions == null)
                throw new IllegalArgumentException("candidate validation domain, state, and revisions are required");
            this.domain = domain;
            this.scopeId = requiredToken(scopeId, "scopeId", 160);
            this.state = state;
            this.coverageComplete = coverageComplete;
            this.executionEligible = executionEligible && state == ValidationState.VALID;
            this.validationFingerprint = optionalDigest(validationFingerprint, "validationFingerprint");
            this.revisions = revisions;
            this.dependencies = immutable(dependencies);
            this.diagnostics = immutable(diagnostics);
        }
    }

    public enum ResolutionOrigin { REQUEST, PACKAGE_MANIFEST, ENVIRONMENT_PROFILE, GLOBAL_CONFIG, RUNTIME_DEFAULT, UNKNOWN }

    /** Safe effective Config projection for validation and execution review; no endpoint or credential values are exposed. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class EffectiveResolution {
        @JsonProperty(access = JsonProperty.Access.READ_ONLY)
        public final String schemaVersion = "att-effective-resolution/v1";
        public final String packageId;
        public final String environment;
        public final String effectiveFingerprint;
        public final boolean complete;
        public final RevisionSet revisions;
        public final Map<String, ResolutionOrigin> origins;
        /** Hashes of normalized effective fields and descriptor semantics; never contains resolved values. */
        public final Map<String, String> semanticFingerprints;
        public final List<DependencyReference> bindings;
        public final List<DependencyReference> dependencies;
        public final List<ValidationDiagnostic> diagnostics;

        public EffectiveResolution(String packageId, String environment, String effectiveFingerprint,
                                   boolean complete, RevisionSet revisions,
                                   Map<String, ResolutionOrigin> origins,
                                   List<DependencyReference> bindings,
                                   List<DependencyReference> dependencies,
                                   List<ValidationDiagnostic> diagnostics) {
            this(packageId, environment, effectiveFingerprint, complete, revisions, origins,
                    Collections.<String, String>emptyMap(), bindings, dependencies, diagnostics);
        }

        @JsonCreator
        public EffectiveResolution(@JsonProperty("packageId") String packageId,
                                   @JsonProperty("environment") String environment,
                                   @JsonProperty("effectiveFingerprint") String effectiveFingerprint,
                                   @JsonProperty("complete") boolean complete,
                                   @JsonProperty("revisions") RevisionSet revisions,
                                   @JsonProperty("origins") Map<String, ResolutionOrigin> origins,
                                   @JsonProperty("semanticFingerprints") Map<String, String> semanticFingerprints,
                                   @JsonProperty("bindings") List<DependencyReference> bindings,
                                   @JsonProperty("dependencies") List<DependencyReference> dependencies,
                                   @JsonProperty("diagnostics") List<ValidationDiagnostic> diagnostics) {
            this.packageId = requiredToken(packageId, "packageId", 160);
            this.environment = requiredToken(environment, "environment", 64);
            this.effectiveFingerprint = optionalDigest(effectiveFingerprint, "effectiveFingerprint");
            this.complete = complete;
            this.revisions = revisions == null ? RevisionSet.empty() : revisions;
            this.origins = immutableMap(origins);
            this.semanticFingerprints = immutableStringMap(semanticFingerprints);
            this.bindings = immutable(bindings);
            this.dependencies = immutable(dependencies);
            this.diagnostics = immutable(diagnostics);
        }
    }

    /** Exact immutable bytes paired with their identity. Digests alone cannot construct this value. */
    public static final class VersionedSourceBytes {
        public final String schemaVersion = "att-versioned-source-bytes/v1";
        public final RevisionIdentity sourceRevision;
        public final String logicalPath;
        public final String sha256;
        private final byte[] bytes;

        public VersionedSourceBytes(RevisionIdentity sourceRevision, String logicalPath, String sha256, byte[] bytes) {
            if (sourceRevision == null || bytes == null) throw new IllegalArgumentException("source identity and bytes are required");
            this.sourceRevision = sourceRevision;
            this.logicalPath = safeLogicalPath(logicalPath);
            this.sha256 = requiredDigest(sha256, "sha256");
            if (!this.sha256.equals(digest(bytes))) throw new IllegalArgumentException("sha256 does not identify the supplied source bytes");
            this.bytes = bytes.clone();
        }

        public byte[] bytes() { return bytes.clone(); }
        public int length() { return bytes.length; }
    }

    public static final class SourceLeaseRequest {
        public final String packageId;
        public final String environment;
        public final RevisionSet expectedRevisions;
        public final List<String> logicalPaths;
        public final List<String> packageLogicalPaths;
        public final List<String> configLogicalPaths;
        public final String ownerReference;
        public final boolean legacyUnscopedPaths;

        public SourceLeaseRequest(String packageId, String environment, RevisionSet expectedRevisions,
                                  List<String> logicalPaths, String ownerReference) {
            // Preserve the legacy contract: the former single path list applied to both source trees.
            this(packageId, environment, expectedRevisions, logicalPaths, logicalPaths, ownerReference, true);
        }

        public SourceLeaseRequest(String packageId, String environment, RevisionSet expectedRevisions,
                                  List<String> packageLogicalPaths, List<String> configLogicalPaths,
                                  String ownerReference) {
            this(packageId, environment, expectedRevisions, packageLogicalPaths, configLogicalPaths, ownerReference, false);
        }

        private SourceLeaseRequest(String packageId, String environment, RevisionSet expectedRevisions,
                                   List<String> packageLogicalPaths, List<String> configLogicalPaths,
                                   String ownerReference, boolean legacyUnscopedPaths) {
            this.packageId = optionalToken(packageId, "packageId", 160);
            this.environment = optionalToken(environment, "environment", 64);
            this.expectedRevisions = expectedRevisions == null ? RevisionSet.empty() : expectedRevisions;
            this.packageLogicalPaths = immutableLogicalPaths(packageLogicalPaths);
            this.configLogicalPaths = immutableLogicalPaths(configLogicalPaths);
            LinkedHashSet<String> paths = new LinkedHashSet<String>(this.packageLogicalPaths);
            paths.addAll(this.configLogicalPaths);
            this.logicalPaths = Collections.unmodifiableList(new ArrayList<String>(paths));
            this.ownerReference = requiredToken(ownerReference, "ownerReference", 160);
            this.legacyUnscopedPaths = legacyUnscopedPaths;
        }

        private static List<String> immutableLogicalPaths(List<String> paths) {
            LinkedHashSet<String> values = new LinkedHashSet<String>();
            if (paths != null) for (String path : paths) values.add(requiredLogicalPath(path));
            return Collections.unmodifiableList(new ArrayList<String>(values));
        }
    }

    public interface SourceLease extends AutoCloseable {
        String leaseId();
        RevisionSet revisions();
        VersionedSourceBytes read(String logicalPath) throws IOException;
        SourceLease retain(String ownerReference) throws IOException;
        @Override void close();
    }

    /** A source revision fence used when the draft is reviewed, committed, or accepted for execution. */
    public interface ImmutableSourceClosureStore {
        SourceLease acquire(SourceLeaseRequest request) throws IOException, StaleSourceException;
        void release(String leaseId, String ownerReference) throws IOException;
        void retire(RevisionIdentity revision) throws IOException;
    }

    public static final class StaleSourceException extends IOException {
        public final String code = "ATT-SOURCE-REVISION-STALE";
        public StaleSourceException() { super("The requested source revision is stale"); }
        public StaleSourceException(Throwable cause) { super("The requested source revision is stale", cause); }
    }

    public enum ActivationState { ACTIVE, PENDING, FAILED, UNAVAILABLE }

    /** Published and active revisions are separate because activation can fail after source commit. */
    public static final class ActivationStatus {
        public final String schemaVersion = "att-source-activation-status/v1";
        public final String scopeId;
        public final RevisionIdentity publishedRevision;
        public final RevisionIdentity activeRevision;
        public final ActivationState state;
        public final String failureCode;

        public ActivationStatus(String scopeId, RevisionIdentity publishedRevision,
                                RevisionIdentity activeRevision, ActivationState state, String failureCode) {
            this.scopeId = requiredToken(scopeId, "scopeId", 160);
            this.publishedRevision = publishedRevision;
            this.activeRevision = activeRevision;
            if (state == null) throw new IllegalArgumentException("activation state is required");
            this.state = state;
            this.failureCode = failureCode == null ? null : safeCode(failureCode);
        }
    }

    public static final class InvalidationScope {
        public final String packageId;
        public final String environment;
        public final List<String> resourceKinds;

        public InvalidationScope(String packageId, String environment, List<String> resourceKinds) {
            this.packageId = optionalToken(packageId, "packageId", 160);
            this.environment = optionalToken(environment, "environment", 64);
            List<String> values = new ArrayList<String>();
            if (resourceKinds != null) for (String value : resourceKinds) values.add(requiredToken(value, "resourceKind", 64));
            this.resourceKinds = Collections.unmodifiableList(values);
        }
    }

    private static RevisionIdentity requireKind(RevisionIdentity value, RevisionKind expected, String field) {
        if (value != null && value.kind != expected) throw new IllegalArgumentException(field + " must be " + expected);
        return value;
    }

    private static <T> List<T> immutable(List<T> values) {
        if (values == null || values.isEmpty()) return Collections.emptyList();
        return Collections.unmodifiableList(new ArrayList<T>(values));
    }

    private static Map<String, ResolutionOrigin> immutableMap(Map<String, ResolutionOrigin> values) {
        if (values == null || values.isEmpty()) return Collections.emptyMap();
        Map<String, ResolutionOrigin> copy = new LinkedHashMap<String, ResolutionOrigin>();
        for (Map.Entry<String, ResolutionOrigin> entry : values.entrySet()) {
            String key = requiredToken(entry.getKey(), "origin path", 512);
            if (entry.getValue() == null) throw new IllegalArgumentException("origin value is required");
            copy.put(key, entry.getValue());
        }
        return Collections.unmodifiableMap(copy);
    }

    private static Map<String, String> immutableStringMap(Map<String, String> values) {
        if (values == null || values.isEmpty()) return Collections.emptyMap();
        Map<String, String> copy = new LinkedHashMap<String, String>();
        for (Map.Entry<String, String> entry : values.entrySet())
            copy.put(requiredToken(entry.getKey(), "semantic field", 512),
                    requiredDigest(entry.getValue(), "semantic fingerprint"));
        return Collections.unmodifiableMap(copy);
    }

    private static String requiredToken(String value, String field, int max) {
        String checked = optionalToken(value, field, max);
        if (checked == null) throw new IllegalArgumentException(field + " is required");
        return checked;
    }

    private static String optionalToken(String value, String field, int max) {
        if (value == null) return null;
        String checked = value.trim();
        if (checked.isEmpty() || checked.length() > max || checked.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException(field + " is invalid");
        return checked;
    }

    private static String requiredDigest(String value, String field) {
        if (value == null || !value.matches("[a-f0-9]{64}")) throw new IllegalArgumentException(field + " must be a SHA-256 digest");
        return value;
    }

    private static String digest(byte[] value) {
        try {
            byte[] hashed = java.security.MessageDigest.getInstance("SHA-256").digest(value);
            StringBuilder result = new StringBuilder(hashed.length * 2);
            for (byte item : hashed) result.append(String.format("%02x", item & 255));
            return result.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static String optionalDigest(String value, String field) {
        return value == null ? null : requiredDigest(value, field);
    }

    private static String safeCode(String value) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}"))
            throw new IllegalArgumentException("diagnostic code is invalid");
        return value;
    }

    private static String safeLogicalPath(String value) {
        if (value == null) return null;
        return requiredLogicalPath(value);
    }

    private static String requiredLogicalPath(String value) {
        String path = requiredToken(value, "logicalPath", 1024).replace('\\', '/');
        if (path.startsWith("/") || path.matches("^[A-Za-z]:.*") || path.contains("//"))
            throw new IllegalArgumentException("logicalPath must be canonical and package-relative");
        for (String segment : path.split("/")) if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment))
            throw new IllegalArgumentException("logicalPath must be canonical and package-relative");
        return path;
    }

    private static String safeText(String value, int max) {
        if (value == null) return null;
        String safe = att.server.api.internal.DiagnosticSanitizer.redactAbsolutePaths(SecretProtection.text(value));
        if (safe.length() > max) safe = safe.substring(0, max);
        return safe;
    }
}
