// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { AppShellContext, type AppShellContextValue } from './AppShell';
import { api } from './api';
import { SettingsPage } from './SettingsPage';

let host: HTMLDivElement;
let root: Root;
const context = {
  selectedPackage: 'payments', selectedEnvironment: 'SIT', themePreference: 'system', uiLocale: 'en',
  uiLocalePreference: 'browser', currentUser: null,
  accessCapabilities: { operate: false, accountManage: false, systemSettingsWrite: true, configurationAdmin: false },
  preferenceStatus: 'saved', canRevealConfigurationFields: false,
  onPackageChange: vi.fn(), onEnvironmentChange: vi.fn(), onThemePreferenceChange: vi.fn(),
  onUiLocaleChange: vi.fn(), onJobAccepted: vi.fn(),
} as unknown as AppShellContextValue;

beforeEach(() => {
  vi.restoreAllMocks();
  host = document.createElement('div'); document.body.append(host); root = createRoot(host);
  (globalThis as typeof globalThis & { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;
  vi.spyOn(api, 'getServerMetrics').mockResolvedValue({ jobStorage: null } as never);
  vi.spyOn(api, 'listSutMetricSources').mockResolvedValue({ items: [] });
  vi.spyOn(api, 'testSutMetricSource').mockResolvedValue({});
  vi.spyOn(api, 'previewSutMetricBinding').mockResolvedValue({ valid: true, queries: [] });
});

afterEach(async () => {
  await act(async () => root.unmount());
  host.remove(); vi.restoreAllMocks();
});

function buttons() {
  return Array.from(host.querySelectorAll('button')).map(button => button.textContent?.trim());
}

function expectSourceAuthoringAbsent() {
  const panel = host.querySelector('[aria-labelledby="sut-metrics-panel-title"]');
  expect(panel).not.toBeNull();
  const panelButtons = Array.from(panel!.querySelectorAll('button')).map(button => button.textContent?.trim());
  for (const retiredControl of ['Edit JSON', 'Save', 'Save Data Source', 'Publish', 'Delete',
    'Save Metric Source', 'Save Metric Group', 'Save Metrics Profile', 'Save Business Metrics Profile',
    'Save Flat Profile', 'New Metric Source draft', 'New Metric Group draft', 'New Flat Profile draft']) {
    expect(panelButtons).not.toContain(retiredControl);
  }
  const sourceJson = panel!.querySelector<HTMLTextAreaElement>('textarea[aria-label="Data Source JSON"]');
  expect(sourceJson?.readOnly).toBe(true);
}

describe('SettingsPage global SUT Metrics Data Sources', () => {
  it('shows safe config metadata and keeps the source catalog read-only', async () => {
    const configuration = { origin: 'server.runtimeConfigPath', state: 'LAST_KNOWN_GOOD', configured: true,
      revision: 'a'.repeat(64), message: 'The latest Runtime Config revision was rejected at config.sutMetrics.' };
    vi.spyOn(api, 'listSutMetricSources').mockResolvedValue({ configuration, items: [{
      id: 'prom-main', name: 'Main Prometheus', revision: 'b'.repeat(64), provider: 'PROMETHEUS',
      url: 'http://prometheus.sit.example:9090', apiPath: '/api/v1',
      auth: { mode: 'bearer', secretRef: 'prometheus-secret-reference', token: 'never-render-this-secret' },
      readers: ['alice'], readRoles: ['SUT_VIEWER'], allowedTenants: ['42'], defaultTenant: '42',
      limits: { maxRangeSeconds: 3600, maxResponseBytes: 1048576, maxQueriesPerJob: 8, maxSeriesPerJob: 32 },
    }] });
    const testSource = vi.spyOn(api, 'testSutMetricSource');

    await act(async () => {
      root.render(<AppShellContext.Provider value={context}><SettingsPage /></AppShellContext.Provider>);
      await Promise.resolve();
    });

    expect(host.querySelector('[aria-label="SUT Metrics configuration is read-only"]')).not.toBeNull();
    expect(host.textContent).toContain('Update config.yaml through the approved deployment process.');
    expect(host.textContent).toContain('The active catalog is the last known good revision.');
    expect(host.querySelector('[role="alert"]')?.textContent).toContain('The latest Runtime Config revision was rejected');
    expect(buttons()).toContain('View JSON');
    expect(buttons()).toContain('Test');
    expect(buttons()).toContain('Validate binding');
    expectSourceAuthoringAbsent();

    const sourceRow = Array.from(host.querySelectorAll('li')).find(item => item.textContent?.includes('prom-main'))!;
    const viewButton = Array.from(sourceRow.querySelectorAll('button')).find(button => button.textContent === 'View JSON')!;
    await act(async () => { viewButton.click(); });
    const sourceJson = host.querySelector<HTMLTextAreaElement>('textarea[aria-label="Data Source JSON"]')!;
    expect(JSON.parse(sourceJson.value)).toMatchObject({
      provider: 'PROMETHEUS', url: 'http://prometheus.sit.example:9090', apiPath: '/api/v1',
      readers: ['alice'], readRoles: ['SUT_VIEWER'], allowedTenants: ['42'], defaultTenant: '42',
      limits: { maxRangeSeconds: 3600, maxResponseBytes: 1048576, maxQueriesPerJob: 8, maxSeriesPerJob: 32 },
    });
    expect(sourceJson.value).not.toContain('never-render-this-secret');

    const testButton = Array.from(sourceRow.querySelectorAll('button')).find(button => button.textContent === 'Test')!;
    await act(async () => { testButton.click(); await Promise.resolve(); });
    expect(testSource).toHaveBeenCalledWith('prom-main');
  });

  it('keeps config-backed connection Test and LOAD binding preview operational', async () => {
    const binding = {
      schemaVersion: 'att-load-observability/v1',
      collections: [{ profile: 'runtime-profile', source: 'prom-main', targets: [{ id: 'sut-1', type: 'application', parameters: { instance: 'app-1:8080' } }] }],
      collection: { mode: 'post-run', before: '5m', after: '2m', step: '30s' },
      livePreview: { enabled: true, refreshInterval: '30s', defaultRange: '15m' },
    };
    vi.spyOn(api, 'listSutMetricSources').mockResolvedValue({
      configuration: { origin: 'server.runtimeConfigPath', state: 'ACTIVE', configured: true, revision: 'a'.repeat(64) },
      items: [{ id: 'prom-main', name: 'Main Prometheus', provider: 'PROMETHEUS',
        url: 'https://prometheus.example.internal', apiPath: '/api/v1/query_range', revision: 'b'.repeat(64),
        tls: { verify: true }, auth: { mode: 'bearer', secretRef: 'prom-secret', token: 'never-render-this-secret' },
        readRoles: ['USER'], limits: { maxQueriesPerJob: 16 } }],
    });
    const testSource = vi.spyOn(api, 'testSutMetricSource');
    const previewBinding = vi.spyOn(api, 'previewSutMetricBinding').mockResolvedValue({
      valid: true, queries: [{ profile: 'runtime-profile', source: 'prom-main', query: 'up{instance="[REDACTED]"}' }],
    });

    await act(async () => {
      root.render(<AppShellContext.Provider value={context}><SettingsPage /></AppShellContext.Provider>);
      await Promise.resolve();
    });

    const sourceRow = Array.from(host.querySelectorAll('li')).find(item => item.textContent?.includes('prom-main'))!;
    const sourceJson = host.querySelector<HTMLTextAreaElement>('textarea[aria-label="Data Source JSON"]')!;
    const bindingEditor = Array.from(host.querySelectorAll<HTMLTextAreaElement>('textarea')).find(editor =>
      editor.parentElement?.textContent?.includes('Observability JSON'))!;
    expect(sourceJson.readOnly).toBe(true);
    expect(sourceJson.value).not.toContain('never-render-this-secret');
    expect(bindingEditor.readOnly).toBe(false);

    const valueSetter = Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value')?.set;
    expect(valueSetter).toBeTypeOf('function');
    await act(async () => {
      valueSetter!.call(bindingEditor, JSON.stringify(binding));
      bindingEditor.dispatchEvent(new Event('input', { bubbles: true }));
    });
    expect(bindingEditor.value).toContain('runtime-profile');

    const testButton = Array.from(sourceRow.querySelectorAll('button')).find(button => button.textContent === 'Test')!;
    await act(async () => { testButton.click(); await Promise.resolve(); await Promise.resolve(); });
    expect(testSource).toHaveBeenCalledWith('prom-main');

    const validateButton = Array.from(host.querySelectorAll('button')).find(button => button.textContent === 'Validate binding')!;
    await act(async () => { validateButton.click(); await Promise.resolve(); await Promise.resolve(); });
    expect(previewBinding).toHaveBeenCalledWith(binding);
    expect(host.querySelector('[aria-label="Redacted SUT Metrics preview"]')?.textContent).toContain('[REDACTED]');
    expect(host.textContent).toContain('Observability binding is valid.');
    expectSourceAuthoringAbsent();
  });

  it('never enables Data Source editing when legacy responses omit config metadata', async () => {
    vi.spyOn(api, 'listSutMetricSources').mockResolvedValue({ items: [{ id: 'legacy-source', name: 'Legacy source' }] });
    await act(async () => {
      root.render(<AppShellContext.Provider value={context}><SettingsPage /></AppShellContext.Provider>);
      await Promise.resolve();
    });

    expect(host.querySelector('[aria-label="SUT Metrics configuration is read-only"]')).not.toBeNull();
    expect(buttons()).toContain('View JSON');
    expectSourceAuthoringAbsent();
  });

  it('keeps the catalog read-only while loading and after a config metadata error', async () => {
    let resolveSources!: (value: { items: Array<Record<string, unknown>> }) => void;
    vi.spyOn(api, 'listSutMetricSources').mockReturnValue(new Promise(resolve => { resolveSources = resolve; }) as never);
    await act(async () => {
      root.render(<AppShellContext.Provider value={context}><SettingsPage /></AppShellContext.Provider>);
      await Promise.resolve();
    });

    expect(host.textContent).toContain('Loading the read-only SUT Metrics Data Source catalog.');
    expectSourceAuthoringAbsent();
    await act(async () => {
      resolveSources({ items: [{ id: 'legacy-source', name: 'Legacy source' }] });
      await Promise.resolve();
    });
    expect(buttons()).toContain('View JSON');
    expectSourceAuthoringAbsent();

    vi.spyOn(api, 'listSutMetricSources').mockRejectedValue(new Error('SUT Metrics catalog is unavailable.'));
    await act(async () => {
      root.unmount();
      root = createRoot(host);
      root.render(<AppShellContext.Provider value={context}><SettingsPage /></AppShellContext.Provider>);
      await new Promise(resolve => window.setTimeout(resolve, 0));
    });
    expect(host.textContent).toContain('The SUT Metrics Data Source catalog is unavailable.');
    expectSourceAuthoringAbsent();
  });
});
