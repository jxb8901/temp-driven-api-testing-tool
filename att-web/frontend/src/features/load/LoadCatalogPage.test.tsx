// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { LoadCatalogPage } from './LoadCatalogPage';
import { ApiError } from '../../types';
import { AppShellContext } from '../../AppShell';

vi.mock('../code/CodeEditor', () => ({ CodeEditor: ({ value }: { value: string }) => <pre>{value}</pre> }));
const openDetail = vi.fn();

let host: HTMLDivElement;
let root: Root;
beforeEach(() => {
  sessionStorage.setItem('att.catalog.scope', JSON.stringify({mode:'custom', packageId:'payments'}));
  host = document.createElement('div'); document.body.append(host); root = createRoot(host);
  (globalThis as typeof globalThis & { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;
});
afterEach(async () => { await act(async () => root.unmount()); host.remove(); vi.useRealTimers(); });
async function flush() { await act(async () => { await new Promise(resolve => window.setTimeout(resolve, 0)); }); }

function unverifiedScenario(path = 'load/nightly.yaml') {
  return { packageId: 'payments', resourceId: path, path, kind: 'scenario', validation: 'unverified', workloadCount: 1, sourceAvailable: true, runNow: false, schedule: false, createQuickLoad: false };
}
function completedLoadValidation(overrides: Record<string, unknown> = {}) {
  return { validation: 'valid', validationId: `V${'1'.repeat(32)}`, validationStatus: 'COMPLETED', overallStatus: 'PASS',
    applicability: 'CURRENT', runNow: true, ...overrides };
}

describe('LoadCatalogPage', () => {
  it('shows one localized Validate action for an executable scenario', async () => {
    const api = { listLoadCatalog: vi.fn(async () => ({ items: [unverifiedScenario()], total: 1 })), listLoadJobs: vi.fn(async () => ({ items: [] })) };
    const renderLocale = async (locale: 'en' | 'zh-Hant') => {
      await act(async () => root.render(<AppShellContext.Provider value={{ uiLocale: locale } as never}>
        <LoadCatalogPage api={api as never} packages={{ status: 'ready', data: [{ packageId: 'payments' }] }}
          inlineLoadEnabled schedulingEnabled environment="SIT" onEnvironmentChange={vi.fn()} onNewLoad={vi.fn()}
          onQuickLoad={vi.fn()} onJobAccepted={vi.fn()} onOpenJob={vi.fn()} onSchedule={vi.fn()} onOpenDetail={openDetail} />
      </AppShellContext.Provider>));
      await flush();
    };
    await renderLocale('en');
    const scenarioCard = [...host.querySelectorAll<HTMLElement>('.att-load-catalog-card')]
      .find(card => card.querySelector('h3')?.textContent === 'load/nightly.yaml')!;
    expect([...scenarioCard.querySelectorAll('.att-load-catalog-actions button')].filter(button => button.textContent === 'Validate')).toHaveLength(1);
    await renderLocale('zh-Hant');
    expect([...host.querySelectorAll('.att-load-catalog-actions button')].filter(button => button.textContent === '驗證')).toHaveLength(1);
  });

  it('discovers package catalogs with a concurrency cap of four while preserving package order', async () => {
    sessionStorage.setItem('att.catalog.scope', JSON.stringify({mode:'all'}));
    let active = 0;
    let maximumActive = 0;
    const pending = new Map<string, (page: unknown) => void>();
    const api = {
      listLoadCatalog: vi.fn((packageId: string) => new Promise(resolve => {
        active += 1;
        maximumActive = Math.max(maximumActive, active);
        pending.set(packageId, (page: unknown) => { active -= 1; resolve(page); });
      })),
      listLoadJobs: vi.fn(async () => ({ items: [] })),
    };
    const packageIds = ['p0', 'p1', 'p2', 'p3', 'p4', 'p5'];
    await act(async () => root.render(<LoadCatalogPage api={api as never} packages={{ status: 'ready', data: packageIds.map(packageId => ({ packageId })) }}
      inlineLoadEnabled schedulingEnabled environment="" onEnvironmentChange={vi.fn()} onNewLoad={vi.fn()}
      onQuickLoad={vi.fn()} onJobAccepted={vi.fn()} onOpenJob={vi.fn()} onSchedule={vi.fn()} onOpenDetail={openDetail} />));
    expect(api.listLoadCatalog).toHaveBeenCalledTimes(4);
    expect(maximumActive).toBe(4);

    for (const packageId of packageIds.slice(0, 4)) pending.get(packageId)!({ items: [{ ...unverifiedScenario(`${packageId}.yaml`), packageId }], total: 1 });
    await flush();
    expect(api.listLoadCatalog).toHaveBeenCalledTimes(6);
    expect(maximumActive).toBe(4);
    for (const packageId of packageIds.slice(4)) pending.get(packageId)!({ items: [{ ...unverifiedScenario(`${packageId}.yaml`), packageId }], total: 1 });
    await flush();

    expect([...host.querySelectorAll('.att-load-catalog-card h3')].map(node => node.textContent)).toEqual(packageIds.map(id => `${id}.yaml`));
  });

  it('shows validated scenarios and policy templates, previews safe source, and schedules the selected package file', async () => {
    const api = {
      listLoadCatalog: vi.fn(async () => ({ items: [
        { ...unverifiedScenario(), validation: 'valid', validatedEnvironment: 'SIT', model: 'virtualUsers', runNow: true, schedule: true },
        { packageId: 'payments', resourceId: 'load/policy.yaml', path: 'load/policy.yaml', kind: 'template', validation: 'valid', model: 'arrivalRate', workloadCount: 0, sourceAvailable: true, runNow: false, schedule: false, createQuickLoad: true },
      ], total: 2 })),
      validateLoadCatalogScenario: vi.fn(async () => ({ ...completedLoadValidation(), scheduleAvailable: true, draftId: 'C'.concat('a'.repeat(32)),
        previewYaml: 'schemaVersion: att-load/v1.9\n', expiresAt: new Date(Date.now() + 60_000).toISOString() })),
      getLoadSource: vi.fn(async () => ({ available: true, text: 'schemaVersion: att-load/v1.6\n', redacted: true })),
      submitLoadScenario: vi.fn(async () => ({ jobId: 'JOB-LOAD' })),
      listLoadJobs: vi.fn(async () => ({ items: [] })),
    };
    const onSchedule = vi.fn(); const onJobAccepted = vi.fn(); const onOpenValidationRecord = vi.fn(); openDetail.mockReset();
    await act(async () => root.render(<LoadCatalogPage api={api as never} packages={{ status: 'ready', data: [{ packageId: 'payments' }] }}
      inlineLoadEnabled schedulingEnabled environment="SIT" onEnvironmentChange={vi.fn()} onNewLoad={vi.fn()}
      onQuickLoad={vi.fn()} onJobAccepted={onJobAccepted} onOpenJob={vi.fn()} onSchedule={onSchedule} onOpenDetail={openDetail}
      onOpenValidationRecord={onOpenValidationRecord} />));
    await flush();

    expect(host.querySelector('.att-query-filter-panel[aria-label="LOAD Catalog filters"]')).not.toBeNull();
    expect(host.querySelector('.att-query-results-panel[aria-label="Available LOAD YAML resources"]')).not.toBeNull();
    expect(host.querySelector('.att-query-results-panel[aria-label="Recent LOAD job results"]')).toBeNull();
    expect(api.listLoadJobs).not.toHaveBeenCalled();
    expect(host.textContent).toContain('Executable Scenario');
    expect(host.textContent).toContain('Legacy Quick Load Policy');
    const scenarioCard = [...host.querySelectorAll<HTMLElement>('.att-load-catalog-card')]
      .find(card => card.querySelector('h3')?.textContent === 'load/nightly.yaml')!;
    expect([...scenarioCard.querySelectorAll('.att-load-catalog-actions button')].filter(button => button.textContent === 'Validate')).toHaveLength(1);
    const validate = [...host.querySelectorAll('button')].find(button => button.textContent === 'Validate')!;
    await act(async () => validate.click()); await flush();
    expect(api.validateLoadCatalogScenario).toHaveBeenCalledWith('payments', 'load/nightly.yaml', 'SIT');
    expect(api.validateLoadCatalogScenario).toHaveBeenCalledTimes(1);
    expect([...host.querySelectorAll('button')].some(button => button.textContent === 'View validation report')).toBe(true);
    await act(async () => [...host.querySelectorAll('button')].find(button => button.textContent === 'View validation report')!.click());
    expect(onOpenValidationRecord).toHaveBeenCalledWith(`V${'1'.repeat(32)}`);
    const view = [...host.querySelectorAll('button')].find(button => button.textContent === 'View')!;
    await act(async () => view.click());
    expect(openDetail).toHaveBeenCalledWith(expect.objectContaining({ resourceId: 'load/nightly.yaml' }), 'SIT', expect.stringContaining('#/advanced-load?'));
    expect(host.textContent).not.toContain('Redacted read-only YAML preview');
    const schedule = [...host.querySelectorAll('button')].find(button => button.textContent === 'Schedule')!;
    await act(async () => schedule.click());
    expect(onSchedule).toHaveBeenCalledWith({ packageId: 'payments', environment: 'SIT', draftId: `C${'a'.repeat(32)}`,
      previewYaml: 'schemaVersion: att-load/v1.9\n', expiresAt: expect.any(String), executionType: 'load' });
    await act(async () => [...host.querySelectorAll('button')].find(button => button.textContent === 'Clear filters')!.click());
    expect((host.querySelector('[aria-label="Catalog Environment for selected package"]') as HTMLSelectElement).disabled).toBe(true);
  });

  it.each([
    { name: 'server failure', makeError: () => new ApiError('Validation service unavailable', { status: 503, requestId: 'REQ-503', validationId: 'V' + '9'.repeat(32) }), validationId: 'V' + '9'.repeat(32) },
    { name: 'network failure', makeError: () => new TypeError('Network request failed'), validationId: undefined },
  ])('clears old Run and Schedule readiness after a $name', async ({ makeError, validationId }) => {
    const prior = { ...unverifiedScenario(), validation: 'valid', validatedEnvironment: 'SIT', validationId: 'V' + '1'.repeat(32),
      model: 'virtualUsers', runNow: true, schedule: true, scheduleDraftId: 'C' + 'a'.repeat(32),
      schedulePreviewYaml: 'schemaVersion: att-load/v1.9\n', scheduleDraftExpiresAt: new Date(Date.now() + 60_000).toISOString() };
    const api = { listLoadCatalog: vi.fn(async () => ({ items: [prior], total: 1 })),
      validateLoadCatalogScenario: vi.fn(async () => { throw makeError(); }), listLoadJobs: vi.fn(async () => ({ items: [] })) };
    const onOpenValidationRecord = vi.fn();
    await act(async () => root.render(<LoadCatalogPage api={api as never} packages={{ status: 'ready', data: [{ packageId: 'payments' }] }}
      inlineLoadEnabled schedulingEnabled environment="SIT" onEnvironmentChange={vi.fn()} onNewLoad={vi.fn()}
      onQuickLoad={vi.fn()} onJobAccepted={vi.fn()} onOpenJob={vi.fn()} onSchedule={vi.fn()} onOpenDetail={openDetail}
      onOpenValidationRecord={onOpenValidationRecord} />));
    await flush();
    const button = (label: string) => [...host.querySelectorAll<HTMLButtonElement>('button')].find(candidate => candidate.textContent === label)!;
    expect(button('Run Now').disabled).toBe(false);expect(button('Schedule').disabled).toBe(false);
    await act(async () => button('Validate').click());await flush();
    expect(button('Run Now').disabled).toBe(true);expect(button('Schedule').disabled).toBe(true);
    expect(host.textContent).toContain('unverified');expect(host.textContent).toContain(makeError().message);
    if(validationId) {
      await act(async () => button('View validation report').click());
      expect(onOpenValidationRecord).toHaveBeenCalledWith(validationId);
    } else expect(button('View validation report')).toBeUndefined();
  });

  it('shows a durable PASS record but disables Run and Schedule when current-source approval is unavailable', async () => {
    const prior = { ...unverifiedScenario(), validation: 'valid', validatedEnvironment: 'SIT',
      validationId: 'V' + '1'.repeat(32), model: 'virtualUsers', runNow: true, schedule: true,
      scheduleDraftId: 'C' + 'a'.repeat(32), scheduleDraftExpiresAt: new Date(Date.now() + 60_000).toISOString() };
    const message = 'Current live-source approval could not be confirmed. Validate again before running or scheduling.';
    const api = {
      listLoadCatalog: vi.fn(async () => ({ items: [prior], total: 1 })),
      validateLoadCatalogScenario: vi.fn(async () => completedLoadValidation({ validation: 'unverified', applicability: 'UNVERIFIED',
        runNow: false, scheduleAvailable: false, diagnostic: message, scheduleReason: message,
        diagnostics: [{ code: 'ATT-SOURCE-APPROVAL-UNAVAILABLE', severity: 'WARN', field: 'liveSourceApproval', message }] })),
      listLoadJobs: vi.fn(async () => ({ items: [] })),
    };
    const onOpenValidationRecord = vi.fn();
    await act(async () => root.render(<LoadCatalogPage api={api as never} packages={{ status: 'ready', data: [{ packageId: 'payments' }] }}
      inlineLoadEnabled schedulingEnabled environment="SIT" onEnvironmentChange={vi.fn()} onNewLoad={vi.fn()}
      onQuickLoad={vi.fn()} onJobAccepted={vi.fn()} onOpenJob={vi.fn()} onSchedule={vi.fn()} onOpenDetail={openDetail}
      onOpenValidationRecord={onOpenValidationRecord} />));
    await flush();
    const button = (label: string) => [...host.querySelectorAll<HTMLButtonElement>('button')].find(candidate => candidate.textContent === label)!;
    await act(async () => button('Validate').click()); await flush();
    expect(host.textContent).toContain(message);
    expect(host.textContent).toContain('ATT-SOURCE-APPROVAL-UNAVAILABLE');
    expect(button('Run Now').disabled).toBe(true);
    expect(button('Schedule').disabled).toBe(true);
    await act(async () => button('View validation report').click());
    expect(onOpenValidationRecord).toHaveBeenCalledWith('V' + '1'.repeat(32));
  });

  it('keeps Run Now enabled when only Schedule draft capacity is full', async () => {
    const prior = { ...unverifiedScenario(), validation: 'valid', validatedEnvironment: 'SIT', validationId: `V${'2'.repeat(32)}`,
      model: 'virtualUsers', runNow: true, schedule: true, scheduleDraftId: `C${'b'.repeat(32)}`,
      scheduleDraftExpiresAt: new Date(Date.now() + 60_000).toISOString() };
    const message = 'Temporary Schedule draft capacity is full. Retry validation after an existing draft expires.';
    const api = {
      listLoadCatalog: vi.fn(async () => ({ items: [prior], total: 1 })),
      validateLoadCatalogScenario: vi.fn(async () => completedLoadValidation({ scheduleAvailable: false, scheduleReason: message,
        diagnostic: message, diagnostics: [{ code: 'ATT-SERVER-DRAFT-CAPACITY', severity: 'WARN', field: 'schedule', message }] })),
      listLoadJobs: vi.fn(async () => ({ items: [] })),
    };
    const onSchedule = vi.fn();
    await act(async () => root.render(<LoadCatalogPage api={api as never} packages={{ status: 'ready', data: [{ packageId: 'payments' }] }}
      inlineLoadEnabled schedulingEnabled environment="SIT" onEnvironmentChange={vi.fn()} onNewLoad={vi.fn()}
      onQuickLoad={vi.fn()} onJobAccepted={vi.fn()} onOpenJob={vi.fn()} onSchedule={onSchedule} onOpenDetail={openDetail} />));
    await flush();
    const button = (label: string) => [...host.querySelectorAll<HTMLButtonElement>('button')].find(candidate => candidate.textContent === label)!;
    await act(async () => button('Validate').click()); await flush();
    expect(button('Run Now').disabled).toBe(false);
    expect(button('Schedule').disabled).toBe(true);
    expect(host.textContent).toContain(message);
    expect(host.textContent).toContain('PASS / CURRENT');
    await act(async () => button('Schedule').click());
    expect(onSchedule).not.toHaveBeenCalled();
  });

  it('disables Schedule and requests revalidation when the catalog draft is already expired', async () => {
    const api = {
      listLoadCatalog: vi.fn(async () => ({ items: [unverifiedScenario()], total: 1 })),
      validateLoadCatalogScenario: vi.fn(async () => ({ ...completedLoadValidation(), scheduleAvailable: true,
        draftId: `C${'b'.repeat(32)}`, expiresAt: new Date(Date.now() - 1000).toISOString() })),
      listLoadJobs: vi.fn(async () => ({ items: [] })),
    };
    await act(async () => root.render(<LoadCatalogPage api={api as never} packages={{ status: 'ready', data: [{ packageId: 'payments' }] }}
      inlineLoadEnabled schedulingEnabled environment="SIT" onEnvironmentChange={vi.fn()} onNewLoad={vi.fn()}
      onQuickLoad={vi.fn()} onJobAccepted={vi.fn()} onOpenJob={vi.fn()} onSchedule={vi.fn()} onOpenDetail={openDetail} />));
    await flush();
    await act(async () => [...host.querySelectorAll('button')].find(button => button.textContent === 'Validate')!.click()); await flush();
    const schedule = [...host.querySelectorAll('button')].find(button => button.textContent === 'Schedule') as HTMLButtonElement;
    expect(schedule.disabled).toBe(true);
    expect(host.textContent).toContain('The validated Schedule draft expired. Validate this scenario again before scheduling.');
  });

  it('offers explicit policy-template validation and refreshes its catalog status', async () => {
    const template = { packageId: 'payments', resourceId: 'load/policy.yaml', path: 'load/policy.yaml', kind: 'template', validation: 'valid', model: 'arrivalRate', workloadCount: 0, sourceAvailable: true, runNow: false, schedule: false, createQuickLoad: true };
    const api = {
      listLoadCatalog: vi.fn(async (_packageId: string, input: { query?: string }) => ({
        items: [input.query ? { ...template, validation: 'invalid', diagnostic: 'Policy duration is required.' } : template], total: 1,
      })),
      listLoadJobs: vi.fn(async () => ({ items: [] })),
    };
    await act(async () => root.render(<LoadCatalogPage api={api as never} packages={{ status: 'ready', data: [{ packageId: 'payments' }] }}
      inlineLoadEnabled schedulingEnabled environment="SIT" onEnvironmentChange={vi.fn()} onNewLoad={vi.fn()}
      onQuickLoad={vi.fn()} onJobAccepted={vi.fn()} onOpenJob={vi.fn()} onSchedule={vi.fn()} onOpenDetail={openDetail} />));
    await flush();
    const validate = [...host.querySelectorAll('button')].find(button => button.textContent === 'Validate')!;
    await act(async () => validate.click());
    await flush();
    expect(api.listLoadCatalog).toHaveBeenLastCalledWith('payments', { query: 'load/policy.yaml', limit: 100 });
    expect(host.textContent).toContain('Policy duration is required.');
    expect(host.textContent).toContain('policy validation refreshed: invalid');
  });

  it('uses declared profile options and gives unverified scenarios a persistent actionable reason', async () => {
    const api = {
      getDeclaredConfiguration: vi.fn(async () => ({ environments: [
        { name: 'SIT', state: 'active' }, { name: 'UAT', state: 'active' }, { name: 'RETIRED', state: 'disabled' },
      ] })),
      listLoadCatalog: vi.fn(async () => ({ items: [unverifiedScenario()], total: 1 })),
      listLoadJobs: vi.fn(async () => ({ items: [] })),
    };
    await act(async () => root.render(<LoadCatalogPage api={api as never} packages={{ status: 'ready', data: [{ packageId: 'payments' }] }}
      inlineLoadEnabled schedulingEnabled environment="" onEnvironmentChange={vi.fn()} onNewLoad={vi.fn()}
      onQuickLoad={vi.fn()} onJobAccepted={vi.fn()} onOpenJob={vi.fn()} onSchedule={vi.fn()} onOpenDetail={openDetail} />));
    await flush();
    const environment = host.querySelector<HTMLSelectElement>('[aria-label="Catalog Environment for payments"]')!;
    expect([...environment.options].map(option => option.value)).toEqual(['', 'SIT', 'UAT']);
    expect(host.querySelector('input[aria-label="Catalog Environment"]')).toBeNull();
    expect(host.textContent).toContain('Validate for Package default before running or scheduling.');
    expect(host.textContent).not.toContain('Scheduling disabled by Server policy.');
    expect((host.querySelector('button') as HTMLButtonElement).disabled).toBe(false);
  });

  it('keeps invalid diagnostics and a View details route beside disabled scenario actions', async () => {
    const invalid = { ...unverifiedScenario(), validation: 'invalid', diagnostic: 'Target dependency is missing.', requestId: 'REQ-42',
      diagnostics: [{ code: 'ATT-LOAD-TARGET', summary: 'Target dependency is missing.', field: 'workloads[0].target.id', suggestion: 'Choose a registered target.' }] };
    const api = { listLoadCatalog: vi.fn(async () => ({ items: [invalid], total: 1 })), listLoadJobs: vi.fn(async () => ({ items: [] })) };
    openDetail.mockReset();
    await act(async () => root.render(<LoadCatalogPage api={api as never} packages={{ status: 'ready', data: [{ packageId: 'payments' }] }}
      inlineLoadEnabled schedulingEnabled environment="" onEnvironmentChange={vi.fn()} onNewLoad={vi.fn()}
      onQuickLoad={vi.fn()} onJobAccepted={vi.fn()} onOpenJob={vi.fn()} onSchedule={vi.fn()} onOpenDetail={openDetail} />));
    await flush();
    expect(host.textContent).toContain('Request ID: REQ-42');
    expect(host.textContent).toContain('Choose a registered target.');
    expect(host.textContent).toContain('Validation failed. Review the diagnostic details before running or scheduling.');
    const runNow = [...host.querySelectorAll('button')].find(button => button.textContent === 'Run Now')! as HTMLButtonElement;
    expect(runNow.disabled).toBe(true);
    const details = [...host.querySelectorAll('button')].find(button => button.textContent === 'View details')!;
    await act(async () => details.click());
    expect(openDetail).toHaveBeenCalledWith(expect.objectContaining({ resourceId: 'load/nightly.yaml' }), '', expect.stringContaining('#/advanced-load'));
  });

  it('ignores stale validation results after the environment changes', async () => {
    let resolveValidation: (value: { validation: string }) => void = () => {};
    const api = {
      listLoadCatalog: vi.fn(async () => ({ items: [unverifiedScenario()], total: 1 })),
      validateLoadCatalogScenario: vi.fn(() => new Promise<{ validation: string }>(resolve => { resolveValidation = resolve; })),
      getLoadSource: vi.fn(async () => ({ available: true, text: '', redacted: true })),
      submitLoadScenario: vi.fn(async () => ({ jobId: 'JOB-LOAD' })),
      listLoadJobs: vi.fn(async () => ({ items: [] })),
    };
    await act(async () => root.render(<LoadCatalogPage api={api as never} packages={{ status: 'ready', data: [{ packageId: 'payments' }] }}
      inlineLoadEnabled schedulingEnabled environment="SIT" onEnvironmentChange={vi.fn()} onNewLoad={vi.fn()}
      onQuickLoad={vi.fn()} onJobAccepted={vi.fn()} onOpenJob={vi.fn()} onSchedule={vi.fn()} onOpenDetail={openDetail} />));
    await flush();

    const validate = [...host.querySelectorAll('button')].find(button => button.textContent === 'Validate')!;
    await act(async () => validate.click());
    await flush();
    const environmentInput = [...host.querySelectorAll('select')].find(input => input.value === 'SIT')!;
    await act(async () => {
      Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype, 'value')?.set?.call(environmentInput, '');
      environmentInput.dispatchEvent(new Event('change', { bubbles: true }));
    });
    await act(async () => resolveValidation(completedLoadValidation()));
    await flush();

    expect(api.validateLoadCatalogScenario).toHaveBeenCalledWith('payments', 'load/nightly.yaml', 'SIT');
    const runNow = [...host.querySelectorAll('button')].find(button => button.textContent === 'Run Now')! as HTMLButtonElement;
    expect(runNow.disabled).toBe(true);
    expect(host.textContent).toContain('unverified');
  });

  it('finishes an initial catalog request when the environment changes', async () => {
    let resolveCatalog: ((page: unknown) => void) | undefined;
    const api = {
      listLoadCatalog: vi.fn(() => new Promise(resolve => { resolveCatalog = resolve; })),
      listLoadJobs: vi.fn(async () => ({ items: [] })),
    };
    await act(async () => root.render(<LoadCatalogPage api={api as never} packages={{ status: 'ready', data: [{ packageId: 'payments' }] }}
      inlineLoadEnabled schedulingEnabled environment="SIT" onEnvironmentChange={vi.fn()} onNewLoad={vi.fn()}
      onQuickLoad={vi.fn()} onJobAccepted={vi.fn()} onOpenJob={vi.fn()} onSchedule={vi.fn()} onOpenDetail={openDetail} />));
    const environmentInput = [...host.querySelectorAll('select')].find(input => input.value === 'SIT')!;
    await act(async () => {
      Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype, 'value')?.set?.call(environmentInput, '');
      environmentInput.dispatchEvent(new Event('change', { bubbles: true }));
    });
    await act(async () => resolveCatalog!({ items: [unverifiedScenario()], total: 1 }));
    await flush();
    expect(host.textContent).not.toContain('Discovering package Load YAML resources');
    expect(host.textContent).toContain('load/nightly.yaml');
    const refresh = [...host.querySelectorAll('button')].find(button => button.textContent === 'Refresh resources')! as HTMLButtonElement;
    expect(refresh.disabled).toBe(false);
  });

  it('finishes Load more when the environment changes', async () => {
    let resolveAppend: ((page: unknown) => void) | undefined;
    const api = {
      listLoadCatalog: vi.fn((_packageId: string, input: { cursor?: string }) => input.cursor
        ? new Promise(resolve => { resolveAppend = resolve; })
        : Promise.resolve({ items: [unverifiedScenario()], total: 2, nextCursor: 'next' })),
      listLoadJobs: vi.fn(async () => ({ items: [] })),
    };
    await act(async () => root.render(<LoadCatalogPage api={api as never} packages={{ status: 'ready', data: [{ packageId: 'payments' }] }}
      inlineLoadEnabled schedulingEnabled environment="SIT" onEnvironmentChange={vi.fn()} onNewLoad={vi.fn()}
      onQuickLoad={vi.fn()} onJobAccepted={vi.fn()} onOpenJob={vi.fn()} onSchedule={vi.fn()} onOpenDetail={openDetail} />));
    await flush();
    const loadMore = [...host.querySelectorAll('button')].find(button => button.textContent === 'Load more scenarios')! as HTMLButtonElement;
    await act(async () => loadMore.click());
    const environmentInput = [...host.querySelectorAll('select')].find(input => input.value === 'SIT')!;
    await act(async () => {
      Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype, 'value')?.set?.call(environmentInput, '');
      environmentInput.dispatchEvent(new Event('change', { bubbles: true }));
    });
    await act(async () => resolveAppend!({ items: [unverifiedScenario('load/next.yaml')], total: 2, nextCursor: 'next-again' }));
    await flush();
    const updatedLoadMore = [...host.querySelectorAll('button')].find(button => button.textContent === 'Load more scenarios')! as HTMLButtonElement;
    expect(updatedLoadMore.disabled).toBe(false);
    expect(updatedLoadMore.textContent).toBe('Load more scenarios');
    expect(host.textContent).toContain('load/next.yaml');
  });

  it('finishes a package retry when the environment changes', async () => {
    let resolveRetry: ((page: unknown) => void) | undefined;
    let attempts = 0;
    const api = {
      listLoadCatalog: vi.fn(() => ++attempts === 1
        ? Promise.reject(new Error('Catalog unavailable'))
        : new Promise(resolve => { resolveRetry = resolve; })),
      listLoadJobs: vi.fn(async () => ({ items: [] })),
    };
    await act(async () => root.render(<LoadCatalogPage api={api as never} packages={{ status: 'ready', data: [{ packageId: 'payments' }] }}
      inlineLoadEnabled schedulingEnabled environment="SIT" onEnvironmentChange={vi.fn()} onNewLoad={vi.fn()}
      onQuickLoad={vi.fn()} onJobAccepted={vi.fn()} onOpenJob={vi.fn()} onSchedule={vi.fn()} onOpenDetail={openDetail} />));
    await flush();
    const retry = [...host.querySelectorAll('button')].find(button => button.textContent === 'Retry payments')!;
    await act(async () => retry.click());
    const environmentInput = [...host.querySelectorAll('select')].find(input => input.value === 'SIT')!;
    await act(async () => {
      Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype, 'value')?.set?.call(environmentInput, '');
      environmentInput.dispatchEvent(new Event('change', { bubbles: true }));
    });
    await act(async () => resolveRetry!({ items: [unverifiedScenario()], total: 1 }));
    await flush();
    expect(host.textContent).not.toContain('Retrying…');
    expect(host.textContent).not.toContain('payments: Catalog unavailable');
    expect(host.textContent).toContain('load/nightly.yaml');
  });

  it('aborts stale catalog appends when the search changes', async () => {
    let appendSignal: AbortSignal | null = null;
    let resolveAppend: ((page: unknown) => void) | undefined;
    let resolveSearch: ((page: unknown) => void) | undefined;
    const api = {
      listLoadCatalog: vi.fn((_packageId: string, input: { query?: string; cursor?: string }, signal: AbortSignal) => {
        if (input.cursor) {
          appendSignal = signal;
          return new Promise(resolve => { resolveAppend = resolve; });
        }
        if (input.query) return new Promise(resolve => { resolveSearch = resolve; });
        return Promise.resolve({ items: [unverifiedScenario()], total: 1, nextCursor: 'next-a' });
      }),
      listLoadJobs: vi.fn(async () => ({ items: [] })),
    };
    await act(async () => root.render(<LoadCatalogPage api={api as never} packages={{ status: 'ready', data: [{ packageId: 'payments' }] }}
      inlineLoadEnabled schedulingEnabled environment="SIT" onEnvironmentChange={vi.fn()} onNewLoad={vi.fn()}
      onQuickLoad={vi.fn()} onJobAccepted={vi.fn()} onOpenJob={vi.fn()} onSchedule={vi.fn()} onOpenDetail={openDetail} />));
    await flush();
    const loadMore = [...host.querySelectorAll('button')].find(button => button.textContent === 'Load more scenarios')!;
    await act(async () => loadMore.click());
    expect(appendSignal).not.toBeNull();

    const searchInput = [...host.querySelectorAll('input')].find(input => input.type === 'search')!;
    await act(async () => {
      Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')?.set?.call(searchInput, 'nightly');
      searchInput.dispatchEvent(new Event('input', { bubbles: true }));
    });
    await act(async () => resolveSearch!({ items: [unverifiedScenario('search-result.yaml')], total: 1 }));
    await act(async () => resolveAppend!({ items: [{ ...unverifiedScenario('stale.yaml') }], total: 2, nextCursor: 'stale-cursor' }));
    await flush();
    expect(api.listLoadCatalog).toHaveBeenCalledWith('payments', { query: 'nightly', cursor: undefined, limit: 100 }, expect.anything());
    expect(appendSignal!.aborted).toBe(true);
    expect(host.textContent).toContain('search-result.yaml');
    expect(host.textContent).not.toContain('stale.yaml');
    expect([...host.querySelectorAll('button')].some(button => button.textContent === 'Load more scenarios')).toBe(false);
  });

  it('keeps healthy package resources available without fetching job history when one package fails, with package retry', async () => {
    sessionStorage.setItem('att.catalog.scope', JSON.stringify({mode:'all'}));
    let brokenAttempts = 0;
    let healthyPages = 0;
    const api = {
      listLoadCatalog: vi.fn(async (packageId: string) => {
        if (packageId === 'broken' && brokenAttempts++ === 0) throw new ApiError('Worker configuration is missing', {
          status: 422, code: 'ATT-CFG-001', diagnostics: [{ code: 'ATT-CFG-001', suggestion: 'Configure required Tomcat environment variables.' }],
        });
        return { items: [{ ...unverifiedScenario(healthyPages++ ? 'load/healthy-next.yaml' : 'load/healthy.yaml'), packageId }], total: 1,
          ...(packageId === 'healthy' && healthyPages === 1 ? { nextCursor: 'healthy-next' } : {}) };
      }),
      listLoadJobs: vi.fn(async () => ({ items: [{ jobId: 'JOB-LOAD-1', packageId: 'healthy', status: 'SUCCESS', createdAt: '2026-01-01T00:00:00Z' }] })),
    };
    await act(async () => root.render(<LoadCatalogPage api={api as never} packages={{ status: 'ready', data: [{ packageId: 'broken' }, { packageId: 'healthy' }] }}
      inlineLoadEnabled schedulingEnabled environment="SIT" onEnvironmentChange={vi.fn()} onNewLoad={vi.fn()}
      onQuickLoad={vi.fn()} onJobAccepted={vi.fn()} onOpenJob={vi.fn()} onSchedule={vi.fn()} onOpenDetail={openDetail} />));
    await flush();

    expect(host.textContent).toContain('load/healthy.yaml');
    expect(host.textContent).not.toContain('JOB-LOAD-1');
    expect(api.listLoadJobs).not.toHaveBeenCalled();
    expect(host.textContent).toContain('broken: Worker configuration is missing');
    expect(host.textContent).toContain('Configure required Tomcat environment variables.');
    const loadMore = [...host.querySelectorAll('button')].find(button => button.textContent === 'Load more scenarios')!;
    await act(async () => loadMore.click());
    await flush();
    expect(host.textContent).toContain('broken: Worker configuration is missing');
    expect([...host.querySelectorAll('button')].some(button => button.textContent === 'Retry broken')).toBe(true);
    const retry = [...host.querySelectorAll('button')].find(button => button.textContent === 'Retry broken')!;
    await act(async () => retry.click());
    await flush();
    expect(api.listLoadCatalog).toHaveBeenCalledTimes(4);
    expect(api.listLoadCatalog.mock.calls.map(([packageId]) => packageId)).toEqual(['broken', 'healthy', 'healthy', 'broken']);
    expect(host.textContent).not.toContain('Retry broken');
  });

  it('clears old-query retry controls and ignores a detached retry while the new search is loading', async () => {
    sessionStorage.setItem('att.catalog.scope', JSON.stringify({mode:'all'}));
    let resolveSearchPackage: ((page: unknown) => void) | undefined;
    let brokenAttempts = 0;
    const api = {
      listLoadCatalog: vi.fn((packageId: string, input: { query?: string }) => {
        if (!input.query && packageId === 'broken' && brokenAttempts++ === 0) return Promise.reject(new Error('Old query failed'));
        if (input.query === 'nightly' && packageId === 'broken') return new Promise(resolve => { resolveSearchPackage = resolve; });
        return Promise.resolve({ items: [{ ...unverifiedScenario(input.query ? 'load/nightly-healthy.yaml' : 'load/healthy.yaml'), packageId }], total: 1 });
      }),
      listLoadJobs: vi.fn(async () => ({ items: [] })),
    };
    await act(async () => root.render(<LoadCatalogPage api={api as never} packages={{ status: 'ready', data: [{ packageId: 'broken' }, { packageId: 'healthy' }] }}
      inlineLoadEnabled schedulingEnabled environment="SIT" onEnvironmentChange={vi.fn()} onNewLoad={vi.fn()}
      onQuickLoad={vi.fn()} onJobAccepted={vi.fn()} onOpenJob={vi.fn()} onSchedule={vi.fn()} onOpenDetail={openDetail} />));
    await flush();
    const staleRetry = [...host.querySelectorAll('button')].find(button => button.textContent === 'Retry broken')!;
    const search = host.querySelector('input[type="search"]')!;
    await act(async () => {
      Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')?.set?.call(search, 'nightly');
      search.dispatchEvent(new Event('input', { bubbles: true }));
    });
    expect([...host.querySelectorAll('button')].some(button => button.textContent === 'Retry broken')).toBe(false);
    const callsBeforeStaleRetry = api.listLoadCatalog.mock.calls.length;
    await act(async () => staleRetry.click());
    expect(api.listLoadCatalog.mock.calls).toHaveLength(callsBeforeStaleRetry);
    await act(async () => resolveSearchPackage!({ items: [{ ...unverifiedScenario('load/nightly.yaml'), packageId: 'broken' }], total: 1 }));
    await flush();
    expect(host.textContent).toContain('load/nightly.yaml');
    expect(host.textContent).toContain('load/nightly-healthy.yaml');
    expect(api.listLoadCatalog.mock.calls.filter(([, input]) => input.query === 'nightly').map(([packageId]) => packageId)).toEqual(['broken', 'healthy']);
  });
});
