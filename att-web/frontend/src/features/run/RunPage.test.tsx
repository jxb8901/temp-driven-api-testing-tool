// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { RunPage } from './RunPage';
import { api } from '../../api';
import { AppShellContext } from '../../AppShell';
import { NavigationGuardContext, type NavigationGuardApi } from '../../router';
import { ApiError } from '../../types';
import type { DebugFormResponse, JsonObject, ResourceIdentity } from '../explorer/types';
import type { ValidatedScheduleIntent } from '../schedules/types';
vi.mock('../../api', () => ({ api: { previewRun: vi.fn(), submitRun: vi.fn(), listResources: vi.fn(), getDeclaredConfiguration: vi.fn(), getPackageManifest: vi.fn(), getDebugForm: vi.fn(), getJobReplayEditorDraft: vi.fn(), createJobReplayDraft: vi.fn(), rerunJob: vi.fn() } }));
vi.mock('../code/CodeEditor', () => ({ CodeEditor: ({ label, value, readOnly, onChange }: { label: string; value: string; readOnly?: boolean; onChange?: (value: string) => void }) => <textarea aria-label={label} value={value} readOnly={readOnly} onChange={e => onChange?.(e.target.value)} /> }));
globalThis.IS_REACT_ACT_ENVIRONMENT = true;
let host: HTMLDivElement; let root: Root;
const onAccepted = vi.fn(); const onSchedule = vi.fn((_intent: ValidatedScheduleIntent) => true); const release = vi.fn();
const guard = { registerUnsavedChanges: vi.fn(() => release) } as unknown as NavigationGuardApi;
function liveSourceApproval(sourceDigest = 'a'.repeat(64)) {
  return {
    schemaVersion: 'att-live-source-approval/v1', status: 'validated', dispatchable: false,
    identity: {
      schemaVersion: 'att-live-execution-identity/v1', sourceDigest, definitionDigest: 'b'.repeat(64),
      packageId: 'payments', packageRegistryRevision: 'revision-1', packageRegistryGeneration: 1,
      globalConfigPath: '/srv/att/global-config.json', environment: 'SIT', serverVersion: '4.7.0',
      serverCommit: 'commit-1', workerSchemaRegistryDigest: 'c'.repeat(64), principal: 'jeffrey',
      executionFingerprint: 'd'.repeat(64), expiresAt: new Date(Date.now() + 60_000).toISOString(),
    },
  };
}
beforeEach(async () => {
  vi.clearAllMocks(); vi.mocked(api.previewRun).mockResolvedValue({ draftId: 'R123', preview: { selectedCaseIds: ['cases.default.C1'] },
    expiresAt: new Date(Date.now() + 60_000).toISOString() });
  vi.mocked(api.listResources).mockResolvedValue({ items: [], total: 0, nextCursor: null });
  vi.mocked(api.submitRun).mockResolvedValue({ jobId: 'J123' });
  vi.mocked(api.getJobReplayEditorDraft).mockReset();
  vi.mocked(api.createJobReplayDraft).mockReset();
  vi.mocked(api.rerunJob).mockReset();
  vi.mocked(api.getDeclaredConfiguration).mockResolvedValue({ environments: [{ name: 'SIT', state: 'active' }, { name: 'UAT', state: 'active' }] });
  vi.mocked(api.getPackageManifest).mockResolvedValue({packageId:'payments',present:true,manifestDigest:'a'.repeat(64),environment:'SIT',environmentOrigin:'package'});
  vi.mocked(api.getDebugForm).mockImplementation(async identity => ({
    target: { type: identity.type as 'template' | 'flow' | 'tool', id: identity.resourceId }, input: {},
  }));
  host = document.createElement('div'); document.body.append(host); root = createRoot(host);
  await act(async () => root.render(<AppShellContext.Provider value={{ authContextKey: 'alice:USER:session-1:policy-1' } as never}>
    <NavigationGuardContext.Provider value={guard}><RunPage packageId="payments" onAccepted={onAccepted} onSchedule={onSchedule} schedulingEnabled /></NavigationGuardContext.Provider>
  </AppShellContext.Provider>));
});
afterEach(async () => { await act(async () => root.unmount()); host.remove(); });
function control(label: string) { return [...host.querySelectorAll('label')].find(item => item.textContent?.startsWith(label))!.querySelector('input,select') as HTMLInputElement | HTMLSelectElement; }
async function change(label: string, value: string) {
  const element = control(label); const setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(element), 'value')!.set!;
  await act(async () => { setter.call(element, value); element.dispatchEvent(new Event(element.tagName === 'SELECT' ? 'change' : 'input', { bubbles: true })); });
}
async function changeTextarea(label: string, value: string) {
  const element=textarea(label);
  await act(async () => {
    Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value')!.set!.call(element, value);
    element.dispatchEvent(new Event('input', { bubbles: true }));
  });
}
function textarea(label: string) { return [...host.querySelectorAll('label')].find(item=>item.textContent?.startsWith(label))!.querySelector('textarea')!; }
async function click(name: string) { const button = [...host.querySelectorAll('button')].find(item => item.textContent === name)!; await act(async () => button.click()); }
async function settleDebugForm(milliseconds = 220) { await act(async () => { await new Promise(resolve => window.setTimeout(resolve, milliseconds)); }); }
async function renderTarget(type: 'template' | 'flow' | 'tool', resourceId = 'resource-id', logicalId = 'payment.flow', environment = 'SIT') {
  await act(async () => root.render(<AppShellContext.Provider value={{ authContextKey: 'alice:USER:session-1:policy-1' } as never}><NavigationGuardContext.Provider value={guard}><RunPage key={`target:${type}:${resourceId}:${environment}`} packageId="payments"
    initialTarget={{ type, resourceId, logicalId }} initialEnvironment={environment} onAccepted={onAccepted} onSchedule={onSchedule} schedulingEnabled />
  </NavigationGuardContext.Provider></AppShellContext.Provider>));
}
it('validates before submit and clears review when the environment changes', async () => {
  await change('Target ID', 'cases.default.C1');
  expect(api.previewRun).not.toHaveBeenCalled(); expect(api.submitRun).not.toHaveBeenCalled();
  await click('Validate');
  expect(api.previewRun).toHaveBeenCalledWith({ schemaVersion: 'att-execution/v1', executionType: 'run', packageId: 'payments', target: { type: 'case', id: 'cases.default.C1' }, options: { debug: false } });
  expect(host.textContent).toContain('Validation passed'); expect(api.submitRun).not.toHaveBeenCalled();
  await change('Environment', 'UAT'); expect(host.querySelector('[aria-label="Review RUN"]')).toBeNull();
  await click('Validate'); await click('Run Now');
  expect(api.submitRun).toHaveBeenCalledTimes(1); expect(api.submitRun).toHaveBeenCalledWith({ packageId: 'payments', draftId: 'R123' });
  expect(onAccepted).toHaveBeenCalledWith({ packageId: 'payments', jobId: 'J123' });
});
it('keeps the validated RUN review retryable after a queue-capacity rejection', async () => {
  vi.mocked(api.submitRun)
    .mockRejectedValueOnce(new ApiError('Worker capacity is full; retry after a Worker completes',
      { status: 429, code: 'ATT-SERVER-CAPACITY-EXCEEDED' }))
    .mockResolvedValueOnce({ jobId: 'J-retry' });
  await change('Target ID', 'cases.default.C1');
  await click('Validate');
  await click('Run Now');

  expect(host.querySelector('[role="alert"]')?.textContent)
    .toContain('Worker capacity is full; retry after a Worker completes');
  expect(host.querySelector('[aria-label="Review RUN"]')).not.toBeNull();
  expect(onAccepted).not.toHaveBeenCalled();
  expect(api.submitRun).toHaveBeenCalledTimes(1);

  await click('Run Now');
  expect(api.submitRun).toHaveBeenCalledTimes(2);
  expect(api.submitRun).toHaveBeenLastCalledWith({ packageId: 'payments', draftId: 'R123' });
  expect(onAccepted).toHaveBeenCalledWith({ packageId: 'payments', jobId: 'J-retry' });
});
it('compares RUN identity only after explicit Package refresh and a separate same-context validation', async () => {
  vi.mocked(api.previewRun)
    .mockResolvedValueOnce({ draftId: 'R1', preview: {}, liveSourceApproval: liveSourceApproval() })
    .mockResolvedValueOnce({ draftId: 'R2', preview: {}, liveSourceApproval: liveSourceApproval() })
    .mockResolvedValueOnce({ draftId: 'R3', preview: {}, liveSourceApproval: liveSourceApproval('e'.repeat(64)) })
    .mockResolvedValueOnce({ draftId: 'R4', preview: {}, liveSourceApproval: liveSourceApproval('e'.repeat(64)) });

  await click('Validate');
  expect(host.textContent).toContain('Unknown outside this validation');
  expect(api.previewRun).toHaveBeenCalledTimes(1);

  await click('Refresh Package for status');
  expect(api.listResources).toHaveBeenCalledWith('payments', { limit: 1, refresh: true }, expect.any(AbortSignal));
  expect(api.previewRun).toHaveBeenCalledTimes(1);
  expect(api.submitRun).not.toHaveBeenCalled();

  await click('Validate');
  expect(host.textContent).toContain('Current source identity');
  expect(host.textContent).toContain('Current');
  expect(api.previewRun).toHaveBeenCalledTimes(2);

  await click('Refresh Package for status');
  expect(api.previewRun).toHaveBeenCalledTimes(2);
  await click('Validate');
  expect(host.textContent).toContain('Stale');
  expect(api.previewRun).toHaveBeenCalledTimes(3);

  await change('Target ID', 'cases.other');
  await click('Validate');
  expect(host.textContent).toContain('Unknown outside this validation');
  expect(api.previewRun).toHaveBeenCalledTimes(4);
  expect(api.submitRun).not.toHaveBeenCalled();
  expect(onSchedule).not.toHaveBeenCalled();
});
it('clears package-specific environment and target when changing the RUN package', async () => {
  await change('Environment', 'UAT');
  await change('Target ID', 'cases.default.C1');
  await click('Validate');
  expect(host.querySelector('[aria-label="Review RUN"]')).not.toBeNull();
  await change('Package ID', 'ledger');
  expect(control('Environment').value).toBe('');
  expect(control('Target ID').value).toBe('');
  expect(host.querySelector('[aria-label="Review RUN"]')).toBeNull();
});
it('schedules the reviewed snapshot and diagnostic changes do not execute', async () => {
  await change('Target type', 'flow'); await change('Target ID', 'payment.flow');
  await settleDebugForm();
  await click('Validate'); await click('Schedule…');
  expect(onSchedule).toHaveBeenCalledWith(expect.objectContaining({ draftId: 'R123', expiresAt: expect.any(String), executionType: 'run', target: { type: 'flow', id: 'payment.flow' } }));
  expect(api.submitRun).not.toHaveBeenCalled();
  await act(async () => (control('Debug diagnostics') as HTMLInputElement).click());
  expect(host.querySelector('[aria-label="Review RUN"]')).toBeNull();
  await click('Validate'); expect(api.previewRun).toHaveBeenLastCalledWith(expect.objectContaining({ options: { debug: true } }));
});
it('schedules a mixed-version resource fallback as legacy Debug', async () => {
  vi.mocked(api.previewRun).mockResolvedValueOnce({ draftId: 'D123', preview: { target: { type: 'flow', id: 'payment.flow' } },
    expiresAt: new Date(Date.now() + 60_000).toISOString() });
  await change('Target type', 'flow'); await change('Target ID', 'payment.flow');
  await settleDebugForm();
  await click('Validate'); await click('Schedule…');
  expect(onSchedule).toHaveBeenCalledWith(expect.objectContaining({ draftId: 'D123', expiresAt: expect.any(String), executionType: 'run', legacyDebug: true }));
});

it.each(['case', 'template', 'flow', 'tool', 'batch'])('preserves the validated %s selection and Debug option when scheduling', async targetType => {
  await change('Target type', targetType);
  await change('Environment', 'SIT');
  if (targetType !== 'batch') await change('Target ID', 'selected.target');
  if (targetType === 'template' || targetType === 'flow' || targetType === 'tool') await settleDebugForm();
  await act(async () => (control('Debug diagnostics') as HTMLInputElement).click());
  if (targetType === 'batch') {
    const selection = host.querySelector('textarea[aria-label="Case selection"]')!;
    await act(async () => {
      Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value')!.set!.call(selection, '{"suites":["payments"],"tags":["smoke"],"caseIds":["C1","C3"]}');
      selection.dispatchEvent(new Event('input', { bubbles: true }));
    });
  }
  await click('Validate');
  const validated = vi.mocked(api.previewRun).mock.calls.at(-1)![0];
  expect(validated).toMatchObject({ executionType: 'run', environment: 'SIT', options: { debug: true } });
  if (targetType === 'batch') expect(validated.selection).toEqual({ suites: ['payments'], tags: ['smoke'], caseIds: ['C1', 'C3'] });
  else expect(validated.target).toEqual({ type: targetType, id: 'selected.target' });
  await click('Schedule…');
  expect(onSchedule).toHaveBeenLastCalledWith(expect.objectContaining({ executionType: 'run', draftId: 'R123', environment: 'SIT' }));
  expect(api.previewRun).toHaveBeenCalledTimes(1);
  expect(api.submitRun).not.toHaveBeenCalled();
});

it.each([
  { type: 'flow' as const, targetId: 'payment.flow', group: 'Variables', input: { inputs: { amount: 5, credential: { $attDebugKeepDefault: '/inputs/credential' } }, vars: { region: 'SIT' } } as JsonObject },
  { type: 'tool' as const, targetId: 'lookup-customer', group: 'Tool arguments', input: { inputs: { requestId: 'R1' }, arguments: { limit: 3 } } as JsonObject },
])('loads safe typed $type defaults and validates them with the canonical target', async fixture => {
  vi.mocked(api.getDebugForm).mockResolvedValue({ target: { type: fixture.type, id: fixture.targetId }, input: fixture.input, redacted: true });
  await renderTarget(fixture.type, 'resource-123', fixture.targetId);
  await settleDebugForm();

  expect(api.getDebugForm).toHaveBeenCalledWith({ packageId: 'payments', type: fixture.type, resourceId: 'resource-123' }, 'SIT', expect.any(AbortSignal));
  expect(host.textContent).toContain(fixture.group);
  expect(host.textContent).toContain('Hidden package defaults remain protected');
  if (fixture.type === 'flow') expect(host.textContent).toContain('Keep hidden package default');
  await click('Validate');
  expect(api.previewRun).toHaveBeenCalledWith(expect.objectContaining({ target: { type: fixture.type, id: fixture.targetId }, input: fixture.input }));
  await click('Run Now');
  expect(api.submitRun).toHaveBeenCalledWith({ packageId: 'payments', draftId: 'R123' });
});

it('refreshes defaults on environment changes and ignores an older response', async () => {
  let resolveSit!: (form: DebugFormResponse) => void;
  const sitResponse = new Promise<DebugFormResponse>(resolve => { resolveSit = resolve; });
  vi.mocked(api.getDebugForm).mockImplementation((_identity: ResourceIdentity, environment?: string) => environment === 'SIT'
    ? sitResponse
    : Promise.resolve({ target: { type: 'flow', id: 'payment.flow' }, input: { inputs: { amount: 9 }, vars: { region: 'UAT' } } }));
  await renderTarget('flow', 'resource-123', 'payment.flow');
  await settleDebugForm();
  expect(api.getDebugForm).toHaveBeenCalledTimes(1);

  await change('Environment', 'UAT');
  await settleDebugForm();
  resolveSit({ target: { type: 'flow', id: 'payment.flow' }, input: { inputs: { amount: 1 }, vars: { region: 'SIT' } } });
  await act(async () => { await sitResponse; });

  expect(api.getDebugForm).toHaveBeenCalledTimes(2);
  expect(api.getDebugForm).toHaveBeenLastCalledWith({ packageId: 'payments', type: 'flow', resourceId: 'resource-123' }, 'UAT', expect.any(AbortSignal));
  expect((host.querySelector('[aria-label="amount value"]') as HTMLInputElement).value).toBe('9');
  await click('Validate');
  expect(api.previewRun).toHaveBeenLastCalledWith(expect.objectContaining({ environment: 'UAT', input: { inputs: { amount: 9 }, vars: { region: 'UAT' } } }));
  await click('Schedule…');
  expect(onSchedule).toHaveBeenCalledWith(expect.objectContaining({ environment: 'UAT', target: { type: 'flow', id: 'payment.flow' } }));
});

it('prefills a safe RUN replay from an opaque draft reference and validates typed overrides', async () => {
  vi.mocked(api.getJobReplayEditorDraft).mockResolvedValue({
    schemaVersion:'att-job-replay-draft/v1',draftRef:'R0123456789ABCDEF0123456789ABCDEF',sourceJobId:'J0123456789ABCDEF',packageId:'payments',executionType:'run',sourcePolicy:'current',
    originalRevision:'a'.repeat(64),currentRevision:'b'.repeat(64),configuration:{environment:'SIT',environmentOrigin:'package'},expiresAt:new Date(Date.now()+60000).toISOString(),missingFields:[],
    definition:{schemaVersion:'att-execution/v1',executionType:'run',packageId:'payments',environment:'SIT',target:{type:'tool',id:'lookup-customer'},input:{inputs:{requestId:'R1'},arguments:{limit:3}},options:{debug:true,failFast:true}},
  });
  vi.mocked(api.getDebugForm).mockResolvedValue({target:{type:'tool',id:'lookup-customer'},input:{inputs:{requestId:'default'},arguments:{limit:1}}});
  vi.mocked(api.createJobReplayDraft).mockResolvedValue({jobId:'J0123456789ABCDEF',available:true,sourcePolicy:'current',intentId:'intent',draftId:'R123',
    originalRevision:'a'.repeat(64),currentRevision:'b'.repeat(64),preview:{draftId:'R123',preview:{target:{type:'tool',id:'lookup-customer'}},expiresAt:new Date(Date.now()+60000).toISOString()}});
  await act(async () => root.render(<NavigationGuardContext.Provider value={guard}><RunPage packageId="payments" replayDraftId="R0123456789ABCDEF0123456789ABCDEF" replaySourceJobId="J0123456789ABCDEF" onAccepted={onAccepted} onSchedule={onSchedule} schedulingEnabled /></NavigationGuardContext.Provider>));
  await settleDebugForm();
  expect(api.getJobReplayEditorDraft).toHaveBeenCalledWith('J0123456789ABCDEF','R0123456789ABCDEF0123456789ABCDEF');
  expect((control('Package ID') as HTMLInputElement).disabled).toBe(true);
  expect(host.textContent).toContain("Replay uses the source Job's Package");
  expect((control('Target ID') as HTMLInputElement).value).toBe('lookup-customer');
  expect((control('Environment') as HTMLSelectElement).value).toBe('');
  expect(host.textContent).toContain('Resolved Environment: SIT · Origin: Package Manifest');
  expect(api.getPackageManifest).toHaveBeenLastCalledWith('payments','effective',undefined,expect.any(AbortSignal));
  expect((control('Debug diagnostics') as HTMLInputElement).checked).toBe(true);
  expect((control('Stop after the first failed Case') as HTMLInputElement).checked).toBe(true);
  expect((host.querySelector('input[aria-label="limit value"]') as HTMLInputElement).value).toBe('3');
  await click('Validate');
  expect(api.createJobReplayDraft).toHaveBeenCalledWith('J0123456789ABCDEF',{sourcePolicy:'current',overrides:expect.objectContaining({environment:'',options:{debug:true,failFast:true},target:{type:'tool',id:'lookup-customer'},input:{inputs:{requestId:'R1'},arguments:{limit:3}}})});
  expect(host.textContent).toContain('Review changes from the source Job');
});

it('keeps default RUN controls disabled until the authorized replay draft is applied', async () => {
  let resolveDraft!:(draft:import('../load/types').JobReplayEditorDraft)=>void;
  vi.mocked(api.getJobReplayEditorDraft).mockReturnValue(new Promise(resolve=>{resolveDraft=resolve;}));
  await act(async()=>root.render(<NavigationGuardContext.Provider value={guard}><RunPage packageId="payments" replayDraftId="R0123456789ABCDEF0123456789ABCDEF" replaySourceJobId="J0123456789ABCDEF" onAccepted={onAccepted} onSchedule={onSchedule} schedulingEnabled /></NavigationGuardContext.Provider>));
  expect(host.textContent).toContain('Loading the authorized Job draft');
  expect(host.querySelector('.att-run-definition')?.getAttribute('disabled')).not.toBeNull();
  expect([...host.querySelectorAll('button')].find(button=>button.textContent==='Validate')?.matches(':disabled')).toBe(true);
  await act(async()=>resolveDraft({schemaVersion:'att-job-replay-draft/v1',draftRef:'R0123456789ABCDEF0123456789ABCDEF',sourceJobId:'J0123456789ABCDEF',packageId:'payments',executionType:'run',sourcePolicy:'current',
    originalRevision:'a'.repeat(64),currentRevision:'b'.repeat(64),configuration:{environment:'SIT',environmentOrigin:'package'},expiresAt:new Date(Date.now()+60000).toISOString(),missingFields:[],
    definition:{schemaVersion:'att-execution/v1',executionType:'run',packageId:'payments',environment:'SIT',target:{type:'tool',id:'lookup-customer'},input:{inputs:{requestId:'R1'}},options:{debug:false}}}));
  await settleDebugForm();
  expect(host.textContent).toContain('Job settings loaded. Review the retained fields');
  expect((control('Target ID') as HTMLInputElement).value).toBe('lookup-customer');
  expect(host.querySelector('.att-run-definition')?.hasAttribute('disabled')).toBe(false);
  expect([...host.querySelectorAll('button')].find(button=>button.textContent==='Validate')?.disabled).toBe(false);
});

it('keeps an invalid retained RUN target editable and blocks execution until current validation succeeds', async () => {
  vi.mocked(api.getJobReplayEditorDraft).mockResolvedValue({schemaVersion:'att-job-replay-draft/v1',draftRef:'R0123456789ABCDEF0123456789ABCDEF',sourceJobId:'J0123456789ABCDEF',packageId:'payments',executionType:'run',sourcePolicy:'current',
    originalRevision:'a'.repeat(64),currentRevision:'b'.repeat(64),configuration:{environment:'SIT'},expiresAt:new Date(Date.now()+60000).toISOString(),missingFields:[],validationState:'invalid',errorCode:'ATT-SERVER-REPLAY-RESOURCE-MISSING',
    diagnostics:[{code:'ATT-SERVER-REPLAY-RESOURCE-MISSING',field:'target.id',summary:'Target no longer exists in this Package.'}],
    definition:{schemaVersion:'att-execution/v1',executionType:'run',packageId:'payments',environment:'SIT',target:{type:'tool',id:'removed-tool'},input:{inputs:{requestId:'R1'}},options:{debug:false}}});
  vi.mocked(api.getDebugForm).mockResolvedValue({target:{type:'tool',id:'removed-tool'},input:{inputs:{}}});
  vi.mocked(api.createJobReplayDraft).mockResolvedValue({jobId:'J0123456789ABCDEF',available:true,sourcePolicy:'current',draftRef:'R0123456789ABCDEF0123456789ABCDEF',
    validationState:'invalid',errorCode:'ATT-SERVER-REPLAY-RESOURCE-MISSING',diagnostics:[{code:'ATT-SERVER-REPLAY-RESOURCE-MISSING',field:'target.id',summary:'Target no longer exists in this Package.'}]});
  await act(async () => root.render(<NavigationGuardContext.Provider value={guard}><RunPage packageId="payments" replayDraftId="R0123456789ABCDEF0123456789ABCDEF" replaySourceJobId="J0123456789ABCDEF" onAccepted={onAccepted} onSchedule={onSchedule} schedulingEnabled /></NavigationGuardContext.Provider>));
  await settleDebugForm();
  expect((control('Target ID') as HTMLInputElement).value).toBe('removed-tool');
  expect(host.textContent).toContain('Target no longer exists in this Package.');
  expect(host.querySelector('.att-run-review .button-primary')).toBeNull();
  await click('Validate');
  expect(host.textContent).toContain('target.id');expect(host.querySelector('.att-run-review .button-primary')).toBeNull();expect(api.submitRun).not.toHaveBeenCalled();
});

it('keeps edited replay inputs when environment changes reload typed target defaults', async () => {
  vi.mocked(api.getJobReplayEditorDraft).mockResolvedValue({schemaVersion:'att-job-replay-draft/v1',draftRef:'R0123456789ABCDEF0123456789ABCDEF',sourceJobId:'J0123456789ABCDEF',packageId:'payments',executionType:'run',sourcePolicy:'current',
    originalRevision:'a'.repeat(64),currentRevision:'b'.repeat(64),configuration:{environment:'SIT'},expiresAt:new Date(Date.now()+60000).toISOString(),missingFields:[],
    definition:{schemaVersion:'att-execution/v1',executionType:'run',packageId:'payments',environment:'SIT',target:{type:'tool',id:'lookup-customer'},input:{inputs:{requestId:'original-value'}},options:{debug:false}}});
  vi.mocked(api.getDebugForm).mockResolvedValue({target:{type:'tool',id:'lookup-customer'},input:{inputs:{requestId:'fresh-default'}}});
  await act(async()=>root.render(<NavigationGuardContext.Provider value={guard}><RunPage packageId="payments" replayDraftId="R0123456789ABCDEF0123456789ABCDEF" replaySourceJobId="J0123456789ABCDEF" onAccepted={onAccepted} onSchedule={onSchedule} schedulingEnabled /></NavigationGuardContext.Provider>));
  await settleDebugForm();
  const input=host.querySelector('[aria-label="requestId value"]') as HTMLInputElement;
  await act(async()=>{Object.getOwnPropertyDescriptor(Object.getPrototypeOf(input),'value')!.set!.call(input,'operator-edited');input.dispatchEvent(new Event('input',{bubbles:true}));});
  await change('Environment','UAT');
  await settleDebugForm();
  expect((host.querySelector('[aria-label="requestId value"]') as HTMLInputElement).value).toBe('operator-edited');
});

it('renders one alert when a validated RUN replay becomes stale at submit', async () => {
  vi.mocked(api.getJobReplayEditorDraft).mockResolvedValue({schemaVersion:'att-job-replay-draft/v1',draftRef:'R0123456789ABCDEF0123456789ABCDEF',sourceJobId:'J0123456789ABCDEF',packageId:'payments',executionType:'run',sourcePolicy:'current',
    originalRevision:'a'.repeat(64),currentRevision:'b'.repeat(64),configuration:{environment:'SIT',environmentOrigin:'package'},expiresAt:new Date(Date.now()+60000).toISOString(),missingFields:[],
    definition:{schemaVersion:'att-execution/v1',executionType:'run',packageId:'payments',environment:'SIT',target:{type:'tool',id:'lookup-customer'},input:{inputs:{requestId:'R1'}},options:{debug:false}}});
  vi.mocked(api.getDebugForm).mockResolvedValue({target:{type:'tool',id:'lookup-customer'},input:{inputs:{requestId:'default'}}});
  vi.mocked(api.createJobReplayDraft).mockResolvedValue({jobId:'J0123456789ABCDEF',available:true,sourcePolicy:'current',intentId:'intent',draftId:'R123',
    preview:{draftId:'R123',preview:{target:{type:'tool',id:'lookup-customer'}},expiresAt:new Date(Date.now()+60000).toISOString()}});
  vi.mocked(api.rerunJob).mockRejectedValueOnce(new ApiError('The Package changed after replay validation. Revalidate your edits.',{status:409,code:'ATT-SERVER-REPLAY-DRAFT-STALE'})).mockResolvedValueOnce({jobId:'J-new'});
  await act(async()=>root.render(<NavigationGuardContext.Provider value={guard}><RunPage packageId="payments" replayDraftId="R0123456789ABCDEF0123456789ABCDEF" replaySourceJobId="J0123456789ABCDEF" onAccepted={onAccepted} onSchedule={onSchedule} schedulingEnabled /></NavigationGuardContext.Provider>));
  await settleDebugForm();await change('Target ID','edited-target');await settleDebugForm();await click('Validate');await click('Run new Job');
  const alerts=host.querySelectorAll('[role="alert"]');
  expect(alerts).toHaveLength(1);
  expect(alerts[0].textContent).toContain('The Package changed after replay validation. Revalidate your edits.');
  expect(host.textContent?.match(/Package changed after replay validation/g)).toHaveLength(1);
  expect(api.submitRun).not.toHaveBeenCalled();
  await click('Validate');await click('Run new Job');
  expect(api.rerunJob).toHaveBeenCalledTimes(2);
  expect(onAccepted).toHaveBeenCalledWith({jobId:'J-new',packageId:'payments'});
  expect(release).toHaveBeenCalled();
});

it('releases the dirty-form guard for an accepted validated Schedule handoff', async () => {
  await change('Target ID', 'cases.default.C1');
  await click('Validate');
  await click('Schedule…');
  expect(release).toHaveBeenCalled();
  expect(onSchedule).toHaveBeenCalledWith(expect.objectContaining({ draftId: 'R123', executionType: 'run' }));
});

it('restores the dirty-form guard when the Schedule handoff is rejected', async () => {
  onSchedule.mockReturnValueOnce(false);
  await change('Target ID', 'cases.default.C1');
  await click('Validate');
  await click('Schedule…');
  expect(release).toHaveBeenCalled();
  expect(onSchedule).toHaveBeenCalledWith(expect.objectContaining({ draftId: 'R123', executionType: 'run' }));
  expect(guard.registerUnsavedChanges).toHaveBeenLastCalledWith(true, 'Run definition changes');
});

it('offers Batch RUN as the initial mode from the Explorer route', async () => {
  await act(async () => root.render(<NavigationGuardContext.Provider value={guard}><RunPage key="batch" packageId="payments" initialBatchMode
    onAccepted={onAccepted} onSchedule={onSchedule} schedulingEnabled /></NavigationGuardContext.Provider>));
  expect((control('Target type') as HTMLSelectElement).value).toBe('batch');
  expect(host.querySelector('[aria-label="Case selection"]')).not.toBeNull();
  await click('Validate');
  expect(api.previewRun).toHaveBeenCalledWith(expect.objectContaining({ selection: { all: true } }));
});

it('surfaces Native Suite all-versus-selected Case selection as a v2 draft', async () => {
  await change('Target type', 'native-suite');
  expect(host.querySelector('textarea[aria-label="Case selection"]')).toBeNull();
  await changeTextarea('Definition IDs', 'payments.transfer');
  await click('Validate');
  expect(api.previewRun).toHaveBeenLastCalledWith({ schemaVersion: 'att-execution/v2', executionType: 'run', packageId: 'payments',
    target: { type: 'nativeSuite', definitionIds: ['payments.transfer'], selection: { all: true } }, options: { debug: false } });

  await change('Suite selection', 'selected');
  await changeTextarea('Definition IDs', 'payments.transfer\npayments.refund');
  await changeTextarea('Qualified Case IDs', 'payments.transfer.customerA\npayments.refund.refund1');
  await click('Validate');
  expect(api.previewRun).toHaveBeenLastCalledWith({ schemaVersion: 'att-execution/v2', executionType: 'run', packageId: 'payments',
    target: { type: 'nativeSuite', definitionIds: ['payments.transfer', 'payments.refund'], selection: { qualifiedCaseIds: ['payments.transfer.customerA', 'payments.refund.refund1'] } }, options: { debug: false } });
});

it('surfaces Native Suite rerun-failed as an exclusive v2 selector', async () => {
  await change('Target type', 'native-suite');
  await changeTextarea('Definition IDs', 'payments.transfer');
  await change('Suite selection', 'failed');
  await click('Validate');
  expect(api.previewRun).toHaveBeenLastCalledWith({ schemaVersion: 'att-execution/v2', executionType: 'run', packageId: 'payments',
    target: { type: 'nativeSuite', definitionIds: ['payments.transfer'], selection: { rerunFailed: true } }, options: { debug: false } });
});

it('schedules the validated Native Suite draft without projecting it as a resource target', async () => {
  await change('Target type', 'native-suite');
  await changeTextarea('Definition IDs', 'payments.transfer');
  await click('Validate'); await click('Schedule…');
  expect(onSchedule).toHaveBeenCalledWith(expect.objectContaining({ packageId: 'payments', draftId: 'R123', executionType: 'run' }));
  expect(onSchedule.mock.calls.at(-1)?.[0]).not.toHaveProperty('target');
  expect(api.submitRun).not.toHaveBeenCalled();
});

it('clears Native Suite tags when the Package changes', async () => {
  await change('Target type','native-suite');
  await changeTextarea('Definition IDs','payments.transfer');
  await changeTextarea('Tags','smoke');
  await changeTextarea('Exclude Tags','destructive');
  await change('Package ID','ledger');
  expect(textarea('Tags').value).toBe('');
  expect(textarea('Exclude Tags').value).toBe('');
});

async function renderNativeSuiteReplay(selection: JsonObject) {
  vi.mocked(api.getJobReplayEditorDraft).mockResolvedValue({
    schemaVersion:'att-job-replay-draft/v1',draftRef:'R0123456789ABCDEF0123456789ABCDEF',sourceJobId:'J0123456789ABCDEF',packageId:'payments',executionType:'run',sourcePolicy:'current',
    originalRevision:'a'.repeat(64),currentRevision:'b'.repeat(64),configuration:{environment:'SIT',environmentOrigin:'package'},expiresAt:new Date(Date.now()+60000).toISOString(),missingFields:[],
    definition:{schemaVersion:'att-execution/v2',executionType:'run',packageId:'payments',environment:'SIT',target:{type:'nativeSuite',definitionIds:['payments.transfer'],selection},options:{debug:false}},
  });
  vi.mocked(api.createJobReplayDraft).mockResolvedValue({jobId:'J0123456789ABCDEF',available:true,sourcePolicy:'current',intentId:'intent',draftId:'R123',
    preview:{draftId:'R123',preview:{selectedCaseIds:['payments.transfer.customerA']},expiresAt:new Date(Date.now()+60000).toISOString()}});
  await act(async()=>root.render(<NavigationGuardContext.Provider value={guard}><RunPage key="native-suite-replay" packageId="payments" replayDraftId="R0123456789ABCDEF0123456789ABCDEF" replaySourceJobId="J0123456789ABCDEF" onAccepted={onAccepted} onSchedule={onSchedule} schedulingEnabled /></NavigationGuardContext.Provider>));
}

const nativeSuiteReplayFixtures: Array<{name:string;selection:JsonObject;mode:string;tags:string;excludeTags:string}> = [
  {name:'rerun failed',selection:{rerunFailed:true},mode:'failed',tags:'',excludeTags:''},
  {name:'tag-only',selection:{tags:['smoke']},mode:'tags',tags:'smoke',excludeTags:''},
  {name:'include and exclude tags',selection:{tags:['smoke','critical'],excludeTags:['destructive']},mode:'tags',tags:'smoke\ncritical',excludeTags:'destructive'},
  {name:'exclude tags from all Cases',selection:{all:true,excludeTags:['destructive']},mode:'all',tags:'',excludeTags:'destructive'},
];
it.each(nativeSuiteReplayFixtures)('restores and submits Native Suite replay $name selectors', async fixture => {
  await renderNativeSuiteReplay(fixture.selection);
  expect((control('Suite selection') as HTMLSelectElement).value).toBe(fixture.mode);
  expect((textarea('Tags')).value).toBe(fixture.tags);
  expect((textarea('Exclude Tags')).value).toBe(fixture.excludeTags);
  await click('Validate');
  expect(api.createJobReplayDraft).toHaveBeenCalledWith('J0123456789ABCDEF',expect.objectContaining({overrides:expect.objectContaining({
    target:{type:'nativeSuite',definitionIds:['payments.transfer'],selection:fixture.selection},
  })}));
  expect(api.previewRun).not.toHaveBeenCalled();
});
