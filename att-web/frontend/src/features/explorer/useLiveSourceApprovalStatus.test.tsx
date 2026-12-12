// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, expect, it, vi } from 'vitest';
import { AppShellContext } from '../../AppShell';
import { inspectionCache } from '../../inspectionCache';
import { useLiveSourceApprovalStatus } from './useLiveSourceApprovalStatus';

globalThis.IS_REACT_ACT_ENVIRONMENT = true;

function approval(expiresAt: number) {
  return {
    schemaVersion: 'att-live-source-approval/v1', status: 'validated', dispatchable: false,
    identity: {
      schemaVersion: 'att-live-execution-identity/v1', sourceDigest: 'a'.repeat(64),
      definitionDigest: 'b'.repeat(64), packageId: 'payments', packageRegistryRevision: 'revision-1',
      packageRegistryGeneration: 1, globalConfigPath: '/srv/att/global-config.json', environment: 'SIT',
      serverVersion: '4.7.0', serverCommit: 'commit-1', workerSchemaRegistryDigest: 'c'.repeat(64),
      principal: 'jeffrey', executionFingerprint: 'd'.repeat(64), expiresAt: new Date(expiresAt).toISOString(),
    },
  };
}

let root: Root | undefined;
let host: HTMLDivElement | undefined;
afterEach(async () => {
  if (root) await act(async () => root!.unmount());
  host?.remove();
  root = undefined; host = undefined;
  vi.useRealTimers();
  vi.restoreAllMocks();
});

function Probe({ onStatus, refreshPackage }: {
  onStatus(status: ReturnType<typeof useLiveSourceApprovalStatus>): void;
  refreshPackage?: (packageId: string, signal: AbortSignal) => Promise<unknown>;
}) {
  const status = useLiveSourceApprovalStatus('route:run:payments:SIT', 'payments', refreshPackage);
  onStatus(status);
  return <span>{status.status}</span>;
}

function mount(authContextKey: string, onStatus: (status: ReturnType<typeof useLiveSourceApprovalStatus>) => void) {
  host = document.createElement('div'); document.body.append(host); root = createRoot(host);
  act(() => root!.render(<AppShellContext.Provider value={{ authContextKey } as never}><Probe onStatus={onStatus} /></AppShellContext.Provider>));
}

it('fails Current closed to Unknown when either observed identity expires', async () => {
  vi.useFakeTimers();
  let live!: ReturnType<typeof useLiveSourceApprovalStatus>;
  mount('alice:USER:session-1:policy-1', status => { live = status; });
  const observed = approval(Date.now() + 5_000);

  let first!: ReturnType<typeof live.beginValidation>;
  await act(async () => { first = live.beginValidation(); });
  await act(async () => { live.completeValidation(first, observed); });
  expect(live.status).toBe('unknown');

  await act(async () => {
    const refresh = live.beginRefresh();
    live.acknowledgeRefresh(refresh);
    const second = live.beginValidation();
    live.completeValidation(second, observed);
  });
  expect(live.status).toBe('current');

  await act(async () => { await vi.advanceTimersByTimeAsync(5_001); });
  expect(live.status).toBe('unknown');
});

it('returns Unknown when the authenticated inspection context changes and preserves prior identity on incomplete revalidation', async () => {
  let live!: ReturnType<typeof useLiveSourceApprovalStatus>;
  mount('alice:USER:session-1:policy-1', status => { live = status; });
  const observed = approval(Date.now() + 60_000);
  let first!: ReturnType<typeof live.beginValidation>;
  await act(async () => { first = live.beginValidation(); });
  await act(async () => { live.completeValidation(first, observed); });
  await act(async () => {
    const refresh = live.beginRefresh();
    live.acknowledgeRefresh(refresh);
    const second = live.beginValidation();
    live.completeValidation(second, observed);
  });
  expect(live.status).toBe('current');

  await act(async () => {
    const refresh = live.beginRefresh();
    live.acknowledgeRefresh(refresh);
    const third = live.beginValidation();
    live.completeValidation(third, {
      schemaVersion: 'att-live-source-approval/v1', status: 'unavailable', dispatchable: false,
      diagnostic: { code: 'ATT-SOURCE-APPROVAL-UNAVAILABLE' },
    });
  });
  expect(live.status).toBe('unknown');
  expect(live.lastValidatedApproval).toEqual(observed);
  await act(async () => {
    const refresh = live.beginRefresh();
    live.acknowledgeRefresh(refresh);
    const fourth = live.beginValidation();
    live.completeValidation(fourth, { ...observed, identity: { ...observed.identity, principal: '' } });
  });
  expect(live.status).toBe('unknown');
  expect(live.lastValidatedApproval).toEqual(observed);
  const staleRefreshTicket = live.beginRefresh();
  const staleFailRefresh = live.failRefresh;

  const nextContext = { authContextKey: 'alice:USER:session-2:policy-1' } as never;
  await act(async () => {
    root!.render(<AppShellContext.Provider value={nextContext}>
      <Probe onStatus={status => { live = status; }} />
    </AppShellContext.Provider>);
  });
  expect(live.status).toBe('unknown');
  expect(live.lastValidatedApproval).toBeUndefined();

  let currentTicket!: ReturnType<typeof live.beginValidation>;
  await act(async () => { currentTicket = live.beginValidation(); });
  let staleAccepted = true;
  await act(async () => { staleAccepted = staleFailRefresh(staleRefreshTicket); });
  let currentAccepted = false;
  await act(async () => { currentAccepted = live.completeValidation(currentTicket, approval(Date.now() + 60_000)); });
  expect(staleAccepted).toBe(false);
  expect(currentAccepted).toBe(true);
  expect(live.status).toBe('unknown');
});

it('keeps comparison Unknown when the server has not supplied an opaque auth context', async () => {
  let live!: ReturnType<typeof useLiveSourceApprovalStatus>;
  mount('auth:container', status => { live = status; });
  const candidate = approval(Date.now() + 60_000);
  await act(async () => {
    const refresh = live.beginRefresh();
    live.acknowledgeRefresh(refresh);
    const validation = live.beginValidation();
    live.completeValidation(validation, candidate);
  });
  expect(live.status).toBe('unknown');
  expect(live.lastValidatedApproval).toEqual(candidate);
});

it('does not invalidate the shared Package epoch when the explicit refresh is rejected', async () => {
  const invalidate = vi.spyOn(inspectionCache, 'invalidatePackage');
  const epoch = inspectionCache.sharedEpoch;
  let live!: ReturnType<typeof useLiveSourceApprovalStatus>;
  host = document.createElement('div'); document.body.append(host); root = createRoot(host);
  act(() => root!.render(<AppShellContext.Provider value={{ authContextKey: 'alice:USER:session-1:policy-1' } as never}>
    <Probe onStatus={status => { live = status; }} refreshPackage={async () => { throw new Error('forbidden'); }} />
  </AppShellContext.Provider>));
  let accepted = true;
  await act(async () => { accepted = await live.refresh(); });
  expect(accepted).toBe(false);
  expect(live.refreshState).toBe('error');
  expect(live.status).toBe('unknown');
  expect(invalidate).not.toHaveBeenCalled();
  expect(inspectionCache.sharedEpoch).toBe(epoch);
});

it('ignores a late validation ticket after a newer same-scope request begins', async () => {
  let live!: ReturnType<typeof useLiveSourceApprovalStatus>;
  mount('alice:USER:session-1:policy-1', status => { live = status; });
  const candidate = approval(Date.now() + 60_000);
  let earlier!: ReturnType<typeof live.beginValidation>;
  let later!: ReturnType<typeof live.beginValidation>;
  await act(async () => { earlier = live.beginValidation(); });
  await act(async () => { later = live.beginValidation(); });
  await act(async () => { live.completeValidation(later, candidate); });
  let accepted = true;
  await act(async () => { accepted = live.completeValidation(earlier, candidate); });
  expect(accepted).toBe(false);
  expect(live.status).toBe('unknown');
  expect(live.diagnosticApproval).toEqual(candidate);
});
