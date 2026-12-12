// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import App from './App';
import { inspectionCache } from './inspectionCache';

describe('Studio read-only routes', () => {
  let host: HTMLDivElement;
  let root: Root;
  let paths: string[];
  let methods: string[];
  let admin: boolean;
  let registered: boolean;
  let denyToolRead: boolean;
  let session: number;
  function navigate(hash: string) {
    window.history.replaceState(null, '', window.location.pathname + hash);
    window.dispatchEvent(new HashChangeEvent('hashchange'));
  }
  async function visit(hash: string) {
    await act(async () => navigate(hash));
  }
  async function render(hash: string) {
    await visit(hash);
    await act(async () => root.render(<App />));
  }
  async function sees(text: string) {
    await vi.waitFor(async () => { await act(async () => {}); expect(host.textContent).toContain(text); });
  }
  async function click(selector: string) {
    const element = host.querySelector<HTMLElement>(selector);
    expect(element).toBeTruthy();
    await act(async () => element!.click());
  }
  function expectReadOnlyRequests() {
    expect(methods.every(method => method === 'GET')).toBe(true);
    expect(paths.filter(path => /authoring-source|change-sets|source-history|\/drafts|sut-metrics\/resource|native-testcase-preview|\/editors/.test(path))).toEqual([]);
  }

  beforeEach(async () => {
    await Promise.all([import('./features/explorer/ExplorerPage'), import('./features/explorer/ConfigurationWorkspace')]);
    (globalThis as typeof globalThis & { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;
    sessionStorage.clear();
    localStorage.clear();
    inspectionCache.resetSession();
    host = document.createElement('div');
    document.body.append(host);
    root = createRoot(host);
    paths = [];
    methods = [];
    admin = false;
    registered = true;
    denyToolRead = false;
    session = inspectionCache.sessionEpoch;
    vi.stubGlobal('fetch', vi.fn(async (input: URL, init: RequestInit) => {
      const url = new URL(input);
      const path = url.pathname.split('/api/v1/')[1];
      paths.push(path);
      methods.push(init.method || 'GET');
      const response = (data: unknown, status = 200) => Response.json(data, { status });
      if (path === 'version') return response({ apiVersion: '1', authenticationRequired: false, sourceEditingEnabled: true });
      if (path === 'auth/capabilities') return response({
        configurationAdmin: admin, inspectionCacheContext: `read-only-fixture-${session}-${admin}`,
        capabilities: { accountManage: admin, configurationAdmin: admin, systemSettingsWrite: admin, operate: !admin },
      });
      if (path === 'configuration') return response({ environments: [], sections: [] });
      if (path === 'configuration/files') return response({ items: [{ name: 'global.yaml', path: 'config/global.yaml', kind: 'file' }] });
      if (path === 'configuration/source') return response({ available: true, text: 'password: [REDACTED]', format: 'yaml' });
      if (path === 'configuration/activation-status' && admin) return response({ state: 'ACTIVE', activeRevision: { revision: 'active-config-revision' } });
      if (path === 'packages' && !admin) return response({ items: [
        ...(registered ? [{ packageId: 'default', name: 'Default', canEditPackageContent: true }] : []),
        { packageId: 'other', name: 'Other' },
      ] });
      if (/^packages\/[^/]+\/configuration$/.test(path) && !admin)
        return response({ environments: [{ name: 'UAT', state: 'active' }, { name: 'SIT', state: 'active' }] });
      if (/^packages\/[^/]+\/package-configuration\/effective$/.test(path) && !admin)
        return response({ environment: url.searchParams.get('environment') || 'SIT', present: true });
      if (path === 'packages/default/resources') return response({ items: [], total: 0 });
      if (path === 'packages/default/resources/tool/query-safe') return denyToolRead
        ? response({ message: 'request denied' }, 403)
        : response({ resource: { type: 'tool', resourceId: 'query-safe', logicalId: 'Tool group member', sourceAvailable: true }, definition: { type: 'tool' } });
      if (path === 'packages/default/resources/tool/query-safe/source')
        return response({ available: true, text: 'query: SELECT 1', format: 'yaml', projectionKind: 'sanitized' });
      return response({ message: 'Unexpected fixture request' }, 404);
    }));
  });
  afterEach(async () => {
    await act(async () => root.unmount());
    host.remove();
    vi.unstubAllGlobals();
    window.history.replaceState(null, '', window.location.pathname);
  });

  it('opens Shared Config by bookmark, sidebar and palette as ADMIN without USER operation requests', async () => {
    admin = true;
    sessionStorage.setItem('att.workspace.context', JSON.stringify({ packageId: 'old-workspace', environment: 'UAT' }));
    await render('#/configuration?file=config%2Fglobal.yaml&tab=edit');
    await sees('password: [REDACTED]');
    await sees('active-config-revision');
    expect(host.textContent).toContain('Current source identityUnknown');
    expect(host.textContent).toContain('Runtime Config activation status (legacy)');
    expect(host.querySelector('[data-nav="explorer"]')).toBeNull();
    expect(host.querySelector('[aria-label="Workspace Package"]')).toBeNull();
    expect(host.textContent).not.toContain('Validate Shared Config');
    expect(host.querySelector('[data-nav="configuration"]')?.getAttribute('href')).toBe('#/configuration');
    expect(host.querySelector('[contenteditable="true"]')).toBeNull();

    await click('[data-nav="configuration"]');
    expect(window.location.hash).toBe('#/configuration');
    await click('button[aria-label^="Search pages"]');
    expect(host.querySelector('dialog[open]')?.textContent).toContain('Inspect shared runtime configuration');
    expect(paths.filter(path => path === 'packages' || path.startsWith('packages/') || path === 'jobs')).toEqual([]);

    const statusReads = paths.filter(path => path === 'configuration/activation-status').length;
    admin = false;
    await act(async () => inspectionCache.resetSession());
    await sees('Validate Shared Config');
    expect(host.querySelector('[data-nav="explorer"]')).toBeTruthy();
    expect(host.textContent).not.toContain('Runtime Config revision status');
    expect(paths.filter(path => path === 'configuration/activation-status')).toHaveLength(statusReads);
    expectReadOnlyRequests();
  });

  it('reads a default Package Tool bookmark without Workspace selection and retains the browsing context', async () => {
    await render('#/packages/default/resources/tool/query-safe?detail=source&environment=SIT&edit=true');
    await sees('query: SELECT 1');
    expect(host.textContent).toContain('Browsing Package default; Workspace is unselected.');
    expect(host.querySelector('[contenteditable="true"]')).toBeNull();

    const packageSelect = host.querySelector<HTMLSelectElement>('select[aria-label="Workspace Package"]')!;
    await act(async () => {
      packageSelect.value = 'other';
      packageSelect.dispatchEvent(new Event('change', { bubbles: true }));
    });
    await sees('Browsing Package default; Workspace is other.');
    expect(host.querySelector('.breadcrumbs a[href^="#/packages/default?"]')?.getAttribute('href')).toBe('#/packages/default?environment=SIT');
    await visit('#/packages/default/resources/tool/query-safe?detail=source&environment=UAT');
    await sees('query: SELECT 1');
    expect(host.querySelector('.breadcrumbs a[href^="#/packages/default?"]')?.getAttribute('href')).toBe('#/packages/default?environment=UAT');

    registered = false;
    const refresh = [...host.querySelectorAll('button')].find(button => button.textContent === 'Refresh resources' && !button.closest('[hidden]'));
    expect(refresh).toBeDefined();
    await act(async () => refresh!.click());
    await sees('Package default is not registered or is no longer available.');
    expect(host.textContent).not.toContain('query: SELECT 1');
    expect(host.querySelector('select[aria-label="Workspace Package"] option[value="default"]')).toBeNull();
    expectReadOnlyRequests();
  });

  it('reports one denied safe detail read without recursively refreshing the package', async () => {
    denyToolRead = true;
    await render('#/packages/default/resources/tool/query-safe?detail=source');
    await sees('You do not have access to resource detail');
    await act(async () => { await new Promise(resolve => setTimeout(resolve, 40)); });
    expect(paths.filter(path => path === 'packages/default/resources/tool/query-safe')).toHaveLength(1);
    expect(paths).not.toContain('packages/default/resources/tool/query-safe/source');
    expectReadOnlyRequests();
  });
});
