import { useCallback, useContext, useEffect, useMemo, useRef, useState, type KeyboardEvent, type UIEvent } from 'react';
import { AppShellContext } from '../../AppShell';
import { inspectionCache } from '../../inspectionCache';
import { useAcknowledgedInspectionRefresh, useInspectionRefresh, useInspectionSessionEpoch } from '../../useInspectionRefresh';
import { ResourceTree, resourceKey } from './ResourceTree';
import { PackageFileCatalog } from './PackageFileCatalog';
import { SourceViewer } from './SourceViewer';
import { ActionInspector } from './ActionInspector';
import { CodeEditor } from '../code/CodeEditor';
import { compareLiveSourceApprovals, isCompleteLiveSourceApproval, liveSourceApprovalExpiresAt, LiveSourceApprovalStatus } from './LiveSourceApprovalStatus';
import { useAccessibleConfirmation } from './useAccessibleConfirmation';
import { TypedSidecarForm } from './TypedSidecarForm';
import type { DebugDraftRequest, Diagnostic, DraftResponse, ExplorerApi, ExplorerPageProps, JsonObject, PackageSutMetricsCatalog,
  ResourceIdentity, ResourcePage, ResourceReference, ResourceSortField, ResourceSummary } from './types';

const MAX_DEFINITION_CHARACTERS = 100_000;
const RESOURCE_PAGE_SIZE = 50;
interface ExplorerListSnapshot {
  query: string;
  typeFilter: ResourceSummary['type'] | 'all';
  sortKey: ResourceSortField;
  sortDirection: 'asc' | 'desc';
  pagesLoaded: number;
  scrollTop: number;
}
interface LiveSourceStatusState {
  scopeKey: string;
  status: 'current' | 'stale' | 'unknown';
  lastValidatedApproval?: unknown;
  diagnosticApproval?: unknown;
  statusExpiresAt?: number;
}

const explorerListSnapshots = {
  get: (key: string) => inspectionCache.getView<ExplorerListSnapshot>('explorer:' + key),
  set: (key: string, value: ExplorerListSnapshot) => inspectionCache.setView('explorer:' + key, value),
};

function savedExplorerList(packageId: string): ExplorerListSnapshot {
  return explorerListSnapshots.get(packageId) || {
    query: '', typeFilter: 'all', sortKey: 'name', sortDirection: 'asc', pagesLoaded: 1, scrollTop: 0,
  };
}

type DetailTab = 'definition' | 'source' | 'relations';

function statusOf(error: unknown): number {
  return typeof error === 'object' && error !== null && 'status' in error ? Number((error as { status?: unknown }).status) : 0;
}
function userError(error: unknown, action: string): string {
  const status = statusOf(error);
  if (status === 401) return `Your session has expired. Sign in again, then retry ${action}.`;
  if (status === 403) return `You do not have access to ${action}. Check your package permissions or Server configuration.`;
  if (status === 404) return `The selected resource or ${action} draft no longer exists. Refresh the resource list.`;
  if (status === 409) return `The package changed while ${action} was in progress. Refresh the resource and validate again.`;
  if (status === 413) return `The Server declined ${action} because the safe projection exceeded its configured limit.`;
  if (status === 429 || status === 503 || status === 504) return `${action} is temporarily unavailable. Wait briefly and retry.`;
  if (status >= 500) return `The Server could not complete ${action}. Retry or refresh the resource list.`;
  if (status) return `${action} failed (HTTP ${status}). Check the fields and access, then retry.`;
  return `${action} could not be completed. Check the connection and retry.`;
}
function isRunnable(resource?: ResourceSummary | null): boolean {
  return Boolean(resource && resource.state !== 'invalid' && ['template', 'flow', 'tool'].includes(resource.type));
}
function isResourceType(type: string): type is ResourceSummary['type'] {
  return ['case', 'template', 'flow', 'tool'].includes(type);
}
function safeSuiteTarget(value: unknown): string | undefined {
  if (typeof value !== 'string' || !value || value.length > 2048 || value.startsWith('/') || value.includes('\\')
    || /^[a-z][a-z\d+.-]*:/i.test(value) || /[\u0000-\u001f\u007f]/.test(value)) return undefined;
  const parts = value.split('/');
  return parts.some(part => !part || part === '.' || part === '..') ? undefined : value;
}
function debugGroups(type?: string) {
  return type === 'tool'
    ? [{ key: 'inputs', label: 'Inputs' }, { key: 'arguments', label: 'Tool arguments' }]
    : [{ key: 'inputs', label: 'Inputs' }, { key: 'vars', label: 'Variables' }];
}
function safeProjection(value: unknown): string {
  let result = '';
  try { result = JSON.stringify(value ?? {}, null, 2); } catch { result = '{}'; }
  return result.length > MAX_DEFINITION_CHARACTERS
    ? `${result.slice(0, MAX_DEFINITION_CHARACTERS)}\n\n[Definition truncated at ${MAX_DEFINITION_CHARACTERS.toLocaleString()} characters.]`
    : result;
}
function resourceRouteKey(route: ExplorerPageProps['resourceRoute']): string {
  return route ? `${route.type}:${route.resourceId}` : '';
}

function ExplorerReference({ reference, onOpen, onOpenFile, sourceIdentity }: {
  reference: ResourceReference;
  onOpen: ExplorerPageProps['onResourceRouteChange'];
  onOpenFile?: ExplorerPageProps['onOpenConfigurationFile'];
  sourceIdentity?: ResourceIdentity | null;
}) {
  const label = reference.logicalId || reference.name || reference.resourceId || 'Unresolved reference';
  if (reference.type === 'file') {
    const calls = reference.callSites || (reference.callSite ? [reference.callSite] : []);
    const actionIds = calls.map(site => typeof site.actionId === 'string' ? site.actionId : '').filter(Boolean);
    const path = typeof reference.logicalId === 'string' ? reference.logicalId : '';
    const originPath = typeof reference.originPath === 'string' ? reference.originPath : '';
    const referenceId = typeof reference.referenceId === 'string' ? reference.referenceId : '';
    const canOpen = reference.available === true && Boolean(path && originPath && /^[0-9a-f]{64}$/.test(referenceId)
      && sourceIdentity && (sourceIdentity.type === 'template' || sourceIdentity.type === 'flow') && onOpenFile);
    const message = reference.reason === 'missing' ? 'Missing file.'
      : reference.reason === 'invalid' || reference.reason === 'invalid-reference' ? 'Invalid or out-of-Package reference.'
        : reference.available === false ? `Blocked or unavailable (${reference.reason || reference.resolution || 'Server policy'}).` : '';
    return <li>
      {canOpen
        ? <button type="button" onClick={() => onOpenFile!(path, originPath, {
          type: sourceIdentity!.type as 'template' | 'flow', resourceId: sourceIdentity!.resourceId, referenceId, returnTab: 'relations',
        })}>{path}</button>
        : <span>{path || 'Package file reference'}</span>}
      <span>{reference.resolution || 'unresolved'}</span>
      {actionIds.length > 0 && <span>Actions: {actionIds.join(', ')}</span>}
      {message && <span role="status">{message}</span>}
    </li>;
  }
  if (reference.targetKind === 'helper' && reference.resolution === 'resolved') {
    const callSite = reference.callSite && typeof reference.callSite.actionId === 'string' ? reference.callSite.actionId : '';
    return <li><details className="att-helper-reference"><summary>{label}<span>Configured Helper method</span></summary>
      <p>This call resolves through the package Helper configuration. It is not a separate Tool resource and cannot be opened as a Tool.</p>
      {callSite && <p>Called from action {callSite}.</p>}
    </details></li>;
  }
  const referenceType = reference.type;
  const valid = Boolean(referenceType && ['case', 'template', 'flow', 'tool'].includes(referenceType) && reference.resourceId && reference.resolution !== 'unresolved');
  return <li>{valid ? <button type="button" onClick={() => onOpen({ type: referenceType!, resourceId: reference.resourceId!, tab: 'definition' })}>{label}</button> : <span>{label}</span>}
    <span>{reference.resolution === 'unresolved' ? 'Unresolved reference' : reference.type || reference.resolution || 'unresolved'}</span></li>;
}

function catalogRecord(value: unknown): Record<string, unknown> {
  return value && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : {};
}

function catalogText(value: unknown, fallback = ''): string {
  return typeof value === 'string' && value.trim() ? value.trim().slice(0, 256) : fallback;
}

function packageRelativeCatalogPath(value: unknown): string {
  if (typeof value !== 'string' || !value || value.length > 1024 || value.startsWith('/') || value.includes('\\')
    || /^[a-z][a-z\d+.-]*:/i.test(value) || /[\u0000-\u001f\u007f]/.test(value)) return '—';
  const parts = value.split('/');
  return parts.some(part => !part || part === '.' || part === '..') ? '—' : value;
}

function packageCatalogResourceProvenance(value: unknown, index: number, zh: boolean) {
  const item = catalogRecord(value);
  const kindLabels: Record<string, string> = zh
    ? { metricSource: '指標來源', group: '指標群組', profile: '指標設定檔', 'package-catalog': 'Package Manifest' }
    : { metricSource: 'Metric Source', group: 'Metric Group', profile: 'Metrics Profile', 'package-catalog': 'Package Manifest' };
  const kind = typeof item.kind === 'string' ? kindLabels[item.kind] || (zh ? `資源 ${index + 1}` : `Resource ${index + 1}`)
    : (zh ? `資源 ${index + 1}` : `Resource ${index + 1}`);
  const rawId = catalogText(item.id);
  const id = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,255}$/.test(rawId) ? rawId : '—';
  const path = packageRelativeCatalogPath(item.path);
  const digest = typeof item.sha256 === 'string' && /^[a-f0-9]{64}$/i.test(item.sha256) ? item.sha256 : '—';
  return { kind, id, path, digest };
}

function packageCatalogLabel(value: unknown, index: number): { id: string; name: string; kind: string; connection: string } {
  const item = catalogRecord(value);
  const id = catalogText(item.id || item.logicalId, `Definition ${index + 1}`);
  const name = catalogText(item.name, id);
  const kind = catalogText(item.kind || item.type);
  const connection = catalogRecord(item.connection);
  const connectionKind = catalogText(connection.kind);
  const connectionId = catalogText(connection.id);
  return { id, name, kind, connection: connectionKind && connectionId ? `${connectionKind} · ${connectionId}` : '' };
}

function PackageSutMetricsPanel({ api, packageId, environment, refreshKey, locale }: {
  api: ExplorerApi; packageId: string; environment: string; refreshKey: number; locale: string;
}) {
  const zh = locale === 'zh-Hant';
  const [catalog, setCatalog] = useState<PackageSutMetricsCatalog | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [requestVersion, setRequestVersion] = useState(0);
  useEffect(() => {
    const load = api.getPackageSutMetricsCatalog;
    setCatalog(null);
    if (!load) {
      setError(zh ? '此 Server client 不支援 Package SUT Metrics 目錄。' : 'This Server client does not support the Package SUT Metrics catalog.');
      setLoading(false);
      return;
    }
    const controller = new AbortController();
    setLoading(true);
    setError('');
    load(packageId, environment || undefined, controller.signal).then(value => {
      if (!controller.signal.aborted) setCatalog(value);
    }).catch(failure => {
      if (!controller.signal.aborted) setError(userError(failure, 'Package SUT Metrics catalog'));
    }).finally(() => {
      if (!controller.signal.aborted) setLoading(false);
    });
    return () => controller.abort();
  }, [api, packageId, environment, refreshKey, requestVersion, zh]);

  const sources = catalog?.metricSources || [];
  const groups = catalog?.groups || [];
  const profiles = catalog?.profiles || [];
  const resourceProvenance = catalog?.resourceProvenance || [];
  const total = sources.length + groups.length + profiles.length;
  const revisionLabel = (value?: string) => /^[a-f0-9]{64}$/i.test(value || '') ? value : '—';
  const returnedEnvironment = catalog?.environment || environment || (zh ? 'Package 預設值' : 'Package default');
  return <details className="att-query-filter-panel att-package-sut-metrics" aria-label={zh ? 'Package SUT Metrics 目錄' : 'Package SUT Metrics catalog'}>
    <summary>{zh ? 'Package SUT Metrics' : 'Package SUT Metrics'}{loading ? (zh ? ' · 載入中…' : ' · Loading…') : total ? ` · ${total}` : ''}</summary>
    <section aria-label={zh ? 'Package SUT Metrics 目錄內容' : 'Package SUT Metrics catalog contents'}>
      <p>{zh
        ? `環境：${returnedEnvironment}。此處只顯示 Package inventory 明確列出的定義；本頁不會查詢 Metrics 來源。`
        : `Environment: ${returnedEnvironment}. Only definitions explicitly listed in this Package inventory appear here. This view does not query metric sources.`}</p>
      {loading && <p role="status" aria-busy="true">{zh ? '正在載入 Package inventory…' : 'Loading Package inventory…'}</p>}
      {error && <p role="alert">{error} <button type="button" onClick={() => setRequestVersion(value => value + 1)}>{zh ? '重試' : 'Retry'}</button></p>}
      {!loading && !error && catalog && total === 0 && <p role="status">{zh
        ? '此 Package 沒有明確列出 SUT Metrics 定義。'
        : 'This Package has no explicitly listed SUT Metrics definitions.'}</p>}
      {!loading && !error && catalog && total > 0 && <div className="att-relation-columns att-package-sut-metrics-groups">
        {([[zh ? '指標來源' : 'Metric Sources', sources], [zh ? '邏輯群組' : 'Groups', groups], [zh ? '設定檔' : 'Profiles', profiles]] as const).map(([title, values]) => (
          <section className="att-source-file-references" key={title} aria-label={title}>
            <h3>{title} <span>({values.length})</span></h3>
            {values.length === 0 ? <p>{zh ? '無' : 'None'}</p> : <ul>{values.map((value, index) => {
              const item = packageCatalogLabel(value, index);
              return <li key={`${item.id}:${index}`}>
                <div className="att-package-sut-metrics-catalog-item">
                  <strong>{item.name}</strong> <code>{item.id}</code>
                  {item.kind && <span> · {item.kind}</span>}
                  {item.connection && <small>{zh ? '連線' : 'Connection'}: {item.connection}</small>}
                </div>
              </li>;
            })}</ul>}
          </section>
        ))}
      </div>}
      {!loading && !error && catalog && <details className="att-resource-meta att-package-sut-metrics-provenance">
        <summary>{zh ? '進階 revision provenance' : 'Advanced revision provenance'}</summary>
        <dl>
          <div><dt>{zh ? 'Manifest 摘要' : 'Manifest digest'}</dt><dd><code>{revisionLabel(catalog.manifestDigest)}</code></dd></div>
          <div><dt>{zh ? 'Package revision' : 'Package revision'}</dt><dd><code>{revisionLabel(catalog.packageRevision)}</code></dd></div>
          <div><dt>{zh ? 'Runtime Config revision' : 'Runtime Config revision'}</dt><dd><code>{revisionLabel(catalog.runtimeConfigRevision)}</code></dd></div>
        </dl>
      </details>}
      {!loading && !error && catalog && resourceProvenance.length > 0 && <details className="att-source-file-references">
        <summary>{zh ? 'Package 資源來源資訊' : 'Package resource provenance'}</summary>
        <ul>{resourceProvenance.map((value, index) => {
          const item = packageCatalogResourceProvenance(value, index, zh);
          return <li key={`${item.kind}:${item.id}:${index}`}>
            <strong>{zh ? '類型' : 'Kind'}: {item.kind}</strong>
            <span>{zh ? 'ID' : 'ID'}: <code>{item.id}</code></span>
            <span>{zh ? 'Package 相對路徑' : 'Package-relative path'}: <code>{item.path}</code></span>
            <span>SHA-256: <code>{item.digest}</code></span>
          </li>;
        })}</ul>
      </details>}
    </section>
  </details>;
}

export function ExplorerPage({ api, packageId, resourceRoute, environment,
  principalLabel = '', onResourceRouteChange, onJobAccepted, onPrincipalLabelChange, onOpenQuickLoad,
  onRunTarget, onValidateTarget, onValidatePackage, onRunBatch, onScheduleDebug, onOpenConfigurationFile, onOpenTestdata, onOpenPackageConfiguration, onRefreshRegistry, registerUnsavedChanges }: ExplorerPageProps) {
  const workspace = useContext(AppShellContext);
  const authContextKey = workspace?.authContextKey || '';
  const authContextTrusted = Boolean(authContextKey && !authContextKey.startsWith('auth:'));
  const locale = workspace?.uiLocale || 'en';
  const { confirm: confirmRun, dialog: runConfirmationDialog } = useAccessibleConfirmation();
  const validationText = workspace?.uiLocale === 'zh-Hant'
    ? { case: '驗證案例', resource: '驗證', suite: '驗證套件集' }
    : { case: 'Validate Case', resource: 'Validate', suite: 'Validate Suite' };
  const validatePackageText = locale === 'zh-Hant' ? '驗證套件' : 'Validate Package';
  const validationHelp = locale === 'zh-Hant'
    ? '唯讀檢查，不會執行測試或建立 Job。' : 'Read-only inspection; this does not run tests or create a Job.';
  const initialListState = useRef(savedExplorerList(packageId)).current;
  const [query, setQuery] = useState(initialListState.query);
  const [typeFilter, setTypeFilter] = useState<ResourceSummary['type'] | 'all'>(initialListState.typeFilter);
  const [listView, setListView] = useState<'resources' | 'support'>('resources');
  const [sortKey, setSortKey] = useState<ResourceSortField>(initialListState.sortKey);
  const [sortDirection, setSortDirection] = useState<'asc' | 'desc'>(initialListState.sortDirection);
  const [resources, setResources] = useState<ResourceSummary[]>([]);
  const [totalResources, setTotalResources] = useState(0);
  const [cursor, setCursor] = useState<string | null>(null);
  const [loadingResources, setLoadingResources] = useState(false);
  const [resourceError, setResourceError] = useState('');
  const [resourceStatus, setResourceStatus] = useState('');
  const [detail, setDetail] = useState<ResourceSummary | null>(null);
  const [actionOrder, setActionOrder] = useState<string[] | undefined>();
  const [definition, setDefinition] = useState<unknown>(null);
  const [detailError, setDetailError] = useState('');
  const [detailLoading, setDetailLoading] = useState(false);
  const [tab, setTab] = useState<DetailTab>('definition');
  const [debugOpen, setDebugOpen] = useState(false);
  const [diagnosticMode, setDiagnosticMode] = useState(false);
  const [debugForm, setDebugForm] = useState<Awaited<ReturnType<ExplorerApi['getDebugForm']>> | null>(null);
  const [debugInput, setDebugInput] = useState<JsonObject>({});
  const [debugStatus, setDebugStatus] = useState('');
  const [debugError, setDebugError] = useState('');
  const [draft, setDraft] = useState<DraftResponse | null>(null);
  const [liveSourceStatus, setLiveSourceStatus] = useState<LiveSourceStatusState | null>(null);
  const lastValidatedLiveSourceApproval = useRef<{ scopeKey: string; approval: unknown } | null>(null);
  const liveSourceRefreshAckScope = useRef<string | null>(null);
  const [previewLoading, setPreviewLoading] = useState(false);
  const [submitLoading, setSubmitLoading] = useState(false);
  const [formValid, setFormValid] = useState(true);
  const [resetKey, setResetKey] = useState(0);
  const [dirty, setDirty] = useState(false);
  const [principal, setPrincipal] = useState(principalLabel);
  const [resourceRefresh, setResourceRefresh] = useState(0);
  const refreshResourcesPending = useRef<string | null>(null);
  const inspectionRefresh = useInspectionRefresh();
  const sessionEpoch = useInspectionSessionEpoch();
  const refreshScope = JSON.stringify([window.location.hash, packageId, environment, resourceRouteKey(resourceRoute),
    query, typeFilter, sortKey, sortDirection, sessionEpoch, authContextKey]);
  const runAcknowledgedRefresh = useAcknowledgedInspectionRefresh(refreshScope);
  const resourceListRef = useRef<HTMLDivElement | null>(null);
  const pagesToRestore = useRef(Math.max(1, initialListState.pagesLoaded));
  const savedScrollTop = useRef(Math.max(0, initialListState.scrollTop));
  const didRestoreScroll = useRef(false);
  const scrollSaveTimer = useRef<number | null>(null);
  const listStateRef = useRef({ packageId, query, typeFilter, sortKey, sortDirection });
  listStateRef.current = { packageId, query, typeFilter, sortKey, sortDirection };
  const dirtyRef = useRef(false);
  const debugValidationGeneration = useRef(0);
  const previewRequestSequence = useRef(0);
  const unregisterDirtyRef = useRef<(() => void) | null>(null);
  const detailIdentityKey = useRef('');
  const onRefreshRegistryRef = useRef(onRefreshRegistry);
  onRefreshRegistryRef.current = onRefreshRegistry;
  const selectedRouteKey = resourceRouteKey(resourceRoute);
  const liveSourceDraftRouteKind = api.previewRun ? 'run' : 'debug';
  const liveSourceIdentityScopeKey = JSON.stringify([window.location.hash, packageId, environment, selectedRouteKey,
    liveSourceDraftRouteKind, sessionEpoch, authContextKey]);
  const previousLiveSourceIdentityScopeKey = useRef(liveSourceIdentityScopeKey);
  const identity = useMemo<ResourceIdentity | null>(() => resourceRoute && isResourceType(resourceRoute.type)
    ? { packageId, type: resourceRoute.type, resourceId: resourceRoute.resourceId } : null,
  [packageId, resourceRoute?.type, resourceRoute?.resourceId]);
  const selectedKey = resourceRoute ? `${resourceRoute.type}:${resourceRoute.resourceId}` : '';

  const updateDirty = useCallback((next: boolean) => {
    dirtyRef.current = next;
    if (!next) {
      unregisterDirtyRef.current?.();
      unregisterDirtyRef.current = null;
    }
    setDirty(next);
  }, []);

  useEffect(() => {
    lastValidatedLiveSourceApproval.current = null;
    liveSourceRefreshAckScope.current = null;
    setLiveSourceStatus(null);
    if (previousLiveSourceIdentityScopeKey.current === liveSourceIdentityScopeKey) return;
    previousLiveSourceIdentityScopeKey.current = liveSourceIdentityScopeKey;
    // A validation issued under the previous route, session, or principal must not restore its draft.
    debugValidationGeneration.current++; previewRequestSequence.current++;
    setDraft(null); setPreviewLoading(false);
    setDebugStatus(previous => previous ? 'The validation context changed. Validate the Debug input again before starting.' : previous);
  }, [liveSourceIdentityScopeKey]);

  useEffect(() => {
    const status = liveSourceStatus;
    if (!status || (status.status !== 'current' && status.status !== 'stale') || status.statusExpiresAt === undefined) return;
    const deadline = status.statusExpiresAt;
    const timer = window.setTimeout(() => setLiveSourceStatus(previous =>
      previous?.scopeKey === status.scopeKey && previous.statusExpiresAt === deadline
        ? { ...previous, status: 'unknown', statusExpiresAt: undefined }
        : previous), Math.min(Math.max(0, deadline - Date.now()), 2_147_000_000));
    return () => window.clearTimeout(timer);
  }, [liveSourceStatus?.scopeKey, liveSourceStatus?.status, liveSourceStatus?.statusExpiresAt]);

  const clearLiveSourceStatus = () => {
    lastValidatedLiveSourceApproval.current = null;
    liveSourceRefreshAckScope.current = null;
    setLiveSourceStatus(previous => {
      if (previous?.scopeKey === liveSourceIdentityScopeKey && previous.status === 'unknown'
        && previous.lastValidatedApproval === undefined && previous.diagnosticApproval === undefined
        && previous.statusExpiresAt === undefined) return previous;
      return { scopeKey: liveSourceIdentityScopeKey, status: 'unknown' };
    });
  };

  useEffect(() => {
    const unregister = registerUnsavedChanges(dirty, 'Explorer Debug and Test Runner edits');
    unregisterDirtyRef.current = unregister;
    return () => {
      unregister();
      if (unregisterDirtyRef.current === unregister) unregisterDirtyRef.current = null;
    };
  }, [dirty, registerUnsavedChanges]);
  useEffect(() => {
    const beforeUnload = (event: BeforeUnloadEvent) => {
      if (!dirtyRef.current) return;
      event.preventDefault(); event.returnValue = '';
    };
    window.addEventListener('beforeunload', beforeUnload);
    return () => window.removeEventListener('beforeunload', beforeUnload);
  }, []);

  useEffect(() => {
    setPrincipal(principalLabel);
  }, [principalLabel]);

  useEffect(() => {
    // Preserve authored Debug inputs across suspension/resume, but drop validated
    // previews that may reference a stale projection or session.
    const invalidateDraft = () => { debugValidationGeneration.current++; setDraft(null); };
    window.addEventListener('pagehide', invalidateDraft);
    window.addEventListener('pageshow', invalidateDraft);
    document.addEventListener('visibilitychange', invalidateDraft);
    return () => {
      window.removeEventListener('pagehide', invalidateDraft);
      window.removeEventListener('pageshow', invalidateDraft);
      document.removeEventListener('visibilitychange', invalidateDraft);
    };
  }, []);

  useEffect(() => {
    const requestedRefreshScope = refreshResourcesPending.current;
    const forceRefresh = requestedRefreshScope === refreshScope;
    if (requestedRefreshScope) refreshResourcesPending.current = null;
    if (!forceRefresh) { setResources([]); setCursor(null); }
    setResourceError(''); setResourceStatus(forceRefresh ? 'Refreshing package resources…' : 'Loading package resources…');
    const controller = new AbortController();
    setLoadingResources(true);
    const requestedPages = Math.min(pagesToRestore.current, 1000);
    const timer = window.setTimeout(() => {
      void (async () => {
        const accumulated: ResourceSummary[] = [];
        let nextCursor: string | null = null;
        let total = 0;
        let diagnostics: Diagnostic[] = [];
        let pagesFetched = 0;
        try {
          for (let index = 0; index < requestedPages; index++) {
            const queryPage = {
              query: query.trim() || undefined, type: typeFilter, sort: sortKey, direction: sortDirection,
              ...(nextCursor ? { cursor: nextCursor } : {}), limit: RESOURCE_PAGE_SIZE,
            };
            let page: ResourcePage;
            if (forceRefresh && index === 0) {
              const refresh = await runAcknowledgedRefresh(
                signal => api.listResources(packageId, { ...queryPage, refresh: true }, signal),
                () => inspectionCache.invalidatePackage(packageId),
                controller.signal,
              );
              if (refresh.status !== 'acknowledged') return;
              liveSourceRefreshAckScope.current = liveSourceIdentityScopeKey;
              setLiveSourceStatus(previous => previous?.scopeKey === liveSourceIdentityScopeKey
                ? { ...previous, status: 'unknown' }
                : { scopeKey: liveSourceIdentityScopeKey, status: 'unknown' });
              onRefreshRegistryRef.current?.();
              page = refresh.value;
            } else {
              page = await api.listResources(packageId, queryPage, controller.signal);
            }
            if (controller.signal.aborted) return;
            accumulated.push(...(page.items || []));
            total = Number(page.total || 0);
            nextCursor = page.nextCursor || null;
            diagnostics = page.diagnostics || [];
            pagesFetched++;
            // Paint each restored page as soon as its session check/cache lookup completes.
            setResources([...accumulated]); setTotalResources(total); setCursor(nextCursor);
            if (!nextCursor) break;
          }
          if (controller.signal.aborted) return;
          pagesToRestore.current = Math.max(1, pagesFetched);
          setResources(accumulated); setTotalResources(total); setCursor(nextCursor);
          const warning = diagnostics.map(item => item.summary || item.code).filter(Boolean).join(' ');
          setResourceStatus(`Showing ${accumulated.length} of ${total} resources.${warning ? ` ${warning}` : ''}`);
          setResourceError('');
          explorerListSnapshots.set(packageId, {
            ...listStateRef.current, pagesLoaded: pagesToRestore.current, scrollTop: savedScrollTop.current,
          });
        } catch (error) {
          if (!controller.signal.aborted) { setResourceError(userError(error, 'resource discovery')); setResourceStatus('Resource discovery failed.'); }
        } finally { if (!controller.signal.aborted) setLoadingResources(false); }
      })();
    }, query ? 220 : 0);
    return () => { window.clearTimeout(timer); controller.abort(); };
  }, [api, packageId, query, typeFilter, sortKey, sortDirection, resourceRefresh, inspectionRefresh,
    liveSourceIdentityScopeKey,
    runAcknowledgedRefresh]);

  useEffect(() => {
    explorerListSnapshots.set(packageId, {
      ...listStateRef.current, pagesLoaded: pagesToRestore.current, scrollTop: savedScrollTop.current,
    });
  }, [packageId, query, typeFilter, sortKey, sortDirection]);

  useEffect(() => {
    if (loadingResources || didRestoreScroll.current) return;
    const container = resourceListRef.current;
    if (!container) return;
    container.scrollTop = savedScrollTop.current;
    didRestoreScroll.current = true;
  }, [loadingResources, resources.length]);

  useEffect(() => () => {
    if (scrollSaveTimer.current !== null) window.clearTimeout(scrollSaveTimer.current);
    explorerListSnapshots.set(packageId, {
      ...listStateRef.current, pagesLoaded: pagesToRestore.current, scrollTop: savedScrollTop.current,
    });
  }, [packageId]);

  const resetListPosition = () => {
    pagesToRestore.current = 1;
    savedScrollTop.current = 0;
    didRestoreScroll.current = true;
    if (resourceListRef.current) resourceListRef.current.scrollTop = 0;
  };

  const handleListScroll = (event: UIEvent<HTMLDivElement>) => {
    savedScrollTop.current = event.currentTarget.scrollTop;
    if (scrollSaveTimer.current !== null) window.clearTimeout(scrollSaveTimer.current);
    scrollSaveTimer.current = window.setTimeout(() => {
      explorerListSnapshots.set(packageId, {
        ...listStateRef.current, pagesLoaded: pagesToRestore.current, scrollTop: savedScrollTop.current,
      });
      scrollSaveTimer.current = null;
    }, 100);
  };

  const changeSort = (field: ResourceSortField) => {
    resetListPosition();
    if (field === sortKey) setSortDirection(value => value === 'asc' ? 'desc' : 'asc');
    else { setSortKey(field); setSortDirection('asc'); }
  };

  const loadMore = async () => {
    if (!cursor || loadingResources) return;
    setLoadingResources(true); setResourceError('');
    try {
      const page = await api.listResources(packageId, { query: query.trim() || undefined, type: typeFilter, sort: sortKey, direction: sortDirection, cursor, limit: 50 });
      setResources(current => [...current, ...(page.items || [])]); setCursor(page.nextCursor || null);
      setResourceStatus(`Showing ${resources.length + (page.items || []).length} of ${totalResources} resources.`);
      pagesToRestore.current++;
      explorerListSnapshots.set(packageId, {
        ...listStateRef.current, pagesLoaded: pagesToRestore.current, scrollTop: savedScrollTop.current,
      });
    } catch (error) { setResourceError(userError(error, 'loading more resources')); }
    finally { setLoadingResources(false); }
  };

  useEffect(() => {
    if (!identity) { detailIdentityKey.current = ''; setDetail(null); setDefinition(null); setActionOrder(undefined); setDetailError(''); return; }
    const controller = new AbortController();
    // Revalidation refreshes a projection in place, but clearing detail on every
    // cache invalidation would drop the open Debug form and its authored inputs.
    const identityKey = `${identity.packageId}:${identity.type}:${identity.resourceId}`;
    const identityChanged = detailIdentityKey.current !== identityKey;
    detailIdentityKey.current = identityKey;
    setDetailLoading(true); setDetailError('');
    if (identityChanged) { setDetail(null); setDefinition(null); setActionOrder(undefined); }
    api.getResource(identity, controller.signal).then(response => {
      if (controller.signal.aborted) return;
      setDetail(response.resource); setDefinition(response.definition); setActionOrder(response.actionOrder); setDetailError('');
    }).catch(error => {
      if (!controller.signal.aborted) {
        setDetail(null); setDefinition(null); setActionOrder(undefined);
        setDetailError(userError(error, 'resource detail'));
      }
    }).finally(() => { if (!controller.signal.aborted) setDetailLoading(false); });
    return () => controller.abort();
  }, [api, identity?.packageId, identity?.type, identity?.resourceId, inspectionRefresh]);

  useEffect(() => {
    const requestedTab = resourceRoute?.tab;
    // `definition` remains the route identifier for compatibility. Template and
    // Flow details now present that panel as the Visual action inspector.
    setTab(requestedTab === 'source' || requestedTab === 'relations' || requestedTab === 'definition' ? requestedTab : 'definition');
  }, [selectedRouteKey, resourceRoute?.tab]);

  useEffect(() => {
    debugValidationGeneration.current++;
    setDebugOpen(false); setDebugForm(null); setDebugInput({}); setDraft(null); setDebugError(''); setDebugStatus('');
    setFormValid(true); setResetKey(value => value + 1); updateDirty(false);
  }, [packageId, selectedRouteKey, updateDirty]);

  useEffect(() => {
    if (!debugOpen || !identity || !isRunnable(detail)) return;
    debugValidationGeneration.current++;
    const controller = new AbortController();
    setDebugForm(null); setDraft(null); setDebugError(''); setDebugStatus('Loading safe Debug defaults…');
    api.getDebugForm(identity, environment || undefined, controller.signal).then(response => {
      if (controller.signal.aborted) return;
      setDebugForm(response); setDebugInput(JSON.parse(JSON.stringify(response.input || {})) as JsonObject);
      setResetKey(value => value + 1); setFormValid(true); updateDirty(false);
      setDebugStatus(response.redacted
        ? 'Defaults loaded. Hidden package-authored values are preserved until you choose a typed override.'
        : 'Defaults loaded from the selected resource sidecar.');
    }).catch(error => {
      if (!controller.signal.aborted) { setDebugError(userError(error, 'Debug defaults')); setDebugStatus('Debug defaults are unavailable.'); }
    });
    return () => controller.abort();
  }, [api, debugOpen, identity?.packageId, identity?.type, identity?.resourceId, environment, detail?.resourceId, sessionEpoch, authContextKey]);

  const setBusinessInput = (value: JsonObject) => {
    debugValidationGeneration.current++;
    clearLiveSourceStatus();
    setDebugInput(value); setDraft(null); updateDirty(true);
    setDebugStatus('Debug input changed. Validate it before starting.'); setDebugError('');
  };

  const previewDebug = async (): Promise<DraftResponse | null> => {
    if (!debugForm || !identity) { setDebugError('Open Debug for a Template, Flow, or Tool first.'); return null; }
    if (!formValid) { setDebugError('Correct the typed fields or Advanced JSON before validating.'); return null; }
    const generation = ++debugValidationGeneration.current;
    const previewRequest = ++previewRequestSequence.current;
    const refreshWasAcknowledged = liveSourceRefreshAckScope.current === liveSourceIdentityScopeKey;
    if (refreshWasAcknowledged) liveSourceRefreshAckScope.current = null;
    const previousValidated = lastValidatedLiveSourceApproval.current?.scopeKey === liveSourceIdentityScopeKey
      ? lastValidatedLiveSourceApproval.current.approval : undefined;
    setLiveSourceStatus(previous => previous?.scopeKey === liveSourceIdentityScopeKey
      ? { ...previous, status: 'unknown' }
      : { scopeKey: liveSourceIdentityScopeKey, status: 'unknown' });
    const body: DebugDraftRequest = { packageId, target: debugForm.target, input: debugInput };
    if (environment) body.environment = environment;
    setPreviewLoading(true); setDebugError(''); setDebugStatus('Validating the effective Debug input…');
    try {
      const nextDraft = api.previewRun ? await api.previewRun({ ...body, schemaVersion: 'att-execution/v1', executionType: 'run', options: { debug: diagnosticMode } }) : await api.previewDebug(body);
      if (generation !== debugValidationGeneration.current) return null;
      const nextApproval = nextDraft.liveSourceApproval;
      const usableNextApproval = isCompleteLiveSourceApproval(nextApproval);
      const retainedApproval = usableNextApproval ? nextApproval : previousValidated;
      if (usableNextApproval) lastValidatedLiveSourceApproval.current = { scopeKey: liveSourceIdentityScopeKey, approval: nextApproval };
      const status = refreshWasAcknowledged && authContextTrusted
        ? compareLiveSourceApprovals(previousValidated, nextApproval) : 'unknown';
      const previousExpiry = liveSourceApprovalExpiresAt(previousValidated);
      const nextExpiry = liveSourceApprovalExpiresAt(nextApproval);
      setLiveSourceStatus({
        scopeKey: liveSourceIdentityScopeKey,
        status,
        lastValidatedApproval: retainedApproval,
        diagnosticApproval: nextApproval,
        statusExpiresAt: status !== 'unknown' && previousExpiry !== undefined && nextExpiry !== undefined
          ? Math.min(previousExpiry, nextExpiry) : undefined,
      });
      setDraft(nextDraft); setDebugStatus(nextDraft.redacted ? 'Validation passed. Sensitive preview values remain hidden.' : 'Validation passed.');
      return nextDraft;
    } catch (error) {
      if (generation !== debugValidationGeneration.current) return null;
      setDebugError(userError(error, 'Debug preview')); setDebugStatus('Debug preview failed.'); return null;
    } finally { if (previewRequest === previewRequestSequence.current) setPreviewLoading(false); }
  };

  const scheduleDebug = async () => {
    if (!debugForm || !identity || !onScheduleDebug || !formValid) return;
    let currentDraft = draft;
    const expiresAt = currentDraft?.expiresAt ? Date.parse(currentDraft.expiresAt) : Number.NaN;
    if (!currentDraft || !Number.isFinite(expiresAt) || expiresAt <= Date.now() + 15_000) currentDraft = await previewDebug();
    if (!currentDraft) return;
    const wasDirty = dirtyRef.current;
    updateDirty(false);
    const accepted = onScheduleDebug({ packageId, environment: environment || undefined, draftId: currentDraft.draftId, executionType: 'run', legacyDebug: !currentDraft.draftId.startsWith('R'),
      previewYaml: currentDraft.previewYaml, target: { type: debugForm.target.type, id: debugForm.target.id } });
    if (accepted === false && wasDirty) updateDirty(true);
  };

  const startDebug = async () => {
    if (!debugForm || !identity || !formValid) { setDebugError('Correct the typed fields or Advanced JSON before starting.'); return; }
    let currentDraft = draft;
    const expiresAt = currentDraft?.expiresAt ? Date.parse(currentDraft.expiresAt) : Number.NaN;
    if (!currentDraft || !Number.isFinite(expiresAt) || expiresAt <= Date.now() + 15_000) currentDraft = await previewDebug();
    if (!currentDraft) return;
    if (!await confirmRun({ title: 'Confirm Run', message: `Run ${detail?.logicalId || detail?.name || identity.resourceId} now?`,
      confirmLabel: 'Run now', cancelLabel: 'Cancel' })) return;
    setSubmitLoading(true); setDebugError(''); setDebugStatus('Submitting Run…');
    try {
      const accepted = await (currentDraft.draftId.startsWith('R') && api.submitRun ? api.submitRun : api.submitDebug)({ packageId, draftId: currentDraft.draftId, principal: principal.trim() || undefined });
      setDraft(null); updateDirty(false); setDebugStatus(`Run job ${accepted.jobId} was accepted. Opening job status…`);
      onJobAccepted(accepted.jobId);
    } catch (error) {
      const status = statusOf(error);
      if (status === 404 || status === 409) setDraft(null);
      setDebugError(userError(error, 'Debug submission'));
      setDebugStatus(status === 404 || status === 409 ? 'This Debug draft expired or became stale. Validate the current input again.' : 'Debug was not submitted.');
    } finally { setSubmitLoading(false); }
  };

  const resetDebug = () => {
    if (!debugForm) return;
    debugValidationGeneration.current++;
    clearLiveSourceStatus();
    setDebugInput(JSON.parse(JSON.stringify(debugForm.input || {})) as JsonObject);
    setDraft(null); setDebugError(''); setDebugStatus('Defaults restored. Validate before starting Debug.');
    setFormValid(true); setResetKey(value => value + 1); updateDirty(false);
  };

  const runCase = async () => {
    if (!detail || detail.type !== 'case' || !detail.logicalId || !detail.provenance?.suite) return;
    if (!await confirmRun({ title: 'Confirm Run', message: `Run Test Case ${detail.logicalId} now?`,
      confirmLabel: 'Run now', cancelLabel: 'Cancel' })) return;
    setDetailError(''); setDetailLoading(true);
    try {
      const accepted = await api.runCase({ packageId, suite: String(detail.provenance.suite), caseId: detail.logicalId, environment: environment || undefined, principal: principal.trim() || undefined });
      updateDirty(false); onJobAccepted(accepted.jobId);
    } catch (error) { setDetailError(userError(error, 'case run')); }
    finally { setDetailLoading(false); }
  };

  const changePrincipal = (next: string) => {
    setPrincipal(next); onPrincipalLabelChange?.(next);
  };

  const selectedResource = detail || resources.find(item => resourceKey(item) === selectedKey) || null;
  const debugEnabled = isRunnable(selectedResource);
  const selectedType = resourceRoute?.type;
  const groups = debugGroups(debugForm?.target.type || selectedType);
  const previewText = draft?.previewYaml || (draft?.preview ? JSON.stringify(draft.preview, null, 2) : '');
  const detailText = safeProjection(definition);
  const hasVisualActions = identity?.type === 'template' || identity?.type === 'flow';
  const requestedDetailIdentityKey = identity ? `${identity.packageId}:${identity.type}:${identity.resourceId}` : '';
  const detailRequestPending = Boolean(identity && (detailLoading || detailIdentityKey.current !== requestedDetailIdentityKey));
  const sourceIdentity = identity;
  const refreshResources = () => {
    refreshResourcesPending.current = refreshScope;
    liveSourceRefreshAckScope.current = null;
    setLiveSourceStatus(previous => previous?.scopeKey === liveSourceIdentityScopeKey
      ? { ...previous, status: 'unknown' }
      : { scopeKey: liveSourceIdentityScopeKey, status: 'unknown' });
    setResourceRefresh(value => value + 1);
  };
  const onTabsKeyDown = (event: KeyboardEvent<HTMLDivElement>) => {
    if (!['ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(event.key)) return;
    event.preventDefault();
    const tabs: DetailTab[] = ['definition', 'source', 'relations'];
    const currentIndex = tabs.indexOf(tab);
    const nextIndex = event.key === 'Home' ? 0 : event.key === 'End' ? tabs.length - 1
      : (currentIndex + (event.key === 'ArrowRight' ? 1 : -1) + tabs.length) % tabs.length;
    setTab(tabs[nextIndex]);
    if (identity) onResourceRouteChange({ type: identity.type, resourceId: identity.resourceId, logicalId: detail?.logicalId, tab: tabs[nextIndex], ...(resourceRoute?.actionId ? { actionId: resourceRoute.actionId } : {}) });
    event.currentTarget.querySelector<HTMLButtonElement>(`[data-tab="${tabs[nextIndex]}"]`)?.focus();
  };
  const selectDetailTab = (next: DetailTab) => {
    setTab(next);
    if (identity) onResourceRouteChange({ type: identity.type, resourceId: identity.resourceId, logicalId: detail?.logicalId, tab: next, ...(resourceRoute?.actionId ? { actionId: resourceRoute.actionId } : {}) });
  };

  return <main className="page-content att-explorer-page">
    {runConfirmationDialog}
    <header className="att-explorer-page-heading">
      <div><p className="att-explorer-breadcrumb">Packages / {packageId} / Explorer</p><h1>{identity ? 'Resource details' : listView === 'support' ? 'Supporting Package sources' : 'Package Explorer'}</h1>
        <p>{identity ? 'View the safe definition, source, and dependencies for this resource.' : listView === 'support'
          ? 'Inspect Package files, Testdata, manifest, and SUT Metrics definitions.'
          : 'Browse executable Package resources. Choose an execution environment from the RUN or Quick LOAD editor.'}</p></div>
    </header>

    <div className={`att-explorer-workspace${identity ? ' has-selected-resource' : ' is-list-first'}${identity ? '' : ' att-query-workspace'}`}>
      <aside className="att-explorer-navigation" aria-label="Resource navigation" hidden={Boolean(identity)}>
        <nav className="att-explorer-view-nav" aria-label="Package Explorer views">
          <button type="button" aria-pressed={listView === 'resources'} onClick={() => setListView('resources')}>Executable resources</button>
          <button type="button" aria-pressed={listView === 'support'} onClick={() => setListView('support')}>Supporting sources</button>
        </nav>
        <section className="att-explorer-supporting-sources" aria-label="Supporting Package sources" hidden={listView !== 'support'}>
          <header><h2>Supporting Package sources</h2>
            <p>These resources support execution and belong to the selected Package; they are not executable resource types.</p></header>
          <div className="att-explorer-support-links" role="group" aria-label="Package source destinations">
            {onOpenTestdata && <button type="button" className="button button-quiet" onClick={onOpenTestdata}>Testdata</button>}
            {onOpenPackageConfiguration && <button type="button" className="button button-quiet" onClick={onOpenPackageConfiguration}>Package manifest</button>}
          </div>
          <PackageFileCatalog api={api} packageId={packageId} active={listView === 'support'} locale={locale}
            onOpenFile={(path, origin, reference) => onOpenConfigurationFile?.(path, origin, reference)}
            onOpenResource={(target, actionId) => onResourceRouteChange({ ...target, tab: 'definition', ...(actionId ? { actionId } : {}) })} />
          {listView === 'support' && <PackageSutMetricsPanel key={JSON.stringify([packageId, environment])}
            api={api} packageId={packageId} environment={environment} refreshKey={resourceRefresh + inspectionRefresh} locale={locale} />}
        </section>
        <section className="att-explorer-executable-resources" aria-label="Executable Package resources" hidden={listView !== 'resources'}>
        <section className="att-query-filter-panel" aria-label="Resource filters">
          <h2>Resources</h2>
          <div className="att-query-filter-grid">
            <label>Search resources <input type="search" value={query} maxLength={200} onChange={event => { resetListPosition(); setQuery(event.currentTarget.value); }} /></label>
            <div className="att-explorer-type-filter">
              <span>{locale === 'zh-Hant' ? '資源類型' : 'Resource Type'}</span>
              <div className="att-explorer-categories" role="radiogroup" aria-label={locale === 'zh-Hant' ? '資源類型篩選' : 'Resource Type filters'}
              title={locale === 'zh-Hant' ? '選取類型以篩選目前清單。' : 'Select a type to filter the current resource list.'}
              onKeyDown={event => {
                const values = ['all', 'case', 'template', 'flow', 'tool'] as const;
                const current = values.indexOf(typeFilter as typeof values[number]);
                const next = event.key === 'Home' ? 0 : event.key === 'End' ? values.length - 1
                  : event.key === 'ArrowRight' ? (current + 1) % values.length
                    : event.key === 'ArrowLeft' ? (current + values.length - 1) % values.length : -1;
                if (next < 0) return;
                event.preventDefault();
                resetListPosition(); setTypeFilter(values[next]);
                event.currentTarget.querySelectorAll<HTMLButtonElement>('[role="radio"]')[next]?.focus();
              }}>
              {([
                ['all', 'All'], ['case', 'Test Cases'], ['template', 'Templates'], ['flow', 'Flows'], ['tool', 'Tools'],
              ] as Array<[ResourceSummary['type'] | 'all', string]>).map(([value, englishLabel]) => {
                const label = locale === 'zh-Hant'
                  ? ({ All: '全部', 'Test Cases': '測試案例', Templates: '範本', Flows: '流程', Tools: '工具' } as Record<string, string>)[englishLabel]
                  : englishLabel;
                return <button key={value} type="button" role="radio" aria-checked={typeFilter === value}
                  tabIndex={typeFilter === value ? 0 : -1}
                  onClick={() => { resetListPosition(); setTypeFilter(value); }}>{label}</button>;
              })}
              </div>
            </div>
          </div>
          <div className="att-query-filter-actions att-explorer-resource-actions" role="group" aria-label={locale === 'zh-Hant' ? '資源操作' : 'Resource actions'}>
            <button className="button button-quiet" type="button" onClick={() => { resetListPosition(); setQuery(''); setTypeFilter('all'); }}>{locale === 'zh-Hant' ? '清除篩選條件' : 'Clear filters'}</button>
            <button className="button button-quiet" type="button" disabled={loadingResources} onClick={refreshResources}>{locale === 'zh-Hant' ? '重新整理資源' : 'Refresh resources'}</button>
            {onValidatePackage && <button className="button button-quiet" type="button" title={validationHelp} onClick={onValidatePackage}>{validatePackageText}</button>}
            {onRunBatch && <button className="button button-primary" type="button" onClick={onRunBatch}>{locale === 'zh-Hant' ? '執行測試案例…' : 'Run Test Cases…'}</button>}
          </div>
        </section>
        <section className="att-query-results-panel" aria-label="Resource results">
          <p className="att-query-result-status" role="status" aria-live="polite">{resourceStatus}</p>
          {resourceError && <p className="att-error" role="alert">{resourceError}<button type="button" onClick={refreshResources}>Retry</button></p>}
          <ResourceTree items={resources} selectedKey={selectedKey} loading={loadingResources} nextCursor={cursor} sortKey={sortKey} direction={sortDirection} onSortChange={changeSort}
            onSelect={resource => onResourceRouteChange({ type: resource.type, resourceId: resource.resourceId, logicalId: resource.logicalId })}
            onRun={onRunTarget ? resource => onRunTarget({ type: resource.type, resourceId: resource.resourceId, logicalId: resource.logicalId }) : undefined}
            onQuickLoad={onOpenQuickLoad ? resource => onOpenQuickLoad({ packageId, type: resource.type, resourceId: resource.resourceId, logicalId: resource.logicalId }) : undefined}
            onLoadMore={() => void loadMore()} scrollContainerRef={resourceListRef} onListScroll={handleListScroll} />
          <p className="att-explorer-total">{totalResources.toLocaleString()} {typeFilter === 'all' ? 'package resources' : typeFilter + ' resources'}</p>
        </section>
        </section>
      </aside>

      <section className="att-explorer-detail" aria-label="Resource details" hidden={!identity}>
        {!identity && <div className="att-explorer-empty-state"><h2>Select a resource</h2><p>Choose a Case, Template, Flow, or Tool from the resource list.</p></div>}
        {identity && <>
          <div className="att-explorer-detail-actions">
            <button className="button button-quiet" type="button" onClick={() => onResourceRouteChange(null)}>Back to resources</button>
            <button className="button button-quiet" type="button" disabled={detailLoading} onClick={refreshResources}>{locale === 'zh-Hant' ? '重新整理資源' : 'Refresh resources'}</button>
          </div>
          <header className="att-resource-title">
            <div><p>{identity.type} · {packageId}</p><h2>{detail?.name || detail?.logicalId || identity.resourceId}</h2>
              <p>{detail?.description || detail?.logicalId || ''}</p></div>
            {detail?.state === 'invalid' && <span className="att-status-badge" data-state="error">Invalid resource</span>}
          </header>
          {detail?.executionReadiness && <section aria-label="Execution readiness" className="att-diagnostic">
            <p>Metadata {detail.metadataState === 'available' ? 'available' : 'invalid'} · Execution {detail.executionReadiness.state === 'dependency-unresolved'
              ? 'dependencies unresolved' : detail.executionReadiness.state === 'invalid' ? 'invalid' : 'not validated'}
              {detail.executionReadiness.environment ? ` (${detail.executionReadiness.environment})` : ''}.</p>
            {detail.executionReadiness.diagnostics?.map((item, index) => <p key={`${item.code}:${index}`}>
              {item.code ? `${item.code}: ` : ''}{item.summary}{item.remediation ? ` ${item.remediation}` : ''}
            </p>)}
            {detail.executionReadiness.diagnosticsTruncated && <p>Additional requirements are omitted. Validate the selected target for complete execution checks.</p>}
          </section>}
          <div className="att-explorer-detail-actions">
            {onRunTarget && detail && detail.state !== 'invalid' && <button className="button button-primary" type="button" onClick={() => onRunTarget({ type: identity.type, resourceId: identity.resourceId, logicalId: detail?.logicalId })}>Run</button>}
            {onValidateTarget && detail && detail.type === 'case' && detail.logicalId && <button className="button button-quiet" type="button"
              title={validationHelp} onClick={() => onValidateTarget('case', detail.resourceId, { type: 'case', resourceId: detail.resourceId, logicalId: detail.logicalId })}>{validationText.case}</button>}
            {onValidateTarget && detail && detail.type !== 'case' && <button className="button button-quiet" type="button"
              title={validationHelp} onClick={() => onValidateTarget(detail.type, detail.resourceId, { type: detail.type, resourceId: detail.resourceId, logicalId: detail.logicalId })}>{validationText.resource}</button>}
            {onValidateTarget && detail?.type === 'case' && safeSuiteTarget(detail.provenance?.suite) && <button className="button button-quiet" type="button"
              title={validationHelp} onClick={() => onValidateTarget('suite', safeSuiteTarget(detail.provenance?.suite)!, { type: 'case', resourceId: detail.resourceId, logicalId: detail.logicalId })}>{validationText.suite}</button>}
            {onOpenQuickLoad && detail && detail.state !== 'invalid' && ['template','flow','tool'].includes(identity.type) && <button className="button button-quiet" type="button" onClick={() => onOpenQuickLoad({ packageId, type: identity.type, resourceId: identity.resourceId, logicalId: detail?.logicalId })}>Quick LOAD</button>}
          </div>
          {detailLoading && <p role="status">Loading resource detail…</p>}
          {detailError && <p className="att-error" role="alert">{detailError}</p>}
          <div className="att-explorer-tabs" role="tablist" aria-label="Resource content" onKeyDown={onTabsKeyDown}>
            {(['definition', 'source', 'relations'] as const).map(name => <button key={name} type="button" role="tab" data-tab={name}
              id={`att-explorer-tab-${name}`} aria-selected={tab === name} aria-controls={`att-explorer-panel-${name}`}
              tabIndex={tab === name ? 0 : -1} onClick={() => selectDetailTab(name)}>{name === 'definition' ? hasVisualActions ? 'Visual' : 'Definition' : name === 'source' ? 'Source' : 'Dependencies'}</button>)}
          </div>
          <section id="att-explorer-panel-definition" role="tabpanel" aria-labelledby="att-explorer-tab-definition" hidden={tab !== 'definition'}>
            {hasVisualActions
              ? definition == null && detailRequestPending ? <p role="status">Loading action definition…</p>
                : definition == null && detailError ? <p role="status">The action definition could not be loaded.</p>
                  : definition == null ? <p>No definition projection is available.</p>
                    : <ActionInspector definition={definition} actionOrder={actionOrder} resourceType={identity.type === 'flow' ? 'flow' : 'template'}
                        resourceId={identity.resourceId} references={detail?.references}
                        selectedActionId={resourceRoute?.actionId}
                        onSelectAction={actionId => onResourceRouteChange({ type: identity.type, resourceId: identity.resourceId,
                          logicalId: detail?.logicalId, tab: 'definition', actionId })}
                        onOpenFlow={targetId => onResourceRouteChange({ type: 'flow', resourceId: targetId, tab: 'definition' })}
                        onOpenFile={(path, origin, reference) => onOpenConfigurationFile?.(path, origin, reference)} />
              : definition == null && !detailRequestPending ? <p>No definition projection is available.</p>
                : <CodeEditor value={detailText} language="json" label="Safe resource definition" readOnly sourcePath={detail?.sourcePath} fileReferences={[]} />}
          </section>
          {sourceIdentity && <section id="att-explorer-panel-source" role="tabpanel" aria-labelledby="att-explorer-tab-source" hidden={tab !== 'source'}>
            {tab === 'source' && !detailRequestPending && <SourceViewer
              key={requestedDetailIdentityKey} api={api} identity={sourceIdentity}
              available={detail?.sourceAvailable === true} active resource={detail}
              onFileReference={(path, origin, reference) => onOpenConfigurationFile?.(path, origin, reference)} locale={locale} />}
          </section>}
          <section id="att-explorer-panel-relations" role="tabpanel" aria-labelledby="att-explorer-tab-relations" hidden={tab !== 'relations'}>
            <div className="att-relation-columns">
              <div><h3>References</h3><ul>{(detail?.references || []).map((reference, index) => <ExplorerReference key={`${reference.type}:${reference.logicalId || reference.resourceId}:${index}`} reference={reference} onOpen={onResourceRouteChange} onOpenFile={onOpenConfigurationFile} sourceIdentity={identity} />)}</ul>{!detail?.references?.length && <p>None</p>}
                {detail?.fileDependenciesTruncated && <p role="status">Additional Package file dependencies were omitted by the Server safety limit.</p>}</div>
              <div><h3>Referenced by</h3><ul>{(detail?.referencedBy || []).map((reference, index) => <ExplorerReference key={`${reference.type}:${reference.resourceId}:${index}`} reference={reference} onOpen={onResourceRouteChange} />)}</ul>{!detail?.referencedBy?.length && <p>None</p>}</div>
            </div>
            {detail?.diagnostics?.map((item, index) => <p className="att-diagnostic" key={`${item.code}:${index}`}>{item.code ? `${item.code}: ` : ''}{item.summary}</p>)}
          </section>
        </>}
      </section>

      <aside className="att-explorer-inspector" aria-label="Contextual actions" hidden>
        <h2>Inspector</h2>
        {!selectedResource && <p>Select a resource to view its metadata and actions.</p>}
        {selectedResource && <>
          <dl className="att-resource-meta"><div><dt>Type</dt><dd>{selectedResource.type}</dd></div>
            <div><dt>Logical ID</dt><dd>{selectedResource.logicalId || '—'}</dd></div>
            <div><dt>State</dt><dd>{selectedResource.state || 'ready'}</dd></div>
            <div><dt>Tags</dt><dd>{selectedResource.tags?.join(', ') || '—'}</dd></div></dl>
          <label>Anonymous job label (optional)<input value={principal} maxLength={120} onChange={event => changePrincipal(event.currentTarget.value)} /></label>
          {selectedResource.type === 'case' && <button type="button" disabled={detailLoading || !detail?.provenance?.suite || !detail.logicalId} onClick={() => void runCase()}>Run selected case</button>}
          {debugEnabled && <button type="button" aria-expanded={debugOpen} onClick={() => setDebugOpen(value => !value)}>{debugOpen ? 'Close Run' : 'Run this target'}</button>}
          {onOpenQuickLoad && debugEnabled && identity && <button type="button" onClick={() => onOpenQuickLoad({ ...identity, logicalId: selectedResource.logicalId })}>Quick Load</button>}
          {debugOpen && <section className="att-debug-panel" aria-labelledby="att-debug-heading">
            <h3 id="att-debug-heading">Run</h3>
            <p className="att-debug-status" role="status" aria-live="polite">{debugStatus}</p>
            {debugError && <p className="att-error" role="alert">{debugError}</p>}
            {debugForm && <>
              <TypedSidecarForm key={`${selectedRouteKey}:${resetKey}`} value={debugInput} groups={groups} resetKey={resetKey}
                onChange={setBusinessInput} onValidityChange={valid => {
                  setFormValid(valid);
                  if (!valid) { debugValidationGeneration.current++; clearLiveSourceStatus(); setDraft(null); }
                }} />
              <label><input type="checkbox" checked={diagnosticMode} onChange={event => { clearLiveSourceStatus(); setDiagnosticMode(event.target.checked); setDraft(null); debugValidationGeneration.current++; updateDirty(true); }} />Debug diagnostics</label>
              <div className="att-debug-actions">
                <button type="button" onClick={resetDebug} disabled={previewLoading || submitLoading}>Reset defaults</button>
                <button type="button" onClick={() => void previewDebug()} disabled={previewLoading || submitLoading || !formValid}>{previewLoading ? 'Validating…' : 'Validate and preview'}</button>
                <button type="button" onClick={() => void startDebug()} disabled={submitLoading || previewLoading || !formValid}>{submitLoading ? 'Starting…' : 'Run Now'}</button>
                {onScheduleDebug && <button type="button" onClick={() => void scheduleDebug()} disabled={submitLoading || previewLoading || !formValid}>Schedule…</button>}
              </div>
              <p className="att-help" role="note">Scheduling keeps this validated Debug target, environment and input snapshot. Protected package defaults remain server-managed and are not saved as schedule values.</p>
              {previewText && <section className="att-debug-preview"><h4>Safe effective Debug preview</h4><CodeEditor value={previewText} language={draft?.previewYaml ? 'yaml' : 'json'} label="Safe effective Debug preview" readOnly /></section>}
              {draft && <LiveSourceApprovalStatus
                approval={liveSourceStatus?.scopeKey === liveSourceIdentityScopeKey ? liveSourceStatus.diagnosticApproval : undefined}
                lastValidatedApproval={liveSourceStatus?.scopeKey === liveSourceIdentityScopeKey ? liveSourceStatus.lastValidatedApproval : undefined}
                currentStatus={liveSourceStatus?.scopeKey === liveSourceIdentityScopeKey ? liveSourceStatus.status : 'unknown'} />}
            </>}
          </section>}
        </>}
      </aside>
    </div>
  </main>;
}
