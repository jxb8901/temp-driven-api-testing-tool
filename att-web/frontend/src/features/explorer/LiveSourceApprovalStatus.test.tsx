import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it } from 'vitest';
import { compareLiveSourceApprovals, LiveSourceApprovalStatus } from './LiveSourceApprovalStatus';

function liveApproval(overrides: Record<string, unknown> = {}) {
  const expiresAt = new Date(Date.now() + 60_000).toISOString();
  return {
    schemaVersion: 'att-live-source-approval/v1', status: 'validated', dispatchable: false,
    identity: {
      schemaVersion: 'att-live-execution-identity/v1',
      sourceDigest: 'a'.repeat(64), definitionDigest: 'b'.repeat(64),
      packageId: 'payments', packageRegistryRevision: 'registry-r1', packageRegistryGeneration: 7,
      globalConfigPath: 'config/global.yaml', environment: 'UAT', serverVersion: '4.7.0',
      serverCommit: 'server-commit', workerSchemaRegistryDigest: 'c'.repeat(64), principal: 'owner@example.test',
      executionFingerprint: 'opaque-per-validation-a', expiresAt,
      ...overrides,
    },
  };
}

describe('LiveSourceApprovalStatus', () => {
  it('shows the live digest checked by the last validation without claiming ongoing freshness', () => {
    const digest = 'a'.repeat(64);
    const markup = renderToStaticMarkup(<LiveSourceApprovalStatus approval={{
      schemaVersion: 'att-live-source-approval/v1', status: 'validated', dispatchable: false,
      identity: { sourceDigest: digest },
    }} />);

    expect(markup).toContain('Unknown outside this validation');
    expect(markup).toContain(digest);
    expect(markup).toContain('Not dispatchable');
    expect(markup).toContain('does not monitor changes continuously');
    expect(markup).toContain('every caller shares the Server’s');
    expect(markup).toContain('provides no per-user authorization or isolation');
  });

  it('keeps the identity Unknown when the contract is unavailable or the digest is incomparable', () => {
    const markup = renderToStaticMarkup(<LiveSourceApprovalStatus approval={{
      schemaVersion: 'att-live-source-approval/v1', status: 'unavailable', dispatchable: false,
      diagnostic: { code: 'ATT-SOURCE-APPROVAL-UNAVAILABLE' },
      identity: { sourceDigest: 'old-revision-id' },
    }} />);

    expect(markup).toContain('Identity at last validation</dt><dd>Unknown');
    expect(markup).toContain('ATT-SOURCE-APPROVAL-UNAVAILABLE');
    expect(markup).not.toContain('old-revision-id');
  });

  it('keeps sensitive drafts Unknown when the public identity omits comparison fields', () => {
    const sensitiveDraft = liveApproval();
    delete (sensitiveDraft.identity as Record<string, unknown>).definitionDigest;
    delete (sensitiveDraft.identity as Record<string, unknown>).executionFingerprint;
    const markup = renderToStaticMarkup(<LiveSourceApprovalStatus approval={sensitiveDraft} currentStatus="unknown" />);

    expect(compareLiveSourceApprovals(liveApproval(), sensitiveDraft)).toBe('unknown');
    expect(markup).toContain('Current source identity</dt><dd>Unknown outside this validation');
    expect(markup).toContain('Identity at last validation</dt><dd><code>');
    expect(markup).toContain('Not dispatchable');
  });

  it('does not treat legacy identity aliases as a current live identity', () => {
    const legacyAlias = 'legacy-current-source-alias';
    const markup = renderToStaticMarkup(<LiveSourceApprovalStatus approval={{
      schemaVersion: 'att-live-source-approval/legacy', status: 'validated', dispatchable: false,
      identity: { digest: legacyAlias, revision: legacyAlias, currentSourceDigest: legacyAlias },
    }} />);

    expect(markup).toContain('Current source identity</dt><dd>Unknown outside this validation');
    expect(markup).toContain('Identity at last validation</dt><dd>Unknown');
    expect(markup).not.toContain(legacyAlias);
    expect(markup).toContain('does not monitor changes continuously');
  });

  it('compares fresh validations only for the same complete request and trusted selection', () => {
    const previous = liveApproval();
    const sameSource = liveApproval({ executionFingerprint: 'opaque-per-validation-b', expiresAt: new Date(Date.now() + 120_000).toISOString() });
    const changedSource = liveApproval({ sourceDigest: 'd'.repeat(64) });
    const changedRequest = liveApproval({ definitionDigest: 'e'.repeat(64) });
    const otherOwner = liveApproval({ principal: 'other@example.test' });
    const expired = liveApproval({ expiresAt: new Date(Date.now() - 1_000).toISOString() });

    expect(compareLiveSourceApprovals(previous, sameSource)).toBe('current');
    expect(compareLiveSourceApprovals(previous, changedSource)).toBe('stale');
    expect(compareLiveSourceApprovals(previous, changedRequest)).toBe('unknown');
    expect(compareLiveSourceApprovals(previous, otherOwner)).toBe('unknown');
    expect(compareLiveSourceApprovals(previous, expired)).toBe('unknown');
    expect(compareLiveSourceApprovals(previous, { ...liveApproval(), identity: { sourceDigest: 'a'.repeat(64) } })).toBe('unknown');
  });

  it('keeps the last usable digest and reports the unavailable revalidation diagnostic', () => {
    const digest = 'a'.repeat(64);
    const markup = renderToStaticMarkup(<LiveSourceApprovalStatus
      approval={{ schemaVersion: 'att-live-source-approval/v1', status: 'unavailable', dispatchable: false,
        diagnostic: { code: 'ATT-SOURCE-APPROVAL-UNAVAILABLE' } }}
      lastValidatedApproval={{ schemaVersion: 'att-live-source-approval/v1', status: 'validated', dispatchable: false,
        identity: { sourceDigest: digest } }} currentStatus="unknown" />);

    expect(markup).toContain('Current source identity</dt><dd>Unknown outside this validation');
    expect(markup).toContain(`Identity at last validation</dt><dd><code>${digest}</code>`);
    expect(markup).toContain('ATT-SOURCE-APPROVAL-UNAVAILABLE');
  });
});
