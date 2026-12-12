interface LiveSourceApprovalStatusProps {
  approval?: unknown;
  lastValidatedApproval?: unknown;
  currentStatus?: 'current' | 'stale' | 'unknown';
  onRefresh?: () => void;
  refreshing?: boolean;
  refreshMessage?: string;
}

function record(value: unknown): Record<string, unknown> | undefined {
  return value && typeof value === 'object' && !Array.isArray(value)
    ? value as Record<string, unknown>
    : undefined;
}

interface ComparableIdentity {
  sourceDigest: string;
  definitionDigest: string;
  packageId: string;
  packageRegistryRevision: string;
  packageRegistryGeneration: number;
  globalConfigPath: string;
  environment: string;
  serverVersion: string;
  serverCommit: string;
  workerSchemaRegistryDigest: string;
  principal: string;
  expiresAt: number;
}

function stringField(identity: Record<string, unknown>, key: string): string | undefined {
  return typeof identity[key] === 'string' ? identity[key] as string : undefined;
}

function comparableIdentity(rawApproval: unknown, now: number): ComparableIdentity | undefined {
  const approval = record(rawApproval);
  const identity = record(approval?.identity);
  if (approval?.schemaVersion !== 'att-live-source-approval/v1' || approval.status !== 'validated'
    || approval.dispatchable !== false || identity?.schemaVersion !== 'att-live-execution-identity/v1') return undefined;
  const sourceDigest = stringField(identity, 'sourceDigest');
  const definitionDigest = stringField(identity, 'definitionDigest');
  const packageId = stringField(identity, 'packageId');
  const packageRegistryRevision = stringField(identity, 'packageRegistryRevision');
  const globalConfigPath = stringField(identity, 'globalConfigPath');
  const environment = stringField(identity, 'environment');
  const serverVersion = stringField(identity, 'serverVersion');
  const serverCommit = stringField(identity, 'serverCommit');
  const workerSchemaRegistryDigest = stringField(identity, 'workerSchemaRegistryDigest');
  const principal = stringField(identity, 'principal');
  const executionFingerprint = stringField(identity, 'executionFingerprint');
  const expiresAtText = stringField(identity, 'expiresAt');
  const generation = identity.packageRegistryGeneration;
  const expiresAt = expiresAtText ? Date.parse(expiresAtText) : Number.NaN;
  if (!sourceDigest || !/^[a-f0-9]{64}$/.test(sourceDigest)
    || !definitionDigest || !/^[a-f0-9]{64}$/.test(definitionDigest)
    || !packageId || !packageRegistryRevision || !globalConfigPath || environment === undefined
    || !serverVersion || serverCommit === undefined || !workerSchemaRegistryDigest || !principal
    || !executionFingerprint || !Number.isSafeInteger(generation) || (generation as number) < 0
    || !Number.isFinite(expiresAt) || expiresAt <= now) return undefined;
  return {
    sourceDigest, definitionDigest, packageId, packageRegistryRevision,
    packageRegistryGeneration: generation as number, globalConfigPath, environment,
    serverVersion, serverCommit, workerSchemaRegistryDigest, principal, expiresAt,
  };
}

export function liveSourceApprovalExpiresAt(rawApproval: unknown): number | undefined {
  const approval = record(rawApproval);
  const identity = record(approval?.identity);
  const expiresAt = stringField(identity || {}, 'expiresAt');
  const parsed = expiresAt ? Date.parse(expiresAt) : Number.NaN;
  return Number.isFinite(parsed) ? parsed : undefined;
}

/** Compare only two complete, unexpired, non-dispatchable validation identities. */
export function compareLiveSourceApprovals(previous: unknown, current: unknown, now = Date.now()): 'current' | 'stale' | 'unknown' {
  const before = comparableIdentity(previous, now);
  const after = comparableIdentity(current, now);
  if (!before || !after) return 'unknown';
  // Compare source bytes only when both observations describe the same request
  // and trusted selection context. The execution fingerprint is deliberately
  // excluded because each validation receives a fresh expiry-bound fingerprint.
  const fields: Array<keyof ComparableIdentity> = [
    'definitionDigest', 'packageId', 'packageRegistryRevision',
    'packageRegistryGeneration', 'globalConfigPath', 'environment', 'serverVersion',
    'serverCommit', 'workerSchemaRegistryDigest', 'principal',
  ];
  if (!fields.every(field => before[field] === after[field])) return 'unknown';
  return before.sourceDigest === after.sourceDigest ? 'current' : 'stale';
}

export function isCompleteLiveSourceApproval(approval: unknown, now = Date.now()): boolean {
  return comparableIdentity(approval, now) !== undefined;
}

/** Displays only the safe digest from the non-dispatchable Phase 2B handoff. */
export function LiveSourceApprovalStatus({ approval: rawApproval, lastValidatedApproval, currentStatus = 'unknown',
  onRefresh, refreshing = false, refreshMessage }: LiveSourceApprovalStatusProps) {
  const approval = record(rawApproval);
  const lastApproval = record(lastValidatedApproval === undefined ? rawApproval : lastValidatedApproval);
  const lastIdentity = record(lastApproval?.identity);
  const digest = lastApproval?.schemaVersion === 'att-live-source-approval/v1'
    && lastApproval.status === 'validated'
    && typeof lastIdentity?.sourceDigest === 'string'
    && /^[a-f0-9]{64}$/.test(lastIdentity.sourceDigest)
    ? lastIdentity.sourceDigest
    : undefined;
  const diagnostic = record(approval?.diagnostic);
  const diagnosticCode = typeof diagnostic?.code === 'string' && /^[A-Z0-9_-]{3,80}$/.test(diagnostic.code)
    ? diagnostic.code
    : undefined;

  return <details className="att-resource-meta att-live-source-status">
    <summary>Live-source identity</summary>
    <dl>
      <div><dt>Current source identity</dt><dd>{currentStatus === 'current' ? 'Current' : currentStatus === 'stale' ? 'Stale' : 'Unknown outside this validation'}</dd></div>
      <div><dt>Identity at last validation</dt><dd>{digest ? <code>{digest}</code> : 'Unknown'}</dd></div>
      <div><dt>Approval dispatchability</dt><dd>{approval?.dispatchable === false ? 'Not dispatchable' : approval?.dispatchable === true ? 'Dispatchable' : 'Unknown'}</dd></div>
    </dl>
    <p>The digest identifies the selected live-source closure checked by the last validation. Current or Stale requires an acknowledged scoped Package refresh followed by a separate successful revalidation of the same request and selection. The server-resolved principal is compared exactly. In anonymous mode, every caller shares the Server’s <code>anonymous</code> identity; a submitted job label is attribution only and provides no per-user authorization or isolation. This status does not monitor changes continuously or authorize legacy Run Now.</p>
    {onRefresh && <button className="button button-quiet" type="button" onClick={onRefresh} disabled={refreshing}>
      {refreshing ? 'Refreshing Package…' : 'Refresh Package for status'}
    </button>}
    {refreshMessage && <p role="status">{refreshMessage}</p>}
    {diagnosticCode && <p role="note">Live-source identity unavailable: <code>{diagnosticCode}</code></p>}
  </details>;
}
