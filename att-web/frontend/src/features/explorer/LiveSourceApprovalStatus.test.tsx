import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it } from 'vitest';
import { LiveSourceApprovalStatus } from './LiveSourceApprovalStatus';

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
});
