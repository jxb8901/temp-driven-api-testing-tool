// @vitest-environment jsdom
import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { expect, it, vi } from 'vitest';
import { inspectionCache } from '../../inspectionCache';
import { PackageManifestWorkspace } from './PackageManifestWorkspace';
import type { ManifestProjection, ManifestView } from './packageManifest';

(globalThis as typeof globalThis & { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

const deferred = <T,>() => {
  let resolve!: (value: T) => void;
  let reject!: (error: unknown) => void;
  const promise = new Promise<T>((yes, no) => { resolve = yes; reject = no; });
  return { promise, resolve, reject };
};

vi.mock('../code/CodeEditor', () => ({
  CodeEditor: ({ value, label, readOnly }: { value: string; label: string; readOnly: boolean }) =>
    readOnly ? <pre aria-label={label}>{value}</pre> : <textarea aria-label={label} value={value} readOnly />,
}));

it('uses only the safe Manifest projections even when the legacy server grants editing', async () => {
  const host = document.createElement('div');
  document.body.append(host);
  const root = createRoot(host);
  const getPackageManifest = vi.fn(async (packageId: string, view: ManifestView, environment?: string, _signal?: AbortSignal, _refresh?: boolean) => ({
    packageId, manifestDigest: 'a'.repeat(64), present: true, environment, canEdit: true,
    available: true, text: 'password: [REDACTED]', redacted: true,
    fields: view === 'compare' ? { 'config.token': { value: '', masked: true, origin: 'package', authoredPath: 'package.yaml' } } : undefined,
    globalFields: { 'config.token': { value: 'masked-placeholder', masked: true, origin: 'global', authoredPath: '' } },
  }));
  const getPackageAuthoringSource = vi.fn();
  const api = { getPackageManifest, getPackageAuthoringSource };
  const render = (environment: string) => <PackageManifestWorkspace api={api} packageId="payments"
    environment={environment} onEnvironmentChange={vi.fn()} />;
  const click = async (label: string) => {
    const button = [...host.querySelectorAll('button')].find(item => item.textContent === label);
    expect(button).toBeDefined();
    await act(async () => button!.click());
  };
  try {
    await act(async () => root.render(render('UAT')));
    expect(getPackageManifest).toHaveBeenLastCalledWith('payments', 'effective', 'UAT', expect.any(AbortSignal));
    const invalidatePackage = vi.spyOn(inspectionCache, 'invalidatePackage');
    const readsBeforeRefresh = getPackageManifest.mock.calls.length;
    await click('Refresh Package Configuration');
    await act(async () => { await Promise.resolve(); await Promise.resolve(); });
    expect(invalidatePackage).toHaveBeenCalledWith('payments');
    expect(getPackageManifest.mock.calls.length).toBeGreaterThan(readsBeforeRefresh);
    expect(getPackageManifest.mock.calls.at(-1)?.[4]).toBe(true);
    await click('Source');
    expect(host.querySelector('[aria-label="Package Manifest source"]')?.textContent).toBe('password: [REDACTED]');
    expect(host.querySelector('textarea')).toBeNull();
    await click('Compare with Global');
    expect(host.textContent).toContain('[REDACTED]');
    expect(host.textContent).not.toContain('masked-placeholder');
    await act(async () => root.render(render('SIT')));
    expect(getPackageManifest).toHaveBeenLastCalledWith('payments', 'compare', 'SIT', expect.any(AbortSignal));
    expect(getPackageAuthoringSource).not.toHaveBeenCalled();
  } finally {
    await act(async () => root.unmount());
    host.remove();
  }
});

it('invalidates Package readers only after a successful refresh and leaves a failed refresh retryable', async () => {
  const host = document.createElement('div');
  document.body.append(host);
  const root = createRoot(host);
  const failedRefresh = deferred<ManifestProjection>();
  const retryRefresh = deferred<ManifestProjection>();
  let nextRefresh = failedRefresh;
  const projection: ManifestProjection = { packageId: 'payments', manifestDigest: 'current', present: true,
    available: true, text: 'safe: true', redacted: false };
  const getPackageManifest = vi.fn((_packageId: string, _view: ManifestView, _environment?: string,
    _signal?: AbortSignal, refresh?: boolean) => refresh ? nextRefresh.promise : Promise.resolve(projection));
  const api = { getPackageManifest };
  const render = (environment: string) => <PackageManifestWorkspace api={api} packageId="payments"
    environment={environment} onEnvironmentChange={vi.fn()} />;
  const clickRefresh = async () => {
    const button = [...host.querySelectorAll('button')].find(item => item.textContent?.startsWith('Refresh Package Configuration'));
    expect(button).toBeDefined();
    await act(async () => { button!.click(); await Promise.resolve(); });
  };
  try {
    await act(async () => root.render(render('UAT')));
    await act(async () => { await Promise.resolve(); await Promise.resolve(); });
    const invalidatePackage = vi.spyOn(inspectionCache, 'invalidatePackage');

    await clickRefresh();
    expect(getPackageManifest.mock.calls.at(-1)?.[4]).toBe(true);
    expect(invalidatePackage).not.toHaveBeenCalled();
    failedRefresh.reject({ status: 503 });
    await act(async () => { await Promise.resolve(); await Promise.resolve(); });
    expect(invalidatePackage).not.toHaveBeenCalled();
    expect(host.textContent).toContain('could not be refreshed');

    nextRefresh = retryRefresh;
    await clickRefresh();
    expect(invalidatePackage).not.toHaveBeenCalled();
    retryRefresh.resolve({ ...projection, manifestDigest: 'refreshed', fields: {
      'config.refresh-marker': { value: 'refreshed', masked: false, origin: 'package', authoredPath: 'package.yaml' },
    } });
    await act(async () => { await Promise.resolve(); await Promise.resolve(); });
    expect(invalidatePackage).toHaveBeenCalledTimes(1);
    expect(invalidatePackage).toHaveBeenCalledWith('payments');
    expect(host.textContent).toContain('refreshed');
  } finally {
    await act(async () => root.unmount());
    host.remove();
    vi.restoreAllMocks();
  }
});

it('aborts an in-flight refresh when the Environment scope changes', async () => {
  const host = document.createElement('div');
  document.body.append(host);
  const root = createRoot(host);
  const pending = deferred<ManifestProjection>();
  const projection: ManifestProjection = { packageId: 'payments', manifestDigest: 'current', present: true,
    available: true, text: 'safe: true', redacted: false };
  const getPackageManifest = vi.fn((_packageId: string, _view: ManifestView, _environment?: string,
    _signal?: AbortSignal, refresh?: boolean) => refresh ? pending.promise : Promise.resolve(projection));
  const api = { getPackageManifest };
  const render = (environment: string) => <PackageManifestWorkspace api={api} packageId="payments"
    environment={environment} onEnvironmentChange={vi.fn()} />;
  try {
    await act(async () => root.render(render('UAT')));
    await act(async () => { await Promise.resolve(); await Promise.resolve(); });
    const invalidatePackage = vi.spyOn(inspectionCache, 'invalidatePackage');
    const button = [...host.querySelectorAll('button')].find(item => item.textContent?.startsWith('Refresh Package Configuration'))!;
    await act(async () => { button.click(); await Promise.resolve(); });
    const refreshSignal = getPackageManifest.mock.calls.at(-1)?.[3];
    expect(refreshSignal?.aborted).toBe(false);

    await act(async () => root.render(render('SIT')));
    expect(refreshSignal?.aborted).toBe(true);
    pending.resolve(projection);
    await act(async () => { await Promise.resolve(); await Promise.resolve(); });
    expect(invalidatePackage).not.toHaveBeenCalled();
  } finally {
    await act(async () => root.unmount());
    host.remove();
    vi.restoreAllMocks();
  }
});

it('aborts an in-flight refresh when its route or Package changes', async () => {
  const host = document.createElement('div');
  document.body.append(host);
  const root = createRoot(host);
  const previousHash = window.location.hash;
  const pending = deferred<ManifestProjection>();
  const projection: ManifestProjection = { packageId: 'payments', manifestDigest: 'current', present: true,
    available: true, text: 'safe: true', redacted: false };
  const getPackageManifest = vi.fn((_packageId: string, _view: ManifestView, _environment?: string,
    _signal?: AbortSignal, refresh?: boolean) => refresh ? pending.promise : Promise.resolve(projection));
  const api = { getPackageManifest };
  const render = (packageId: string) => <PackageManifestWorkspace api={api} packageId={packageId}
    environment="UAT" onEnvironmentChange={vi.fn()} />;
  try {
    window.history.replaceState(null, '', window.location.pathname + '#/packages/payments/manifest');
    await act(async () => root.render(render('payments')));
    await act(async () => { await Promise.resolve(); await Promise.resolve(); });
    const invalidatePackage = vi.spyOn(inspectionCache, 'invalidatePackage');
    const button = [...host.querySelectorAll('button')].find(item => item.textContent?.startsWith('Refresh Package Configuration'))!;
    await act(async () => { button.click(); await Promise.resolve(); });
    const refreshSignal = getPackageManifest.mock.calls.at(-1)?.[3];
    expect(refreshSignal?.aborted).toBe(false);

    window.history.replaceState(null, '', window.location.pathname + '#/packages/orders/manifest');
    await act(async () => root.render(render('orders')));
    expect(refreshSignal?.aborted).toBe(true);
    pending.resolve(projection);
    await act(async () => { await Promise.resolve(); await Promise.resolve(); });
    expect(invalidatePackage).not.toHaveBeenCalled();
  } finally {
    await act(async () => root.unmount());
    host.remove();
    window.history.replaceState(null, '', window.location.pathname + previousHash);
    vi.restoreAllMocks();
  }
});
