// @vitest-environment jsdom
import { act, type ReactNode } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ExplorerPage } from './ExplorerPage';
import { AppShellContext } from '../../AppShell';
import { SourceViewer, sourceViewerLimits } from './SourceViewer';
import { ResourceTree } from './ResourceTree';
import { ConfigurationExplorer } from './ConfigurationExplorer';
import { TypedSidecarForm } from './TypedSidecarForm';
import { inspectionCache } from '../../inspectionCache';
import { ApiError } from '../../types';
import type { ConfigurationResponse, ExplorerApi, JsonObject, ResourceDetail, ResourceIdentity, ResourcePage, ResourceQuery, ResourceSummary } from './types';

const deferred = <T,>() => {
  let resolve!: (value: T) => void;
  let reject!: (error: unknown) => void;
  const promise = new Promise<T>((yes, no) => { resolve = yes; reject = no; });
  return { promise, resolve, reject };
};

vi.mock('../code/CodeEditor', () => ({
  CodeEditor: ({ value, label, readOnly = true, onChange, sourcePath, fileReferences, onFileReference }: {
    value: string; label: string; readOnly?: boolean; onChange?: (value: string) => void; sourcePath?: string;
    fileReferences?: Array<{ referenceId: string; logicalPath: string }>;
    onFileReference?: (path: string, origin?: string, referenceId?: string) => void;
  }) => <section className="att-code-editor" aria-label={label}>
    <div className="att-code-host">{readOnly ? <pre>{value}</pre>
      : <textarea aria-label={label} value={value} onChange={event => onChange?.(event.currentTarget.value)} />}</div>
    {fileReferences?.[0] && <button type="button" onClick={() => onFileReference?.('./payloads/request.xml', sourcePath, fileReferences[0].referenceId)}>Open safe referenced file</button>}
    {readOnly && <button type="button" onClick={() => void navigator.clipboard?.writeText(value)}>Copy displayed source</button>}
  </section>,
  detectCodeLanguage: () => 'yaml',
}));

declare global {
  var IS_REACT_ACT_ENVIRONMENT: boolean;
}

globalThis.IS_REACT_ACT_ENVIRONMENT = true;

let container: HTMLDivElement;
let root: Root;

beforeEach(() => {
  container = document.createElement('div');
  document.body.append(container);
  root = createRoot(container);
});

afterEach(async () => {
  await act(async () => root.unmount());
  container.remove();
  vi.restoreAllMocks();
});

async function render(node: ReactNode) {
  await act(async () => root.render(node));
  await settle();
  return container;
}

async function settle() {
  for (let attempt = 0; attempt < 5; attempt += 1) {
    await act(async () => { await new Promise(resolve => window.setTimeout(resolve, 0)); });
    const confirm = container.querySelector<HTMLButtonElement>('.att-confirm-actions button:last-child');
    if (!confirm) break;
    await act(async () => { confirm.click(); await Promise.resolve(); });
  }
}

function button(name: string): HTMLButtonElement {
  const found = [...container.querySelectorAll('button')].find(item => item.textContent?.trim() === name);
  if (!found) throw new Error(`Button not found: ${name}`);
  return found;
}

function setValue(element: HTMLInputElement | HTMLTextAreaElement | HTMLSelectElement, value: string) {
  const prototype = Object.getPrototypeOf(element) as object;
  const setter = Object.getOwnPropertyDescriptor(prototype, 'value')?.set;
  act(() => {
    setter?.call(element, value);
    element.dispatchEvent(new Event(element instanceof HTMLSelectElement ? 'change' : 'input', { bubbles: true }));
  });
}

function click(element: HTMLElement) { act(() => element.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true }))); }

function apiWith(overrides: Partial<ExplorerApi>): ExplorerApi {
  const fallback = {
    listResources: vi.fn(async () => ({ items: [], total: 0, nextCursor: null })),
    getResource: vi.fn(async () => ({ resource: { type: 'template', resourceId: 'template-1' } as ResourceSummary, definition: {} })),
    getSafeSource: vi.fn(async () => ({ available: true, text: 'safe: true\n', format: 'yaml' })),
    getDeclaredConfiguration: vi.fn(async () => ({ state: 'ready', environments: [], globals: {}, sections: [] })),
    getEffectiveConfiguration: vi.fn(async () => ({ state: 'ready', globals: {}, sections: [] })),
    compareConfiguration: vi.fn(async () => ({ state: 'ready', fields: [] })),
    getDebugForm: vi.fn(async () => ({ target: { type: 'template' as const, id: 'template-1' }, input: {} })),
    previewDebug: vi.fn(async () => ({ draftId: 'draft-1', previewYaml: 'accepted: true' })),
    submitDebug: vi.fn(async () => ({ jobId: 'job-debug-1' })),
    runCase: vi.fn(async () => ({ jobId: 'job-case-1' })),
  } satisfies ExplorerApi;
  return { ...fallback, ...overrides };
}

function resource(type: ResourceSummary['type'], resourceId: string, extra: Partial<ResourceSummary> = {}): ResourceSummary {
  return { type, resourceId, logicalId: resourceId, name: resourceId, state: 'ready', sourceAvailable: true, ...extra };
}

describe('Explorer source viewer', () => {
  it('groups Package support sources separately from executable resources with direct navigation', async () => {
    const onOpenTestdata = vi.fn();
    const onOpenPackageConfiguration = vi.fn();
    await render(<ExplorerPage api={apiWith({})} packageId="payments" resourceRoute={null} environment="UAT"
      registerUnsavedChanges={() => () => {}} onResourceRouteChange={() => {}} onJobAccepted={() => {}}
      onOpenTestdata={onOpenTestdata} onOpenPackageConfiguration={onOpenPackageConfiguration} />);

    const support = container.querySelector<HTMLElement>('.att-explorer-supporting-sources')!;
    expect(support.hidden).toBe(true);
    click(button('Supporting sources'));
    expect(support.hidden).toBe(false);
    expect(support.textContent).toContain('File catalog');
    expect(support.querySelector('.att-package-sut-metrics')).not.toBeNull();
    click(button('Testdata'));
    click(button('Package manifest'));
    expect(onOpenTestdata).toHaveBeenCalledOnce();
    expect(onOpenPackageConfiguration).toHaveBeenCalledOnce();

    click(button('Executable resources'));
    expect(support.hidden).toBe(true);
    expect(container.querySelector<HTMLElement>('.att-explorer-executable-resources')?.hidden).toBe(false);
  });

  it('refreshes the selected Package through scoped inspection invalidation', async () => {
    const invalidatePackage = vi.spyOn(inspectionCache, 'invalidatePackage');
    const onRefreshRegistry = vi.fn();
    const api = apiWith({});
    await render(<ExplorerPage api={api} packageId="payments" resourceRoute={null} environment="SIT"
      onRefreshRegistry={onRefreshRegistry} registerUnsavedChanges={() => () => {}}
      onResourceRouteChange={() => {}} onJobAccepted={() => {}} />);
    invalidatePackage.mockClear();
    const reads = vi.mocked(api.listResources).mock.calls.length;

    click(button('Refresh resources'));
    await settle();

    expect(invalidatePackage).toHaveBeenCalledWith('payments');
    expect(onRefreshRegistry).toHaveBeenCalledTimes(1);
    expect(vi.mocked(api.listResources).mock.calls.length).toBeGreaterThan(reads);
    expect(vi.mocked(api.listResources).mock.calls.some(call => call[1].refresh)).toBe(true);
  });

  it('waits for the scoped resource-refresh response before invalidating Package subscribers', async () => {
    const pending = deferred<ResourcePage>();
    const api = apiWith({ listResources: vi.fn((_packageId, query) => query.refresh
      ? pending.promise : Promise.resolve({ items: [], total: 0, nextCursor: null })) });
    const invalidatePackage = vi.spyOn(inspectionCache, 'invalidatePackage');
    const onRefreshRegistry = vi.fn();
    await render(<ExplorerPage api={api} packageId="payments" resourceRoute={null} environment="SIT"
      onRefreshRegistry={onRefreshRegistry} registerUnsavedChanges={() => () => {}}
      onResourceRouteChange={() => {}} onJobAccepted={() => {}} />);
    invalidatePackage.mockClear();
    onRefreshRegistry.mockClear();

    click(button('Refresh resources'));
    await act(async () => { await Promise.resolve(); await Promise.resolve(); });
    expect(vi.mocked(api.listResources).mock.calls.at(-1)?.[1].refresh).toBe(true);
    expect(invalidatePackage).not.toHaveBeenCalled();
    expect(onRefreshRegistry).not.toHaveBeenCalled();

    pending.resolve({ items: [resource('template', 'refreshed')], total: 1, nextCursor: null });
    await settle();
    expect(invalidatePackage).toHaveBeenCalledWith('payments');
    expect(onRefreshRegistry).toHaveBeenCalledTimes(1);
  });

  it('keeps identity Unknown until the scoped refresh is acknowledged and the same Debug request is explicitly revalidated', async () => {
    const template = resource('template', 'checkout');
    const expiresAt = new Date(Date.now() + 60_000).toISOString();
    let identitySequence = 0;
    const approval = (sourceDigest: string) => ({
      schemaVersion: 'att-live-source-approval/v1', status: 'validated', dispatchable: false,
      identity: {
        schemaVersion: 'att-live-execution-identity/v1', sourceDigest, definitionDigest: 'b'.repeat(64),
        packageId: 'payments', packageRegistryRevision: 'registry-r1', packageRegistryGeneration: 7,
        globalConfigPath: 'config/global.yaml', environment: 'UAT', serverVersion: '4.7.0',
        serverCommit: 'server-commit', workerSchemaRegistryDigest: 'c'.repeat(64), principal: 'owner@example.test',
        executionFingerprint: `opaque-per-validation-${++identitySequence}`, expiresAt,
      },
    });
    const listResources = vi.fn(async (_packageId: string, _query: ResourceQuery) => ({ items: [template], total: 1, nextCursor: null }));
    const previewRun = vi.fn()
      .mockResolvedValueOnce({ draftId: 'draft-before-refresh', previewYaml: 'accepted: true', liveSourceApproval: approval('a'.repeat(64)) })
      .mockResolvedValueOnce({ draftId: 'draft-after-refresh', previewYaml: 'accepted: true', liveSourceApproval: approval('d'.repeat(64)) })
      .mockResolvedValueOnce({ draftId: 'draft-after-second-refresh', previewYaml: 'accepted: true', liveSourceApproval: approval('d'.repeat(64)) });
    const submitRun = vi.fn(async () => ({ jobId: 'should-not-run' }));
    const submitDebug = vi.fn(async () => ({ jobId: 'should-not-run' }));
    const api = apiWith({
      listResources,
      getResource: vi.fn(async () => ({ resource: template, definition: { name: 'Checkout' } })),
      getDebugForm: vi.fn(async () => ({ target: { type: 'template' as const, id: 'checkout' }, input: {} })),
      previewRun,
      submitRun,
      submitDebug,
    });
    await render(<AppShellContext.Provider value={{ authContextKey: 'alice:USER:session-1:policy-1' } as never}><ExplorerPage api={api} packageId="payments" resourceRoute={{ type: 'template', resourceId: 'checkout' }} environment="UAT"
      registerUnsavedChanges={() => () => {}} onResourceRouteChange={() => {}} onJobAccepted={() => {}} /></AppShellContext.Provider>);
    await settle();

    click(button('Run this target'));
    await settle();
    click(button('Validate and preview'));
    await settle();
    expect(container.textContent).toContain('Current source identityUnknown outside this validation');
    expect(container.textContent).toContain('a'.repeat(64));

    click(button('Refresh resources'));
    await settle();
    expect(listResources.mock.calls.some(([, query]) => query.refresh === true)).toBe(true);
    expect(container.textContent).toContain('Current source identityUnknown outside this validation');

    click(button('Validate and preview'));
    await settle();
    expect(container.textContent).toContain('Current source identityStale');
    expect(container.textContent).toContain('d'.repeat(64));

    click(button('Refresh resources'));
    await settle();
    click(button('Validate and preview'));
    await settle();
    expect(container.textContent).toContain('Current source identityCurrent');
    expect(previewRun).toHaveBeenCalledTimes(3);
    expect(submitRun).not.toHaveBeenCalled();
    expect(submitDebug).not.toHaveBeenCalled();
  });

  it('clears Current live-source status when the authenticated context or route hash changes', async () => {
    const template = resource('template', 'checkout');
    const expiresAt = new Date(Date.now() + 60_000).toISOString();
    let identitySequence = 0;
    let sourceDigest = 'a'.repeat(64);
    const approval = () => ({
      schemaVersion: 'att-live-source-approval/v1', status: 'validated', dispatchable: false,
      identity: {
        schemaVersion: 'att-live-execution-identity/v1', sourceDigest, definitionDigest: 'b'.repeat(64),
        packageId: 'payments', packageRegistryRevision: 'registry-r1', packageRegistryGeneration: 7,
        globalConfigPath: 'config/global.yaml', environment: 'UAT', serverVersion: '4.7.0',
        serverCommit: 'server-commit', workerSchemaRegistryDigest: 'c'.repeat(64), principal: 'owner@example.test',
        executionFingerprint: `opaque-per-validation-${++identitySequence}`, expiresAt,
      },
    });
    const previewRun = vi.fn(async () => ({
      draftId: `draft-${identitySequence + 1}`, previewYaml: 'accepted: true', liveSourceApproval: approval(),
    }));
    const submitRun = vi.fn(async () => ({ jobId: 'must-not-run' }));
    const submitDebug = vi.fn(async () => ({ jobId: 'must-not-run' }));
    const api = apiWith({
      listResources: vi.fn(async () => ({ items: [template], total: 1, nextCursor: null })),
      getResource: vi.fn(async () => ({ resource: template, definition: { name: 'Checkout' } })),
      getDebugForm: vi.fn(async () => ({ target: { type: 'template' as const, id: 'checkout' }, input: {} })),
      previewRun, submitRun, submitDebug,
    });
    const originalUrl = window.location.href;
    const app = (authContextKey: string) => <AppShellContext.Provider value={{ authContextKey } as never}><ExplorerPage
      api={api} packageId="payments" resourceRoute={{ type: 'template', resourceId: 'checkout' }} environment="UAT"
      registerUnsavedChanges={() => () => {}} onResourceRouteChange={() => {}} onJobAccepted={() => {}} /></AppShellContext.Provider>;
    const refreshAndValidate = async () => {
      click(button('Refresh resources'));
      await settle();
      click(button('Validate and preview'));
      await settle();
    };
    try {
      window.history.replaceState({}, '', `${window.location.pathname}${window.location.search}#route-one`);
      await render(app('alice:USER:session-1:policy-1'));
      click(button('Run this target'));
      await settle();
      await refreshAndValidate();
      expect(container.textContent).toContain('Current source identityUnknown outside this validation');
      await refreshAndValidate();
      expect(container.textContent).toContain('Current source identityCurrent');

      sourceDigest = 'd'.repeat(64);
      await refreshAndValidate();
      expect(container.textContent).toContain('Current source identityStale');
      await act(async () => root.render(app('alice:USER:session-2:policy-1')));
      await settle();
      expect(container.textContent).not.toContain('Current source identity');
      expect(container.querySelector('[aria-label="Safe effective Debug preview"]')).toBeNull();
      await refreshAndValidate();
      expect(container.textContent).toContain('Current source identityUnknown outside this validation');
      await refreshAndValidate();
      expect(container.textContent).toContain('Current source identityCurrent');

      window.history.replaceState({}, '', `${window.location.pathname}${window.location.search}#route-two`);
      await act(async () => root.render(app('alice:USER:session-2:policy-1')));
      await settle();
      expect(container.textContent).not.toContain('Current source identity');
      expect(container.querySelector('[aria-label="Safe effective Debug preview"]')).toBeNull();
      expect(container.textContent).toContain('The validation context changed. Validate the Debug input again before starting.');
      expect(submitRun).not.toHaveBeenCalled();
      expect(submitDebug).not.toHaveBeenCalled();
    } finally {
      window.history.replaceState({}, '', originalUrl);
    }
  });

  it.each([
    ['authenticated session', (setAuth: (key: string) => void) => setAuth('alice:USER:session-2:policy-1')],
    ['route hash', () => window.history.replaceState({}, '', `${window.location.pathname}${window.location.search}#route-two`)],
  ])('drops a pending Debug validation when the %s changes before it responds', async (_scope, changeScope) => {
    const template = resource('template', 'checkout');
    const expiresAt = new Date(Date.now() + 60_000).toISOString();
    const pending = deferred<{ draftId: string; previewYaml: string; expiresAt: string }>();
    const previewRun = vi.fn()
      .mockImplementationOnce(() => pending.promise)
      .mockImplementation(async () => ({ draftId: 'R-new-scope', previewYaml: 'scope: new', expiresAt }));
    const submitRun = vi.fn(async () => ({ jobId: 'JOB-new' }));
    const submitDebug = vi.fn(async () => ({ jobId: 'must-not-run' }));
    const getDebugForm = vi.fn(async () => ({ target: { type: 'template' as const, id: 'checkout' }, input: {} }));
    const api = apiWith({
      listResources: vi.fn(async () => ({ items: [template], total: 1, nextCursor: null })),
      getResource: vi.fn(async () => ({ resource: template, definition: { name: 'Checkout' } })),
      getDebugForm, previewRun, submitRun, submitDebug,
    });
    let authContextKey = 'alice:USER:session-1:policy-1';
    const app = () => <AppShellContext.Provider value={{ authContextKey } as never}><ExplorerPage
      api={api} packageId="payments" resourceRoute={{ type: 'template', resourceId: 'checkout' }} environment="UAT"
      registerUnsavedChanges={() => () => {}} onResourceRouteChange={() => {}} onJobAccepted={() => {}} /></AppShellContext.Provider>;
    const originalUrl = window.location.href;
    try {
      window.history.replaceState({}, '', `${window.location.pathname}${window.location.search}#route-one`);
      await render(app());
      click(button('Run this target'));
      await settle();
      click(button('Validate and preview'));
      await settle();
      expect(button('Validating…').disabled).toBe(true);

      changeScope(key => { authContextKey = key; });
      await act(async () => root.render(app()));
      await settle();
      await act(async () => { pending.resolve({ draftId: 'R-old-scope', previewYaml: 'scope: old', expiresAt }); });
      await settle();
      expect(container.textContent).not.toContain('scope: old');
      expect(container.querySelector('[aria-label="Safe effective Debug preview"]')).toBeNull();
      expect(button('Validate and preview').disabled).toBe(false);

      click(button('Validate and preview'));
      await settle();
      expect(container.textContent).toContain('scope: new');
      click(button('Run Now'));
      await settle();
      expect(submitRun).toHaveBeenCalledTimes(1);
      expect(submitRun).toHaveBeenCalledWith(expect.objectContaining({ draftId: 'R-new-scope' }));
      expect(submitDebug).not.toHaveBeenCalled();
    } finally {
      window.history.replaceState({}, '', originalUrl);
    }
  });

  it('distinguishes browseable metadata from unresolved execution dependencies', async () => {
    const target = resource('template', 'dependent', {
      metadataState: 'available',
      executionReadiness: { state: 'dependency-unresolved', environment: 'SIT', diagnostics: [{
        code: 'ATT-RESOURCE-ENV-REQUIRED', summary: 'Execution requires environment variable ORDERS_DB_PASSWORD',
        remediation: 'Configure the Worker environment, then validate the selected target.',
      }] },
    });
    const api = apiWith({ getResource: vi.fn(async () => ({ resource: target, definition: { name: 'Dependent' } })) });
    await render(<ExplorerPage api={api} packageId="payments" resourceRoute={{ type: 'template', resourceId: 'dependent' }} environment="SIT"
      registerUnsavedChanges={() => () => {}} onResourceRouteChange={() => {}} onJobAccepted={() => {}} />);
    const readiness = container.querySelector('[aria-label="Execution readiness"]');
    expect(readiness?.textContent).toContain('Metadata available');
    expect(readiness?.textContent).toContain('Execution dependencies unresolved (SIT)');
    expect(readiness?.textContent).toContain('ORDERS_DB_PASSWORD');
    expect(container.querySelector('[data-tab="definition"]')?.textContent).toBe('Visual');
    expect(container.querySelector('[aria-label="Visual action inspector"]')).not.toBeNull();
  });

  it('maps the legacy definition tab to Template Visual and retains Tool Definition', async () => {
    const api = apiWith({ getResource: vi.fn(async (identity: ResourceIdentity) => (identity.type === 'template'
      ? { resource: resource('template', identity.resourceId), definition: { actions: { first: { type: 'log', message: 'safe' } } } }
      : { resource: resource('tool', identity.resourceId), definition: { toolId: 'lookup', executionKind: 'call' } }) as ResourceDetail) });
    await render(<ExplorerPage api={api} packageId="payments" resourceRoute={{ type: 'template', resourceId: 'checkout', tab: 'definition' }} environment="SIT"
      registerUnsavedChanges={() => () => {}} onResourceRouteChange={() => {}} onJobAccepted={() => {}} />);
    expect(container.querySelector('[data-tab="definition"]')?.textContent).toBe('Visual');
    expect(container.querySelector('.att-action-list .att-action-name')?.textContent).toBe('first');

    await render(<ExplorerPage api={api} packageId="payments" resourceRoute={{ type: 'tool', resourceId: 'lookup', tab: 'definition' }} environment="SIT"
      registerUnsavedChanges={() => () => {}} onResourceRouteChange={() => {}} onJobAccepted={() => {}} />);
    expect(container.querySelector('[data-tab="definition"]')?.textContent).toBe('Definition');
    expect(container.querySelector('[aria-label="Safe resource definition"]')).not.toBeNull();
  });

  it('shows a loading state before an action projection arrives and distinguishes malformed from missing projections', async () => {
    let resolveDetail!: (detail: ResourceDetail) => void;
    const pendingDetail = new Promise<ResourceDetail>(resolve => { resolveDetail = resolve; });
    const delayedApi = apiWith({ getResource: vi.fn(() => pendingDetail) });
    await render(<ExplorerPage api={delayedApi} packageId="payments" resourceRoute={{ type: 'template', resourceId: 'slow' }} environment="SIT"
      registerUnsavedChanges={() => () => {}} onResourceRouteChange={() => {}} onJobAccepted={() => {}} />);
    expect(container.textContent).toContain('Loading action definition…');
    expect(container.querySelector('[aria-label="Visual action inspector"]')).toBeNull();
    expect(container.textContent).not.toContain('Actions are unavailable');

    await act(async () => resolveDetail({ resource: resource('template', 'slow'), definition: {} }));
    await settle();
    expect(container.textContent).toContain('Actions are unavailable because the safe definition does not contain an action map');

    const missingApi = apiWith({ getResource: vi.fn(async () => ({ resource: resource('template', 'missing') })) });
    await render(<ExplorerPage api={missingApi} packageId="payments" resourceRoute={{ type: 'template', resourceId: 'missing' }} environment="SIT"
      registerUnsavedChanges={() => () => {}} onResourceRouteChange={() => {}} onJobAccepted={() => {}} />);
    expect(container.textContent).toContain('No definition projection is available.');
    expect(container.textContent).not.toContain('Actions are unavailable');
  });

  it('routes a selected resolved Flow action to its detail and leaves unresolved targets inert', async () => {
    const flow = resource('template', 'flow-caller', { references: [{ type: 'flow', logicalId: 'common.compose.v1', resourceId: 'flow-target',
      resolution: 'resolved', callSite: { actionId: 'compose' } }] });
    const api = apiWith({ getResource: vi.fn(async () => ({ resource: flow,
      definition: { actions: { compose: { type: 'flow', use: 'common.compose.v1' } } } })) });
    const onResourceRouteChange = vi.fn();
    await render(<ExplorerPage api={api} packageId="payments" resourceRoute={{ type: 'template', resourceId: 'flow-caller' }} environment="SIT"
      registerUnsavedChanges={() => () => {}} onResourceRouteChange={onResourceRouteChange} onJobAccepted={() => {}} />);
    click(button('Open referenced Flow · common.compose.v1'));
    expect(onResourceRouteChange).toHaveBeenLastCalledWith({ type: 'flow', resourceId: 'flow-target', tab: 'definition' });

    const unresolvedApi = apiWith({ getResource: vi.fn(async () => ({ resource: resource('template', 'flow-caller', {
      references: [{ type: 'flow', logicalId: 'common.compose.v1', resolution: 'unresolved', callSite: { actionId: 'compose' } }],
    }), definition: { actions: { compose: { type: 'flow', use: 'common.compose.v1' } } } })) });
    await render(<ExplorerPage api={unresolvedApi} packageId="payments" resourceRoute={{ type: 'template', resourceId: 'flow-caller' }} environment="SIT"
      registerUnsavedChanges={() => () => {}} onResourceRouteChange={onResourceRouteChange} onJobAccepted={() => {}} />);
    expect(container.textContent).toContain('Referenced Flow is unresolved or invalid');
    expect([...container.querySelectorAll('button')].some(item => item.textContent?.includes('Open referenced Flow'))).toBe(false);
  });

  it('uses the shared query panels and exposes Clear filters and Refresh resources', async () => {
    const api = apiWith({ listResources: vi.fn(async () => ({ items: [resource('flow', 'payments.flow')], total: 1, nextCursor: null })) });
    await render(<ExplorerPage api={api} packageId="payments" resourceRoute={null} environment="SIT"
      registerUnsavedChanges={() => () => {}} onResourceRouteChange={() => {}} onJobAccepted={() => {}} />);

    expect(container.querySelector('.att-query-filter-panel[aria-label="Resource filters"]')).not.toBeNull();
    expect(container.querySelector('.att-query-results-panel[aria-label="Resource results"]')).not.toBeNull();
    expect(container.querySelector('.att-explorer-table.att-data-table')).not.toBeNull();
    click(button('Templates'));
    await act(async () => { await new Promise(resolve => window.setTimeout(resolve, 10)); });
    await settle();
    expect(vi.mocked(api.listResources).mock.calls.at(-1)?.[1].type).toBe('template');
    click(button('Clear filters'));
    await act(async () => { await new Promise(resolve => window.setTimeout(resolve, 10)); });
    await settle();
    expect(container.querySelector('[role="radio"][aria-checked="true"]')?.textContent).toBe('All');
    const readsBeforeRefresh = vi.mocked(api.listResources).mock.calls.length;
    click(button('Refresh resources'));
    await settle();
    expect(vi.mocked(api.listResources).mock.calls.length).toBeGreaterThan(readsBeforeRefresh);
    expect(vi.mocked(api.listResources).mock.calls.filter(call => call[1].refresh)).toHaveLength(1);
  });

  it('exposes a discoverable Batch RUN entry from the package resource catalog', async () => {
    const onRunBatch = vi.fn();
    const api = apiWith({ listResources: vi.fn(async () => ({ items: [resource('case', 'payments.C1')], total: 1, nextCursor: null })) });
    await render(<ExplorerPage api={api} packageId="payments" resourceRoute={null} environment="SIT"
      registerUnsavedChanges={() => () => {}} onResourceRouteChange={() => {}} onJobAccepted={() => {}} onRunBatch={onRunBatch} />);

    click(button('Run Test Cases…'));
    expect(onRunBatch).toHaveBeenCalledTimes(1);
  });

  it('requires accessible confirmation before running a Test Case', async () => {
    const selected = resource('case', 'payments.C1', { provenance: { suite: 'suites/payments.yaml' } });
    const runCase = vi.fn(async () => ({ jobId: 'job-case-1' }));
    const api = apiWith({
      listResources: vi.fn(async () => ({ items: [selected], total: 1, nextCursor: null })),
      getResource: vi.fn(async () => ({ resource: selected, definition: {} })),
      runCase,
    });
    const onJobAccepted = vi.fn();
    const nativeConfirm = vi.spyOn(window, 'confirm').mockReturnValue(true);
    await render(<ExplorerPage api={api} packageId="payments"
      resourceRoute={{ type: 'case', resourceId: 'payments.C1' }} environment="SIT"
      registerUnsavedChanges={() => () => {}} onResourceRouteChange={() => {}} onJobAccepted={onJobAccepted} />);

    click(button('Run selected case'));
    const dialog = container.querySelector<HTMLElement>('[role="alertdialog"][aria-modal="true"]');
    expect(dialog?.getAttribute('aria-labelledby')).toBeTruthy();
    expect(dialog?.getAttribute('aria-describedby')).toBeTruthy();
    expect(dialog?.textContent).toContain('Run Test Case payments.C1 now?');
    click(button('Cancel'));
    await settle();
    expect(runCase).not.toHaveBeenCalled();
    expect(onJobAccepted).not.toHaveBeenCalled();

    click(button('Run selected case'));
    const confirm = container.querySelector<HTMLButtonElement>('.att-confirm-actions button:last-child');
    expect(confirm?.textContent).toBe('Run now');
    click(confirm!);
    await settle();
    expect(runCase).toHaveBeenCalledWith(expect.objectContaining({
      packageId: 'payments', suite: 'suites/payments.yaml', caseId: 'payments.C1', environment: 'SIT',
    }));
    expect(nativeConfirm).not.toHaveBeenCalled();
    expect(onJobAccepted).toHaveBeenCalledWith('job-case-1');
  });

  it('virtualizes a multi-thousand-line safe projection, refreshes repeatedly, and copies only displayed text', async () => {
    let version = 0;
    const source = Array.from({ length: 5000 }, (_, index) => `line-${index + 1}: ${index === 0 ? '<img src=x onerror=alert(1)>' : 'value'}`).join('\n');
    const getSafeSource = vi.fn(async () => ({ available: true, text: version++ === 0 ? source : `${source}\nrefreshed`, format: 'yaml' }));
    const api = apiWith({ getSafeSource });
    const identity: ResourceIdentity = { packageId: 'payments', type: 'template', resourceId: 'checkout' };
    const clipboardWrite = vi.fn<(text: string) => Promise<void>>(async () => {});
    Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText: clipboardWrite } });

    await render(<SourceViewer api={api} identity={identity} available active />);
    expect(container.textContent).toMatch(/5[,.]?000 lines/);
    expect(container.querySelector('.att-code-editor pre')?.textContent).toContain('line-1: <img src=x onerror=alert(1)>');
    expect(container.querySelector('img,script,svg')).toBeNull();
    expect(container.querySelector('.att-code-editor pre')?.textContent).toContain('line-5000: value');

    click(button('Refresh source'));
    await settle();
    expect(getSafeSource).toHaveBeenCalledTimes(2);
    click(button('Refresh source'));
    await settle();
    expect(getSafeSource).toHaveBeenCalledTimes(3);

    click(button('Copy displayed source'));
    await settle();
    expect(clipboardWrite).toHaveBeenCalledTimes(1);
    expect(clipboardWrite.mock.calls[0][0]).toBe(`${source}\nrefreshed`);
  });

  it('labels original versus sanitized source and preserves CRLF in both display and Copy', async () => {
    const source = '# authored comment\r\n\r\ncall: >-\r\n  #{upper(value="x")}\r\nliteral: \'\\\\n\'\r\n';
    const clipboardWrite = vi.fn<(text: string) => Promise<void>>(async () => {});
    Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText: clipboardWrite } });
    const api = apiWith({ getSafeSource: vi.fn(async () => ({ available: true, text: source, format: 'yaml', logicalPath: 'templates/checkout/template.yaml', projectionKind: 'original' })) });
    const identity: ResourceIdentity = { packageId: 'payments', type: 'template', resourceId: 'checkout' };
    await render(<SourceViewer api={api} identity={identity} available active />);

    const toolbar = container.querySelector('.att-source-toolbar')!;
    expect(toolbar.textContent).toContain('templates/checkout/template.yaml');
    expect(toolbar.textContent).toContain('YAML');
    expect(toolbar.textContent).toContain('Original');
    expect(toolbar.textContent).not.toContain('Original source');
    expect(container.querySelector('.att-code-editor pre')?.textContent).toBe(source);
    click(button('Copy path'));
    await settle();
    expect(clipboardWrite).toHaveBeenLastCalledWith('templates/checkout/template.yaml');
    click(button('Copy displayed source'));
    expect(clipboardWrite).toHaveBeenLastCalledWith(source);

    const sanitizedApi = apiWith({ getSafeSource: vi.fn(async () => ({ available: true, text: 'name: [REDACTED]\n', format: 'yaml', projectionKind: 'sanitized', redacted: true })) });
    await render(<SourceViewer api={sanitizedApi} identity={identity} available active />);
    expect(container.querySelector('.att-source-toolbar')?.textContent).toContain('Sanitized projection');
    expect(container.textContent).toContain('Sanitized projection');
  });

  it('localizes the compact source toolbar and accessibility labels to Traditional Chinese', async () => {
    const api = apiWith({ getSafeSource: vi.fn(async () => ({ available: true, logicalPath: 'templates/demo.yaml',
      format: 'yaml', projectionKind: 'original', text: 'name: demo\n' })) });
    const identity: ResourceIdentity = { packageId: 'payments', type: 'template', resourceId: 'demo' };
    await render(<SourceViewer api={api} identity={identity} available active locale="zh-Hant" />);
    const toolbar = container.querySelector('.att-source-toolbar');
    expect(toolbar?.textContent).toContain('templates/demo.yaml');
    expect(toolbar?.textContent).toContain('YAML · 2 行 · 原始來源');
    expect(container.querySelector('.att-explorer-source')?.getAttribute('aria-label')).toBe('資源來源');
    expect([...container.querySelectorAll<HTMLButtonElement>('button')].some(button => button.textContent === '複製路徑')).toBe(true);
  });

  it('localizes the compact source toolbar and accessibility labels to Traditional Chinese', async () => {
    const api = apiWith({ getSafeSource: vi.fn(async () => ({ available: true, logicalPath: 'templates/demo.yaml',
      format: 'yaml', projectionKind: 'original', text: 'name: demo\n' })) });
    const identity: ResourceIdentity = { packageId: 'payments', type: 'template', resourceId: 'demo' };
    await render(<SourceViewer api={api} identity={identity} available active locale="zh-Hant" />);
    const toolbar = container.querySelector('.att-source-toolbar');
    expect(toolbar?.textContent).toContain('templates/demo.yaml');
    expect(toolbar?.textContent).toContain('YAML · 2 行 · 原始來源');
    expect(container.querySelector('.att-explorer-source')?.getAttribute('aria-label')).toBe('資源來源');
    expect([...container.querySelectorAll<HTMLButtonElement>('button')].some(button => button.textContent === '複製路徑')).toBe(true);
  });

  it('explains Tool source provenance and distinguishes no standalone source from policy denial', async () => {
    const identity: ResourceIdentity = { packageId: 'payments', type: 'tool', resourceId: 'lookup' };
    const api = apiWith({ getSafeSource: vi.fn(async () => ({ available: false, reason: 'no-standalone-source' })) });
    await render(<SourceViewer api={api} identity={identity} available={false} active resource={{
      ...resource('tool', 'lookup', { sourceAvailable: false, sourceReason: 'no-standalone-source', sourceKind: 'call-backed',
        provenance: { toolGroupId: 'billing', toolName: 'Lookup' } }),
    }} />);
    expect(container.textContent).toContain('No standalone source file');
    expect(container.querySelector<HTMLDetailsElement>('.att-source-details')?.open).toBe(false);
    expect(container.textContent).not.toContain('Name: Lookup');
    expect(container.textContent).not.toContain('Tool Group:');
    expect(container.textContent).not.toContain('Source is not available for this resource');

    await render(<SourceViewer api={api} identity={identity} available={false} active resource={{
      ...resource('tool', 'lookup', { sourceAvailable: false, sourceReason: 'not-allowlisted', sourceKind: 'script-backed' }),
    }} />);
    expect(container.textContent).toContain('Source exists but access is denied');
  });

  it('opens the Group manifest through the Tool resource safe-source reference', async () => {
    const referenceId = 'e'.repeat(64);
    const openReference = vi.fn();
    const manifestPath = 'tools/billing/tool-group.yaml';
    const api = apiWith({ getSafeSource: vi.fn(async () => ({
      available: true, text: 'schemaVersion: att-tool/v1\nid: lookup\n', format: 'yaml', logicalPath: 'tools/billing/lookup.yaml',
      fileReferences: [{ referenceId, logicalPath: manifestPath, available: true }],
    })) });
    await render(<SourceViewer api={api} identity={{ packageId: 'payments', type: 'tool', resourceId: 'billing.lookup' }} available active
      resource={resource('tool', 'billing.lookup', { logicalId: 'billing.lookup', provenance: { toolGroupId: 'billing', toolName: 'Lookup', toolGroupManifest: manifestPath } })}
      onFileReference={openReference} />);

    const groupLink = container.querySelector<HTMLButtonElement>('[aria-label="Open Group manifest source tools/billing/tool-group.yaml"]');
    expect(groupLink?.textContent).toContain('Group manifest');
    expect(container.querySelector('.att-source-toolbar')?.textContent).toContain('tools/billing/lookup.yaml');
    expect(container.querySelector('.att-code-editor')!.compareDocumentPosition(container.querySelector('.att-source-details')!) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    await act(async () => groupLink?.click());
    expect(openReference).toHaveBeenCalledWith(manifestPath, 'tools/billing/lookup.yaml', {
      type: 'tool', resourceId: 'billing.lookup', referenceId, returnTab: 'source',
    });
  });

  it('opens Action file dependencies through the safe Package viewer from Visual and Dependencies', async () => {
    const referenceId = 'd'.repeat(64);
    const fileReference = { type: 'file' as const, targetKind: 'package-file', logicalId: 'templates/checkout/CT001_Confirm.xml',
      originPath: 'templates/checkout/template.yaml', referenceId, resolution: 'resolved', available: true,
      callSites: [{ kind: 'action', actionId: 'sendCT001Confirm' }] };
    const selected = resource('template', 'checkout', { references: [fileReference] });
    const api = apiWith({ getResource: vi.fn(async () => ({ resource: selected,
      definition: { actions: { sendCT001Confirm: { type: 'tool', call: "#{send(payload='&{./CT001_Confirm.xml}')}" } } } })) });
    const onOpenConfigurationFile = vi.fn();
    await render(<ExplorerPage api={api} packageId="payments" resourceRoute={{ type: 'template', resourceId: 'checkout', tab: 'definition' }} environment="SIT"
      registerUnsavedChanges={() => () => {}} onResourceRouteChange={() => {}} onOpenConfigurationFile={onOpenConfigurationFile} onJobAccepted={() => {}} />);
    await settle();

    click(button('View file'));
    expect(onOpenConfigurationFile).toHaveBeenLastCalledWith('templates/checkout/CT001_Confirm.xml', 'templates/checkout/template.yaml', {
      type: 'template', resourceId: 'checkout', referenceId, returnTab: 'definition', actionId: 'sendCT001Confirm',
    });
    click(button('Dependencies'));
    click(button('templates/checkout/CT001_Confirm.xml'));
    expect(onOpenConfigurationFile).toHaveBeenLastCalledWith('templates/checkout/CT001_Confirm.xml', 'templates/checkout/template.yaml', {
      type: 'template', resourceId: 'checkout', referenceId, returnTab: 'relations',
    });
  });

  it('shows an explicit empty state and reports expired authentication without leaking API detail', async () => {
    const identity: ResourceIdentity = { packageId: 'payments', type: 'flow', resourceId: 'empty' };
    const api = apiWith({ getSafeSource: vi.fn(async () => ({ available: true, text: '', format: 'yaml' })) });
    await render(<SourceViewer api={api} identity={identity} available active />);
    expect(container.textContent).toContain('Safe projection is empty.');
    expect(container.querySelector('.att-code-editor')).toBeNull();

    const authApi = apiWith({ getSafeSource: vi.fn(async () => { throw Object.assign(new Error('token=must-not-display'), { status: 401 }); }) });
    await render(<SourceViewer api={authApi} identity={identity} available active />);
    expect(container.textContent).toContain('Your session has expired.');
    expect(container.textContent).not.toContain('token=must-not-display');
  });

  it('opens only a server-projected package file reference using its opaque reference id', async () => {
    const referenceId = 'a'.repeat(64);
    const identity: ResourceIdentity = { packageId: 'payments', type: 'flow', resourceId: 'checkout-flow' };
    const openReference = vi.fn();
    const api = apiWith({ getSafeSource: vi.fn(async () => ({
      available: true, text: 'request: &{./payloads/request.xml}', format: 'yaml', logicalPath: 'templates/checkout/flow.yaml',
      fileReferences: [{ referenceId, logicalPath: 'templates/checkout/payloads/request.xml', available: true }],
    })) });
    await render(<SourceViewer api={api} identity={identity} available active onFileReference={openReference} />);

    click(button('Open safe referenced file'));
    expect(openReference).toHaveBeenCalledWith('templates/checkout/payloads/request.xml', 'templates/checkout/flow.yaml', {
      type: 'flow', resourceId: 'checkout-flow', referenceId, returnTab: 'source',
    });
  });

  it('offers an accessible reference-list action for nested Action expressions and reports unavailable references', async () => {
    const referenceId = 'c'.repeat(64);
    const openReference = vi.fn();
    const api = apiWith({ getSafeSource: vi.fn(async () => ({
      available: true, format: 'yaml', logicalPath: 'flows/checkout/flow.yaml',
      text: 'argument: #{request(&{./request.xml})}',
      fileReferences: [
        { referenceId, logicalPath: 'flows/checkout/request.xml', available: true },
        { referenceId: 'd'.repeat(64), logicalPath: 'flows/private/secret.xml', available: false },
      ],
    })) });
    await render(<SourceViewer api={api} identity={{ packageId: 'payments', type: 'flow', resourceId: 'checkout' }} available active onFileReference={openReference} />);
    expect(container.querySelector('.att-code-editor pre')?.textContent).toContain('#{request(&{./request.xml})}');
    expect(container.textContent).toContain('Unavailable under the Server safe-source policy');
    click(button('View referenced file'));
    expect(openReference).toHaveBeenCalledWith('flows/checkout/request.xml', 'flows/checkout/flow.yaml', {
      type: 'flow', resourceId: 'checkout', referenceId, returnTab: 'source',
    });
  });

  it('caps the safe source projection before rendering', async () => {
    const text = 'x'.repeat(sourceViewerLimits.maxCharacters + 100);
    const api = apiWith({ getSafeSource: vi.fn(async () => ({ available: true, text })) });
    await render(<SourceViewer api={api} identity={{ packageId: 'p', type: 'template', resourceId: 'r' }} available active />);
    expect(container.textContent).toContain('Source exceeds the viewer limit.');
    expect(container.querySelector('.att-code-editor pre')?.textContent?.length).toBeLessThanOrEqual(sourceViewerLimits.maxCharacters);
  });
});

describe('Tool Group navigation', () => {
  it('shows grouped members inside a collapsible Package-local folder', async () => {
    const onSelect = vi.fn();
    const items = [
      resource('tool', 'billing.lookup', { logicalId: 'billing.lookup', provenance: { toolGroupId: 'billing', toolGroupManifest: 'tools/folder/tool-group.yaml' } }),
      resource('tool', 'billing.count', { logicalId: 'billing.count', provenance: { toolGroupId: 'billing', toolGroupManifest: 'tools/folder/tool-group.yaml' } }),
      resource('tool', 'Default.lookup', { logicalId: 'Default.lookup', provenance: { toolGroupId: 'Default', toolGroupManifest: 'tools/compat/tool-group.yaml' } }),
      resource('tool', 'standalone', { provenance: { toolGroupId: 'Default' } }),
    ];
    await render(<ResourceTree items={items} selectedKey="" loading={false} sortKey="name" direction="asc"
      onSortChange={() => {}} onSelect={onSelect} onLoadMore={() => {}} />);
    expect(container.querySelector('button[aria-expanded="true"]')?.textContent).toContain('billing');
    expect(container.textContent).toContain('billing.lookup');
    expect(container.textContent).toContain('billing.count');
    expect(container.textContent).toContain('standalone');

    click(container.querySelector<HTMLButtonElement>('button[aria-expanded="true"]')!);
    expect(container.querySelector('button[aria-expanded="false"]')?.textContent).toContain('billing');
    expect(container.textContent).not.toContain('billing.lookup');
    expect(container.textContent).not.toContain('billing.count');
    expect(container.textContent).toContain('Column sorting applies to matching resources before pagination');
  });
});

describe('typed sidecar form', () => {
  it('keeps redacted package defaults until a scalar override is explicitly selected', async () => {
    const keepDefault = { $attDebugKeepDefault: '/inputs/credential' };
    const onChange = vi.fn((_value: JsonObject) => {});
    const onValidityChange = vi.fn((_valid: boolean) => {});
    const initial: JsonObject = { inputs: { credential: keepDefault, retries: 3 }, vars: { dryRun: true } };
    await render(<TypedSidecarForm value={initial} groups={[{ key: 'inputs', label: 'Inputs' }, { key: 'vars', label: 'Variables' }]}
      resetKey={0} onChange={onChange} onValidityChange={onValidityChange} />);

    const checkbox = container.querySelector<HTMLInputElement>('.att-sidecar-keep-default input');
    expect(checkbox?.checked).toBe(true);
    expect(container.textContent).not.toContain('real-password');
    expect(onChange).not.toHaveBeenCalled();

    click(checkbox!);
    const type = [...container.querySelectorAll('select')].find(item => item.getAttribute('aria-label') === 'credential value type');
    expect(type).toBeDefined();
    setValue(type!, 'string');
    const override = container.querySelector<HTMLInputElement>('input[aria-label="credential value"]');
    expect(override).not.toBeNull();
    setValue(override!, 'safe-override');
    expect(onChange).toHaveBeenLastCalledWith({ inputs: { credential: 'safe-override', retries: 3 }, vars: { dryRun: true } });
  });

  it('validates advanced JSON and preserves multiple typed groups through reset', async () => {
    let current: JsonObject = { inputs: { count: 2 }, arguments: { enabled: false } };
    const onChange = vi.fn((value: JsonObject) => { current = value; });
    const onValidityChange = vi.fn();
    await render(<TypedSidecarForm value={current} groups={[{ key: 'inputs', label: 'Inputs' }, { key: 'arguments', label: 'Tool arguments' }]}
      resetKey={0} onChange={onChange} onValidityChange={onValidityChange} />);

    const advanced = container.querySelector<HTMLTextAreaElement>('textarea');
    expect(advanced).not.toBeNull();
    setValue(advanced!, '{');
    await settle();
    expect(container.textContent).toContain('Expected property name or');
    expect(container.querySelector('.att-sidecar-advanced [aria-invalid="true"]')).not.toBeNull();

    setValue(advanced!, '{"inputs":{"count":4},"arguments":{"enabled":true,"nested":{"ok":true}}}');
    await settle();
    expect(current).toEqual({ inputs: { count: 4 }, arguments: { enabled: true, nested: { ok: true } } });
    expect(onValidityChange).toHaveBeenLastCalledWith(true);
  });

  it('blocks invalid numeric values and non-object JSON', async () => {
    let valid = true;
    await render(<TypedSidecarForm value={{ inputs: { count: 2 } }} groups={[{ key: 'inputs', label: 'Inputs' }]}
      resetKey={0} onChange={() => {}} onValidityChange={next => { valid = next; }} />);
    const numberInput = container.querySelector<HTMLInputElement>('input[aria-label="count value"]');
    expect(numberInput?.type).toBe('number');
    setValue(numberInput!, '');
    await settle();
    expect(valid).toBe(false);

    const advanced = container.querySelector<HTMLTextAreaElement>('textarea');
    setValue(advanced!, '[]');
    await settle();
    expect(container.textContent).toContain('Enter a JSON object.');
  });
});

describe('Explorer page integration', () => {
  it('shows only the explicit Package SUT Metrics inventory with environment and revision provenance', async () => {
    const getPackageSutMetricCatalog = vi.fn(async (_packageId: string, _environment?: string, _signal?: AbortSignal) => ({
      schemaVersion: 'att-package-sut-metrics-catalog/v1',
      packageId: 'payments', environment: 'UAT', manifestDigest: 'a'.repeat(64),
      packageRevision: 'b'.repeat(64), runtimeConfigRevision: 'c'.repeat(64),
      canEdit: true,
      metricSources: [{ id: 'db-health', name: 'Database health', kind: 'SQL', connection: { kind: 'DATA_SOURCE', id: 'payments-db', secretRef: 'must-not-render' } }],
      groups: [{ id: 'checkout', name: 'Checkout' }],
      profiles: [{ id: 'checkout-load', name: 'Checkout Load', kind: 'flat' }],
      resourceProvenance: [{ kind: 'metricSource', id: 'db-health', path: 'load/sut-metrics/sources/db-health.yaml', sha256: 'd'.repeat(64) }],
    }));
    const getPackageSutMetricsResource = vi.fn(async () => { throw new ApiError('Forbidden', { status: 403 }); });
    const api = Object.assign(apiWith({}), { getPackageSutMetricsCatalog: getPackageSutMetricCatalog, getPackageSutMetricsResource });
    await render(<ExplorerPage api={api} packageId="payments" resourceRoute={null} environment="UAT"
      registerUnsavedChanges={() => () => {}} onResourceRouteChange={() => {}} onJobAccepted={() => {}} />);

    click([...container.querySelectorAll('button')].find(button => button.textContent === 'Supporting sources')!);
    await settle();
    const panel = container.querySelector<HTMLDetailsElement>('.att-package-sut-metrics')!;
    click(panel.querySelector('summary')!);
    expect(panel.textContent).toContain('Environment: UAT');
    expect(panel.textContent).toContain('Database health');
    expect(panel.textContent).toContain('DATA_SOURCE · payments-db');
    expect(panel.textContent).toContain('checkout-load');
    expect(panel.textContent).toContain('a'.repeat(64));
    expect(panel.textContent).toContain('b'.repeat(64));
    expect(panel.textContent).toContain('c'.repeat(64));
    expect(panel.textContent).toContain('Package resource provenance');
    expect(panel.textContent).toContain('Package-relative path: load/sut-metrics/sources/db-health.yaml');
    expect(panel.textContent).toContain('SHA-256:');
    expect(panel.textContent).toContain('d'.repeat(64));
    expect(panel.textContent).toContain('This view does not query metric sources.');
    expect(panel.textContent).not.toContain('must-not-render');
    expect(panel.querySelector('.att-package-sut-metrics-catalog-item')?.textContent).toContain('Database health');
    expect(panel.querySelector('.att-package-sut-metrics-catalog-item')?.textContent).toContain('db-health');
    expect(panel.querySelector<HTMLButtonElement>('button[aria-label="View Metric Source db-health"]')).toBeNull();
    expect(getPackageSutMetricsResource).not.toHaveBeenCalled();
    const mutationButtons = [...panel.querySelectorAll('button')].filter(item =>
      /create .*draft|validate draft|review draft|publish draft|discard draft/i.test(item.textContent || ''));
    expect(mutationButtons).toHaveLength(0);
    expect(panel.querySelector('textarea')).toBeNull();
    expect(panel.textContent).not.toContain('must-not-render');
  });

  it('states when no explicit Package SUT Metrics definitions are listed', async () => {
    const getPackageSutMetricCatalog = vi.fn(async () => ({
      schemaVersion: 'att-package-sut-metrics-catalog/v1', packageId: 'payments', environment: 'SIT',
      manifestDigest: 'a'.repeat(64), packageRevision: 'b'.repeat(64), runtimeConfigRevision: 'c'.repeat(64),
      metricSources: [], groups: [], profiles: [],
    }));
    const api = Object.assign(apiWith({}), { getPackageSutMetricsCatalog: getPackageSutMetricCatalog });
    await render(<ExplorerPage api={api} packageId="payments" resourceRoute={null} environment="SIT"
      registerUnsavedChanges={() => () => {}} onResourceRouteChange={() => {}} onJobAccepted={() => {}} />);

    click([...container.querySelectorAll('button')].find(button => button.textContent === 'Supporting sources')!);
    await settle();
    const panel = container.querySelector<HTMLDetailsElement>('.att-package-sut-metrics')!;
    click(panel.querySelector('summary')!);
    expect(panel.textContent).toContain('This Package has no explicitly listed SUT Metrics definitions.');
    expect(panel.textContent).toContain('Manifest digest');
    expect(panel.textContent).not.toContain('global profile');
    const advanced = [...panel.querySelectorAll('details')].find(item => item.querySelector('summary')?.textContent?.includes('Advanced revision provenance'));
    expect(advanced?.open).toBe(false);
  });

  it('shows an environment-neutral full-width resource list until a package resource is selected', async () => {
    const flow = resource('flow', 'checkout');
    const api = apiWith({ listResources: vi.fn(async () => ({ items: [flow], total: 1, nextCursor: null })) });
    const onResourceRouteChange = vi.fn();
    await render(<ExplorerPage api={api} packageId="payments" resourceRoute={null} environment="SIT"
      registerUnsavedChanges={() => () => {}} onResourceRouteChange={onResourceRouteChange}
      onJobAccepted={() => {}} />);
    await settle();

    expect(container.querySelector('.att-explorer-workspace')?.classList.contains('is-list-first')).toBe(true);
    expect(container.querySelector('[aria-label="Resource details"]')?.hasAttribute('hidden')).toBe(true);
    expect(container.querySelector('[aria-label="Contextual actions"]')?.hasAttribute('hidden')).toBe(true);
    expect([...container.querySelectorAll('label')].some(label => label.textContent?.includes('Run, Debug, and Load environment'))).toBe(false);
    expect(container.textContent).toContain('Choose an execution environment from the RUN or Quick LOAD editor.');
    expect(container.querySelector('.att-explorer-table')?.closest('.att-explorer-navigation')).not.toBeNull();
  });

  it('restores list search, category, sorting, loaded pages, and scroll after returning from a resource route', async () => {
    const flow = resource('flow', 'flow-1');
    const listResources = vi.fn(async (_packageId: string, query: { cursor?: string }) => query.cursor === 'flows-page-2'
      ? { items: [resource('flow', 'flow-51')], total: 51, nextCursor: null }
      : { items: [flow], total: 51, nextCursor: 'flows-page-2' });
    const api = apiWith({ listResources });
    const props = {
      api, packageId: 'payments-list-state', resourceRoute: null, environment: '',
      registerUnsavedChanges: () => () => {}, onResourceRouteChange: () => {},
      onEnvironmentChange: () => {}, onJobAccepted: () => {},
    };
    await render(<ExplorerPage {...props} />);
    const search = container.querySelector<HTMLInputElement>('.att-query-filter-panel input[type="search"]')!;
    setValue(search, 'payment flow');
    await act(async () => { await new Promise(resolve => window.setTimeout(resolve, 250)); });
    click([...container.querySelectorAll<HTMLElement>('[role="radio"]')].find(item => item.textContent === 'Flows')!);
    await act(async () => { await new Promise(resolve => window.setTimeout(resolve, 250)); });
    click(container.querySelector('.att-explorer-sort')!);
    await act(async () => { await new Promise(resolve => window.setTimeout(resolve, 250)); });
    click(button('Load more'));
    await settle();
    const scrollContainer = container.querySelector<HTMLDivElement>('.att-explorer-table-scroll')!;
    scrollContainer.scrollTop = 37;
    act(() => scrollContainer.dispatchEvent(new Event('scroll', { bubbles: true })));
    await act(async () => { await new Promise(resolve => window.setTimeout(resolve, 120)); });

    const callsBeforeReturn = listResources.mock.calls.length;
    await act(async () => root.render(null));
    await render(<ExplorerPage {...props} resourceRoute={{ type: 'flow', resourceId: 'flow-1' }} />);
    await act(async () => { await new Promise(resolve => window.setTimeout(resolve, 250)); });

    expect(container.querySelector<HTMLInputElement>('.att-query-filter-panel input[type="search"]')?.value).toBe('payment flow');
    expect([...container.querySelectorAll<HTMLElement>('[role="radio"]')].find(item => item.textContent === 'Flows')?.getAttribute('aria-checked')).toBe('true');
    expect(container.querySelector('.att-explorer-sort')?.textContent).toContain('↓');
    expect(listResources.mock.calls.slice(callsBeforeReturn).map(call => call[1])).toEqual([
      expect.objectContaining({ query: 'payment flow', type: 'flow', sort: 'name', direction: 'desc', limit: 50 }),
      expect.objectContaining({ query: 'payment flow', type: 'flow', sort: 'name', direction: 'desc', cursor: 'flows-page-2', limit: 50 }),
    ]);
    expect(container.querySelector<HTMLDivElement>('.att-explorer-table-scroll')?.scrollTop).toBe(37);
  });

  it('restores the Dependencies deep link and routes resolved references to the target definition', async () => {
    const origin = resource('flow', 'payment-flow', {
      references: [{ type: 'template', resourceId: 'payment-template', logicalId: 'payment-template', resolution: 'resolved' }],
      referencedBy: [],
    });
    const api = apiWith({ getResource: vi.fn(async () => ({ resource: origin, definition: {} })) });
    const onResourceRouteChange = vi.fn();
    await render(<ExplorerPage api={api} packageId="payments" resourceRoute={{ type: 'flow', resourceId: 'payment-flow', tab: 'relations' }} environment="SIT"
      registerUnsavedChanges={() => () => {}} onResourceRouteChange={onResourceRouteChange}
      onJobAccepted={() => {}} />);
    await settle();

    expect(container.querySelector('[data-tab="relations"]')?.getAttribute('aria-selected')).toBe('true');
    click(button('payment-template'));
    expect(onResourceRouteChange).toHaveBeenLastCalledWith({ type: 'template', resourceId: 'payment-template', tab: 'definition' });

    const helperApi = apiWith({ getResource: vi.fn(async () => ({ resource: resource('flow', 'helper-caller', {
      references: [{ type: 'tool', logicalId: 'MQHelper.publish', targetKind: 'helper', resolution: 'resolved' }],
    }), definition: {} })) });
    await render(<ExplorerPage api={helperApi} packageId="payments" resourceRoute={{ type: 'flow', resourceId: 'helper-caller', tab: 'relations' }} environment="SIT"
      registerUnsavedChanges={() => () => {}} onResourceRouteChange={() => {}}
      onJobAccepted={() => {}} />);
    await settle();
    expect(container.textContent).toContain('This call resolves through the package Helper configuration.');
    expect(container.textContent).toContain('It is not a separate Tool resource');
    expect([...container.querySelectorAll('button')].some(item => item.textContent === 'MQHelper.publish')).toBe(false);
  });

  it('supports keyboard source tabs, registers dirty sidecar edits, and carries anonymous labels into accepted jobs', async () => {
    const template = resource('template', 'checkout');
    const debugInput: JsonObject = { inputs: { credential: { $attDebugKeepDefault: '/inputs/credential' } }, vars: { retries: 2 } };
    const getSafeSource = vi.fn(async () => ({ available: true, text: 'template: checkout\n', format: 'yaml' }));
    const getDebugForm = vi.fn(async () => ({ target: { type: 'template' as const, id: 'checkout' }, input: debugInput, redacted: true }));
    const submitDebug = vi.fn(async () => ({ jobId: 'job-99' }));
    const api = apiWith({
      listResources: vi.fn(async () => ({ items: [template], total: 1, nextCursor: null })),
      getResource: vi.fn(async () => ({ resource: template, definition: { template: 'checkout' } })),
      getSafeSource, getDebugForm, submitDebug,
    });
    const onResourceRouteChange = vi.fn();
    const onJobAccepted = vi.fn();
    const onScheduleDebug = vi.fn();
    const dirtyTransitions: boolean[] = [];
    const registerUnsavedChanges = vi.fn((dirty: boolean) => {
      dirtyTransitions.push(dirty);
      return () => {};
    });
    const props = {
      api, packageId: 'payments', resourceRoute: { type: 'template' as const, resourceId: 'checkout' }, environment: '',
      registerUnsavedChanges, onResourceRouteChange, onEnvironmentChange: vi.fn(), onJobAccepted, onScheduleDebug,
    };
    await render(<ExplorerPage {...props} />);
    await settle();

    const tabs = container.querySelector<HTMLElement>('[aria-label="Resource content"]');
    expect(tabs).not.toBeNull();
    act(() => tabs!.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowRight', bubbles: true })));
    await settle();
    expect(container.querySelector('[data-tab="source"]')?.getAttribute('aria-selected')).toBe('true');
    expect(getSafeSource).toHaveBeenCalled();

    click(button('Run this target'));
    await settle();
    expect(container.textContent).toContain('Hidden package-authored values are preserved');
    expect(button('Schedule…').disabled).toBe(false);
    expect(container.textContent).toContain('Scheduling keeps this validated Debug target, environment and input snapshot.');
    click(button('Schedule…'));
    await settle();
    expect(api.previewDebug).toHaveBeenCalledWith(expect.objectContaining({
      packageId: 'payments', target: { type: 'template', id: 'checkout' }, input: debugInput,
    }));
    expect(onScheduleDebug).toHaveBeenCalledWith(expect.objectContaining({
      packageId: 'payments', draftId: 'draft-1', executionType: 'run', legacyDebug: true,
      target: { type: 'template', id: 'checkout' },
    }));
    click(container.querySelector('.att-sidecar-keep-default input')!);
    const type = [...container.querySelectorAll('select')].find(item => item.getAttribute('aria-label') === 'credential value type');
    setValue(type!, 'string');
    setValue(container.querySelector<HTMLInputElement>('input[aria-label="credential value"]')!, 'temporary-override');
    await settle();
    expect(dirtyTransitions).toContain(true);

    click(button('Reset defaults'));
    await settle();
    expect(dirtyTransitions.at(-1)).toBe(false);
    expect(container.querySelector<HTMLInputElement>('.att-sidecar-keep-default input')?.checked).toBe(true);
    click(container.querySelector('.att-sidecar-keep-default input')!);
    const resetType = [...container.querySelectorAll('select')].find(item => item.getAttribute('aria-label') === 'credential value type');
    setValue(resetType!, 'string');
    setValue(container.querySelector<HTMLInputElement>('input[aria-label="credential value"]')!, 'temporary-override');
    await settle();

    setValue(container.querySelector<HTMLInputElement>('input[maxlength="120"]')!, 'anonymous-run-42');
    click(button('Run Now'));
    await settle();
    expect(submitDebug).toHaveBeenCalledWith(expect.objectContaining({ packageId: 'payments', principal: 'anonymous-run-42' }));
    expect(onJobAccepted).toHaveBeenCalledWith('job-99');
    expect(dirtyTransitions.at(-1)).toBe(false);
  });

  it('keeps an open Debug form and authored edits across tab visibility restores', async () => {
    const template = resource('template', 'checkout');
    const getDebugForm = vi.fn(async () => ({
      target: { type: 'template' as const, id: 'checkout' },
      input: { inputs: { credential: 'package-default' } },
    }));
    const api = apiWith({
      listResources: vi.fn(async () => ({ items: [template], total: 1, nextCursor: null })),
      getResource: vi.fn(async () => ({ resource: template, definition: { template: 'checkout' } })),
      getDebugForm,
    });
    await render(<ExplorerPage api={api} packageId="payments"
      resourceRoute={{ type: 'template' as const, resourceId: 'checkout' }} environment=""
      registerUnsavedChanges={() => () => {}} onResourceRouteChange={() => {}}
      onJobAccepted={() => {}} />);
    await settle();

    click(button('Run this target'));
    await settle();
    const input = container.querySelector<HTMLInputElement>('input[aria-label="credential value"]');
    expect(input).not.toBeNull();
    setValue(input!, 'edited-value');
    click(button('Validate and preview'));
    await settle();
    expect(container.textContent).toContain('accepted: true');

    // Mirror AppShell's suspension handler: clear cached projections, then let the
    // Explorer drop only the validated draft while retaining the authored form.
    act(() => { inspectionCache.clear(true); document.dispatchEvent(new Event('visibilitychange')); });
    await settle();

    const after = container.querySelector<HTMLInputElement>('input[aria-label="credential value"]');
    expect(after).not.toBeNull();
    expect(after!.value).toBe('edited-value');
    expect(container.textContent).toContain('Run');
    expect(container.textContent).not.toContain('accepted: true');
  });

  it('shows anonymous unauthorized resource errors in the page without exposing the response body', async () => {
    const api = apiWith({ listResources: vi.fn(async () => { throw Object.assign(new Error('authorization header rejected'), { status: 401 }); }) });
    await render(<ExplorerPage api={api} packageId="payments" resourceRoute={null} environment=""
      registerUnsavedChanges={() => () => {}} onResourceRouteChange={() => {}} onJobAccepted={() => {}} />);
    await settle();
    expect(container.textContent).toContain('Your session has expired.');
    expect(container.textContent).not.toContain('authorization header rejected');
  });

  it('renders hidden and missing configuration sides distinctly and omits hidden values', async () => {
    const api = apiWith({
      getDeclaredConfiguration: vi.fn(async () => ({
        state: 'ready', environments: [{ name: 'left', state: 'active', default: true }, { name: 'right', state: 'active' }],
        globals: {}, sections: [],
      })),
      compareConfiguration: vi.fn(async () => ({
        state: 'ready', leftEnvironment: 'left', rightEnvironment: 'right',
        fields: [{ path: 'database.password', left: { state: 'hidden', value: 'must-not-display' }, right: { state: 'missing' }, change: 'changed' }],
      })),
    });
    await render(<ConfigurationExplorer api={api} packageId="payments" environment=""
      onEnvironmentChange={() => {}} initialMode="declared" />);
    await settle();
    click(button('Compare'));
    await settle();
    expect(container.textContent).toContain('hidden');
    expect(container.textContent).toContain('not declared');
    expect(container.textContent).not.toContain('must-not-display');
  });

  it('identifies the package file shared by both sides of a comparison', async () => {
    const api = apiWith({
      getDeclaredConfiguration: vi.fn(async () => ({
        state: 'ready', environments: [{ name: 'left', state: 'active', default: true }, { name: 'right', state: 'active' }],
        globals: {}, sections: [],
      })),
      compareConfiguration: vi.fn(async () => ({
        state: 'ready', leftEnvironment: 'left', rightEnvironment: 'right',
        fields: [{ path: 'dbhelpers.shared.readOnly', source: 'config/dbhelpers/shared.yaml',
          left: { state: 'visible', value: false, origin: 'profile' },
          right: { state: 'visible', value: false, origin: 'profile' }, change: 'same' }],
      })),
    });
    await render(<ConfigurationExplorer api={api} packageId="payments" environment=""
      onEnvironmentChange={() => {}} initialMode="declared" />);
    click(button('Compare'));
    await settle();
    expect(container.textContent).toContain('Shared source: config/dbhelpers/shared.yaml');
    expect(container.textContent).toContain('environment');
  });

  it('scopes Compare pages to the selected section and preserves that section while loading more', async () => {
    const compareConfiguration = vi.fn(async (_packageId: string, query: { section: string; offset?: number }) => ({
      state: 'ready', section: query.section, nextOffset: query.offset === 0 ? 50 : null,
      total: 60, fields: [{ path: `${query.section}.field${query.offset || 0}`, left: { state: 'visible', value: 1 }, right: { state: 'visible', value: 2 }, change: 'changed' }],
    }));
    const api = apiWith({
      getDeclaredConfiguration: vi.fn(async () => ({
        state: 'ready', globals: {},
        environments: [{ name: 'left', state: 'active', default: true }, { name: 'right', state: 'active' }],
        sections: [{ id: 'globals', title: 'Global fields' }, { id: 'dbhelpers', title: 'DB helpers' }],
      })),
      compareConfiguration,
    });
    await render(<ConfigurationExplorer api={api} packageId="payments" environment=""
      onEnvironmentChange={() => {}} initialMode="compare" />);
    await settle();
    expect(compareConfiguration.mock.calls[0][1]).toMatchObject({ left: 'left', right: 'right', section: 'dbhelpers', offset: 0, limit: 50 });

    const section = [...container.querySelectorAll('label')].find(label => label.textContent?.startsWith('Compare section'))?.querySelector('select');
    expect(section).toBeTruthy();
    setValue(section!, 'globals');
    await settle();
    expect(compareConfiguration.mock.calls[1][1]).toMatchObject({ section: 'globals', offset: 0, limit: 50 });
    setValue(section!, 'dbhelpers');
    await settle();
    expect(compareConfiguration.mock.calls[2][1]).toMatchObject({ section: 'dbhelpers', offset: 0, limit: 50 });

    click(button('Load more configuration'));
    await settle();
    expect(compareConfiguration.mock.calls[3][1]).toMatchObject({ section: 'dbhelpers', offset: 50, limit: 50 });
    expect(container.textContent).toContain('dbhelpers.field0');
    expect(container.textContent).toContain('dbhelpers.field50');
  });

  it('ignores stale Compare responses after a section change and refreshes after profile changes', async () => {
    const pending: Array<(response: ConfigurationResponse) => void> = [];
    const compareConfiguration = vi.fn<ExplorerApi['compareConfiguration']>((_packageId, _query, _signal) =>
      new Promise<ConfigurationResponse>(resolve => pending.push(resolve)));
    const api = apiWith({
      getDeclaredConfiguration: vi.fn(async () => ({
        state: 'ready', globals: {},
        environments: [{ name: 'left', state: 'active', default: true }, { name: 'right', state: 'active' }, { name: 'stage', state: 'active' }],
        sections: [{ id: 'globals', title: 'Global fields' }, { id: 'dbhelpers', title: 'DB helpers' }],
      })),
      compareConfiguration,
    });
    await render(<ConfigurationExplorer api={api} packageId="payments" environment=""
      onEnvironmentChange={() => {}} initialMode="compare" />);
    await settle();
    const section = [...container.querySelectorAll('label')].find(label => label.textContent?.startsWith('Compare section'))?.querySelector('select');
    setValue(section!, 'globals');
    await settle();
    expect(compareConfiguration).toHaveBeenCalledTimes(2);
    expect(compareConfiguration.mock.calls[1][1]).toMatchObject({ section: 'globals' });

    await act(async () => { pending[0]({ state: 'ready', fields: [{ path: 'stale-db', left: { state: 'visible' }, right: { state: 'visible' }, change: 'changed' }] }); await Promise.resolve(); });
    await settle();
    expect(container.textContent).not.toContain('stale-db');
    await act(async () => { pending[1]({ state: 'ready', fields: [{ path: 'fresh-global', left: { state: 'visible' }, right: { state: 'visible' }, change: 'changed' }] }); await Promise.resolve(); });
    await settle();
    expect(container.textContent).toContain('fresh-global');

    setValue(section!, 'dbhelpers');
    await settle();
    await act(async () => { pending[2]({ state: 'ready', fields: [{ path: 'fresh-db', left: { state: 'visible' }, right: { state: 'visible' }, change: 'changed' }] }); await Promise.resolve(); });
    await settle();
    expect(container.textContent).toContain('fresh-db');

    const leftProfile = container.querySelector<HTMLSelectElement>('select[aria-label="Left environment"]');
    setValue(leftProfile!, 'stage');
    await settle();
    expect(compareConfiguration.mock.calls[3][1]).toMatchObject({ left: 'stage', right: 'right', section: 'dbhelpers', offset: 0 });
  });
});
