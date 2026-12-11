interface LiveSourceApprovalStatusProps {
  approval?: unknown;
}

function record(value: unknown): Record<string, unknown> | undefined {
  return value && typeof value === 'object' && !Array.isArray(value)
    ? value as Record<string, unknown>
    : undefined;
}

/** Displays only the safe digest from the non-dispatchable Phase 2B handoff. */
export function LiveSourceApprovalStatus({ approval: rawApproval }: LiveSourceApprovalStatusProps) {
  const approval = record(rawApproval);
  const identity = record(approval?.identity);
  const digest = approval?.schemaVersion === 'att-live-source-approval/v1'
    && approval.status === 'validated'
    && typeof identity?.sourceDigest === 'string'
    && /^[a-f0-9]{64}$/.test(identity.sourceDigest)
    ? identity.sourceDigest
    : undefined;
  const diagnostic = record(approval?.diagnostic);
  const diagnosticCode = typeof diagnostic?.code === 'string' && /^[A-Z0-9_-]{3,80}$/.test(diagnostic.code)
    ? diagnostic.code
    : undefined;

  return <details className="att-resource-meta att-live-source-status">
    <summary>Live-source identity</summary>
    <dl>
      <div><dt>Current source identity</dt><dd>Unknown outside this validation</dd></div>
      <div><dt>Identity at last validation</dt><dd>{digest ? <code>{digest}</code> : 'Unknown'}</dd></div>
      <div><dt>Approval dispatchability</dt><dd>{approval?.dispatchable === false ? 'Not dispatchable' : approval?.dispatchable === true ? 'Dispatchable' : 'Unknown'}</dd></div>
    </dl>
    <p>The digest identifies the selected live-source closure checked by the last validation. Revalidate after external source changes. This status does not monitor changes continuously.</p>
    {diagnosticCode && <p role="note">Live-source identity unavailable: <code>{diagnosticCode}</code></p>}
  </details>;
}
