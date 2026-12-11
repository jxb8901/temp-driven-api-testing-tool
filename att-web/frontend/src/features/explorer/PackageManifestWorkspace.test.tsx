// @vitest-environment jsdom
import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { expect, it, vi } from 'vitest';
import { inspectionCache } from '../../inspectionCache';
import { PackageManifestWorkspace } from './PackageManifestWorkspace';
import type { ManifestView } from './packageManifest';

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
