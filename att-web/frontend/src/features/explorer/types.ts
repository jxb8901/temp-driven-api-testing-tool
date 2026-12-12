import type { ResourceRoute, ValidationScope } from '../../router';
export type ResourceType = 'case' | 'template' | 'flow' | 'tool';
export type DebugResourceType = Exclude<ResourceType, 'case'>;
export type JsonPrimitive = string | number | boolean | null;
export type JsonValue = JsonPrimitive | JsonValue[] | { [key: string]: JsonValue };
export type JsonObject = Record<string, JsonValue>;

export interface ResourceIdentity {
  packageId: string;
  type: ResourceType;
  resourceId: string;
}

export interface ResourceSummary {
  type: ResourceType;
  resourceId: string;
  logicalId?: string;
  name?: string;
  description?: string;
  state?: string;
  metadataState?: 'available' | 'invalid';
  executionReadiness?: {
    state: 'not-validated' | 'dependency-unresolved' | 'invalid';
    environment?: string;
    diagnostics?: Diagnostic[];
    diagnosticsTruncated?: boolean;
  };
  sourceAvailable?: boolean;
  sourceReason?: string | null;
  sourceKind?: 'script-backed' | 'call-backed' | 'built-in-virtual' | 'configured-command' | string;
  redactionEnabled?: boolean;
  sourcePath?: string;
  diagnostics?: Diagnostic[];
  provenance?: { suite?: string; [key: string]: unknown };
  tags?: string[];
  references?: ResourceReference[];
  referencedBy?: ResourceReference[];
  fileDependenciesTruncated?: boolean;
}

export interface ResourceReference {
  /** `file` is a dependency/source category, never a runnable ResourceType. */
  type?: ResourceType | 'file';
  resourceId?: string;
  logicalId?: string;
  name?: string;
  resolution?: string;
  targetKind?: string;
  callSite?: Record<string, unknown>;
  callSites?: Array<Record<string, unknown>>;
  available?: boolean;
  reason?: string;
  referenceId?: string;
  originPath?: string;
}

export interface Diagnostic {
  code?: string;
  summary?: string;
  resourceId?: string;
  field?: string;
  environmentVariable?: string;
  descriptor?: string;
  remediation?: string;
}

export interface ResourcePage {
  items: ResourceSummary[];
  total: number;
  nextCursor?: string | null;
  diagnostics?: Diagnostic[];
}

export interface PackageFileIndexUse {
  type: 'template' | 'flow';
  resourceId: string;
  label: string;
  referenceId?: string;
  originPath?: string;
  available: boolean;
  reason?: string;
  resolution?: string;
  callSites: Array<{ kind?: string; resourceId?: string; actionId?: string; [key: string]: unknown }>;
}

export interface PackageFileIndexItem {
  path: string;
  available: boolean;
  reason?: string;
  uses: PackageFileIndexUse[];
}

export interface PackageFileIndexPage {
  items: PackageFileIndexItem[];
  total: number;
  nextCursor?: string | null;
  packageRevision: string;
  coverage: {
    state: 'COMPLETE' | 'PARTIAL' | string;
    complete: boolean;
    resourcesScanned: number;
    resourcesIncomplete: number;
    referenceSetsTruncated: number;
    filesTruncated?: boolean;
  };
}

export interface ResourceDetail {
  resource: ResourceSummary;
  definition?: JsonValue;
  /** Present when numeric action keys need an explicit order across JSON parsing. */
  actionOrder?: string[];
  diagnostics?: Diagnostic[];
}

export interface SourceProjection {
  available: boolean;
  text?: string;
  format?: string;
  logicalPath?: string;
  reason?: string;
  projectionKind?: 'original' | 'sanitized' | string;
  redacted?: boolean;
  fileReferences?: SafeSourceFileReference[];
  fileReferencesTruncated?: boolean;
  fileReferencesUnavailable?: boolean;
}

export interface SafeSourceFileReference {
  referenceId: string;
  logicalPath: string;
  available?: boolean;
}

export interface ResourceSourceReference {
  type: ResourceIdentity['type'];
  resourceId: string;
  referenceId: string;
  returnTab?: 'definition' | 'source' | 'relations';
  actionId?: string;
}

export interface EnvironmentProfile {
  name: string;
  state?: string;
  default?: boolean;
}

export interface ConfigurationField {
  state: 'visible' | 'hidden' | 'missing' | 'unavailable' | string;
  value?: JsonValue;
  origin?: string;
}

export interface ConfigurationComparisonField {
  path: string;
  source?: string;
  left: ConfigurationField;
  right: ConfigurationField;
  change: string;
}

export interface ConfigurationEntry {
  id: string;
  source?: string;
  generated?: boolean;
  fields?: Record<string, ConfigurationField>;
  entries?: ConfigurationEntry[];
  references?: ResourceReference[];
}

export interface ConfigurationSection {
  id: string;
  title?: string;
  entryCount?: number;
  root?: { entryCount?: number };
  profiles?: Array<{ environment: string; state: string }>;
  entries?: ConfigurationEntry[];
}


export interface ConfigurationFileNode {
  name: string;
  path: string;
  kind: 'file' | 'directory';
  sizeBytes?: number;
  format?: string;
  sourceAvailable?: boolean;
  reason?: string;
  references?: ResourceReference[];
  diagnostics?: Diagnostic[];
}

export interface ConfigurationFilePage {
  path?: string;
  items: ConfigurationFileNode[];
  total?: number;
  truncated?: boolean;
  nextOffset?: number | null;
  nextCursor?: string | null;
}

export interface TestdataRecord {
  index: number;
  sequence?: number;
  value: JsonValue;
  redacted?: boolean;
}

export interface TestdataRecordsResponse {
  descriptorId: string;
  source?: string;
  environment?: string;
  state?: string;
  generated?: boolean;
  previewRequired?: boolean;
  previewGenerated?: boolean;
  recordCount?: number;
  generation?: JsonValue;
  offset: number;
  limit: number;
  total: number;
  nextOffset?: number | null;
  records: TestdataRecord[];
  diagnostics?: Diagnostic[];
  redactionEnabled?: boolean;
}

export interface ConfigurationResponse {
  state?: string;
  executionReadiness?: 'not-validated';
  view?: 'declared' | 'effective' | 'compare' | string;
  environment?: string;
  leftEnvironment?: string;
  rightEnvironment?: string;
  environments?: EnvironmentProfile[];
  sections?: ConfigurationSection[];
  globals?: Record<string, ConfigurationField>;
  section?: string;
  fields?: ConfigurationComparisonField[];
  diagnostics?: Diagnostic[];
  nextOffset?: number | null;
  total?: number;
  redactionEnabled?: boolean;
}

export interface DebugTarget {
  type: DebugResourceType;
  id: string;
}

export interface DebugFormResponse {
  target: DebugTarget;
  input: JsonObject;
  redacted?: boolean;
}

export interface DebugDraftRequest {
  packageId: string;
  target: DebugTarget;
  input: JsonObject;
  environment?: string;
}

export interface DraftResponse {
  draftId: string;
  preview?: JsonValue;
  previewYaml?: string;
  redacted?: boolean;
  expiresAt?: string;
  diagnostics?: Diagnostic[];
  liveSourceApproval?: LiveSourceApproval;
}

export interface LiveSourceApproval {
  schemaVersion?: string;
  status?: string;
  dispatchable?: boolean;
  identity?: { sourceDigest?: string; [key: string]: unknown };
  diagnostic?: { code?: string; summary?: string; [key: string]: unknown };
}

export interface AcceptedJob {
  jobId: string;
}

export interface ResourceQuery {
  query?: string;
  type?: ResourceType | 'all';
  cursor?: string;
  limit?: number;
  sort?: ResourceSortField;
  direction?: 'asc' | 'desc';
  /** Bump the selected Package's read-only inspection cache epoch before page one. */
  refresh?: boolean;
}

export type ResourceSortField = 'name' | 'type' | 'logicalId' | 'state';

export interface EffectiveConfigurationQuery {
  environment?: string;
  section?: string;
  query?: string;
  offset?: number;
  limit?: number;
  includeAllFields?: boolean;
}

export interface ConfigurationComparisonQuery {
  left: string;
  right: string;
  section: string;
  includeInherited?: boolean;
  offset?: number;
  limit?: number;
  includeAllFields?: boolean;
}

export interface PackageSutMetricsCatalog {
  schemaVersion: 'att-package-sut-metrics-catalog/v1' | string;
  packageId: string;
  environment: string;
  manifestDigest?: string;
  packageRevision?: string;
  runtimeConfigRevision?: string;
  resourceProvenance?: Array<Record<string, unknown>>;
  metricSources: Array<Record<string, unknown>>;
  groups: Array<Record<string, unknown>>;
  profiles: Array<Record<string, unknown>>;
}

export interface ConfigurationActivationStatus {
  state: 'ACTIVE' | 'PENDING' | 'FAILED' | 'UNAVAILABLE';
  activeRevision?: { revision: string } | null;
  publishedRevision?: { revision: string } | null;
  failureCode?: string | null;
}

/** Operation-level facade implemented by the shared same-origin API module. */
export interface ExplorerApi {
  listResources(packageId: string, query: ResourceQuery, signal?: AbortSignal): Promise<ResourcePage>;
  listPackageFileIndex?(packageId: string, query: { query?: string; cursor?: string; limit?: number }, signal?: AbortSignal): Promise<PackageFileIndexPage>;
  getResource(identity: ResourceIdentity, signal?: AbortSignal): Promise<ResourceDetail>;
  getSafeSource(identity: ResourceIdentity, signal?: AbortSignal): Promise<SourceProjection>;
  getResourceSourceFile?(identity: ResourceIdentity, referenceId: string, signal?: AbortSignal, origin?: string): Promise<SourceProjection>;
  getConfigurationActivationStatus?(signal?: AbortSignal): Promise<ConfigurationActivationStatus>;
  getDeclaredConfiguration(packageId: string, signal?: AbortSignal): Promise<ConfigurationResponse>;
  getEffectiveConfiguration(packageId: string, query: EffectiveConfigurationQuery, signal?: AbortSignal): Promise<ConfigurationResponse>;
  compareConfiguration(packageId: string, query: ConfigurationComparisonQuery, signal?: AbortSignal): Promise<ConfigurationResponse>;
  listConfigurationFiles?(packageId: string, path?: string, query?: string, offset?: number, signal?: AbortSignal, refresh?: boolean): Promise<ConfigurationFilePage>;
  getConfigurationFileSource?(packageId: string, path: string, origin?: string, signal?: AbortSignal, referenceId?: string): Promise<SourceProjection>;
  getTestdataRecords?(packageId: string, descriptorId: string, query: { environment?: string; offset?: number; limit?: number; previewGenerated?: boolean }, signal?: AbortSignal): Promise<TestdataRecordsResponse>;
  getPackageSutMetricsCatalog?(packageId: string, environment?: string, signal?: AbortSignal): Promise<PackageSutMetricsCatalog>;
  getDebugForm(identity: ResourceIdentity, environment?: string, signal?: AbortSignal): Promise<DebugFormResponse>;
  previewRun?(input: import('../run/RunPage').RunDefinition, signal?: AbortSignal): Promise<DraftResponse>;
  supportsNativeCaseRun?(): boolean;
  submitRun?(input: { packageId: string; draftId: string; principal?: string }, signal?: AbortSignal): Promise<AcceptedJob>;
  previewDebug(input: DebugDraftRequest, signal?: AbortSignal): Promise<DraftResponse>;
  submitDebug(input: { packageId: string; draftId: string; principal?: string }, signal?: AbortSignal): Promise<AcceptedJob>;
  runCase(input: { packageId: string; suite: string; caseId: string; environment?: string; principal?: string }, signal?: AbortSignal): Promise<AcceptedJob>;
}

export interface ExplorerPageProps {
  registerUnsavedChanges: (isDirty: boolean, description?: string) => () => void;
  api: ExplorerApi;
  packageId: string;
  /** Route values are untrusted URL segments; Explorer validates the type before API use. */
  resourceRoute: { type: string; resourceId: string; logicalId?: string; tab?: 'definition' | 'source' | 'relations'; actionId?: string } | null;
  environment: string;
  principalLabel?: string;
  onResourceRouteChange: (route: (Omit<ResourceIdentity, 'packageId'> & { logicalId?: string; tab?: 'definition' | 'source' | 'relations'; actionId?: string }) | null) => void;
  onRunTarget?: (target: { type: string; resourceId: string; logicalId?: string }) => void;
  onValidateTarget?: (scope: Extract<ValidationScope, 'case' | 'suite' | 'template' | 'flow' | 'tool'>, target: string, resource?: ResourceRoute) => void;
  onValidatePackage?: () => void;
  onRunBatch?: () => void;
  onJobAccepted: (jobId: string) => void;
  onPrincipalLabelChange?: (label: string) => void;
  onOpenQuickLoad?: (identity: ResourceIdentity & { logicalId?: string }) => void;
  onScheduleDebug?: (input: { packageId: string; environment?: string; draftId: string; previewYaml?: string; executionType: 'run' | 'load'; legacyDebug?: boolean; target: { type: DebugResourceType; id: string } }) => boolean | void;
  onOpenConfigurationFile?: (path: string, origin?: string, reference?: ResourceSourceReference) => void;
  onOpenTestdata?: () => void;
  onOpenPackageConfiguration?: () => void;
  onRefreshRegistry?(): void;
}
