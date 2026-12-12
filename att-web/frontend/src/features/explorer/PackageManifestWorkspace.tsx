import { useEffect, useRef, useState } from 'react';
import { CodeEditor } from '../code/CodeEditor';
import { inspectionCache } from '../../inspectionCache';
import { useAcknowledgedInspectionRefresh, useInspectionSessionEpoch } from '../../useInspectionRefresh';
import type { ManifestProjection, ManifestView, PackageManifestApi } from './packageManifest';
import './configuration-workspace.css';

const shown = (value: unknown) => typeof value === 'string' ? value : JSON.stringify(value, null, 2);

export function PackageManifestWorkspace({ api, packageId, environment, onEnvironmentChange }: {
  api: PackageManifestApi;
  packageId: string;
  environment: string;
  onEnvironmentChange(environment: string): void;
}) {
  const [view, setView] = useState<ManifestView>('effective');
  const [selection, setSelection] = useState(environment);
  const [projection, setProjection] = useState<ManifestProjection | null>(null);
  const [busy, setBusy] = useState(true);
  const [error, setError] = useState('');
  const sessionEpoch = useInspectionSessionEpoch();
  const scopeKey = JSON.stringify([window.location.hash, packageId, environment, view, sessionEpoch]);
  const runAcknowledgedRefresh = useAcknowledgedInspectionRefresh(scopeKey);
  const requestGeneration = useRef(0);
  const activeController = useRef<AbortController | null>(null);
  const [refreshingScope, setRefreshingScope] = useState<string | null>(null);

  useEffect(() => { setSelection(environment); }, [environment]);
  useEffect(() => {
    const generation = ++requestGeneration.current;
    activeController.current?.abort();
    const controller = new AbortController();
    activeController.current = controller;
    setBusy(true); setError(''); setProjection(null); setRefreshingScope(null);
    api.getPackageManifest(packageId, view, environment || undefined, controller.signal).then(result => {
      if (!controller.signal.aborted && generation === requestGeneration.current) setProjection(result);
    }).catch(failure => {
      if (controller.signal.aborted || generation !== requestGeneration.current) return;
      const status = failure && typeof failure === 'object' && 'status' in failure ? Number(failure.status) : 0;
      setError(status === 401 ? 'Sign in again to inspect the Package Manifest.'
        : status === 403 || status === 404 ? 'The Package Manifest is unavailable for this account or Package.'
        : 'The Package Manifest could not be loaded. Try refreshing.');
    }).finally(() => {
      if (generation === requestGeneration.current && !controller.signal.aborted) setBusy(false);
      if (activeController.current === controller) activeController.current = null;
    });
    return () => {
      controller.abort();
      if (activeController.current === controller) activeController.current = null;
      if (requestGeneration.current === generation) requestGeneration.current++;
    };
  }, [api, packageId, view, environment, scopeKey]);

  const refresh = async () => {
    if (busy) return;
    const generation = ++requestGeneration.current;
    activeController.current?.abort();
    activeController.current = null;
    setBusy(true); setError(''); setRefreshingScope(scopeKey);
    try {
      const result = await runAcknowledgedRefresh(
        signal => api.getPackageManifest(packageId, view, environment || undefined, signal, true),
        () => inspectionCache.invalidatePackage(packageId),
      );
      if (result.status !== 'acknowledged' || generation !== requestGeneration.current) return;
      setProjection(result.value);
    } catch (failure) {
      if (generation !== requestGeneration.current) return;
      const status = failure && typeof failure === 'object' && 'status' in failure ? Number(failure.status) : 0;
      setError(status === 401 ? 'Sign in again to inspect the Package Manifest.'
        : status === 403 || status === 404 ? 'The Package Manifest is unavailable for this account or Package.'
        : 'The Package Manifest could not be refreshed. Retry when the Server is available.');
    } finally {
      if (generation === requestGeneration.current) { setBusy(false); setRefreshingScope(null); }
    }
  };

  const fields = projection?.fields;
  return <section className="att-manifest-workspace" aria-label="Package Configuration">
    <header><h2>Package Configuration · {packageId}</h2>
      <p>Inspect the Package defaults and Testdata declared in <code>package.yaml</code>.</p>
      <button type="button" disabled={busy} onClick={() => void refresh()}>{refreshingScope === scopeKey ? 'Refreshing Package Configuration…' : 'Refresh Package Configuration'}</button>
    </header>
    <nav aria-label="Package Configuration views">{(['source', 'declared', 'effective', 'compare'] as const).map(item =>
      <button key={item} type="button" aria-pressed={view === item} onClick={() => setView(item)}>
        {item === 'compare' ? 'Compare with Global' : item[0].toUpperCase() + item.slice(1)}
      </button>)}</nav>
    {(view === 'effective' || view === 'compare') && <form onSubmit={event => { event.preventDefault(); onEnvironmentChange(selection.trim()); }}>
      <label>Environment override <input value={selection} onChange={event => setSelection(event.target.value)} placeholder="Use Package or Global default" maxLength={128} /></label>
      <button type="submit">Apply Environment</button>
      {projection?.environment && <p>Resolved Environment: <strong>{projection.environment}</strong> · Origin: {projection.environmentOrigin}</p>}
    </form>}
    {error && <p role="alert">{error}</p>}
    {busy && <p role="status">Loading Package Configuration…</p>}
    {projection && <>
      <p>{projection.present ? 'Manifest present' : 'No Manifest: conventional roots and empty Package Testdata apply.'}</p>
      {projection.diagnostics?.map((text, index) => <p key={index}>{text}</p>)}
      {view === 'source' && (projection.available ? <>
        {projection.redacted && <p>Some source values are masked.</p>}
        <CodeEditor value={projection.text || ''} language="yaml" label="Package Manifest source" readOnly maxCharacters={262144} />
      </> : <p>Source unavailable under the current source browsing policy.</p>)}
      {view === 'declared' && <CodeEditor value={shown(projection.declared) || '{}'} language="json" label="Declared Package Configuration" readOnly />}
      {fields && <table><caption>Effective values and origins</caption>
        <thead><tr><th>Field</th><th>Value</th><th>Origin</th>{view === 'compare' && <th>Global value</th>}</tr></thead>
        <tbody>{Object.entries(fields).map(([name, field]) => {
          const global = projection.globalFields?.[name];
          return <tr key={name}><th scope="row">{name}</th><td><pre>{field.masked ? '[REDACTED]' : shown(field.value)}</pre></td>
            <td>{field.origin} · {field.authoredPath}</td>
            {view === 'compare' && <td><pre>{global?.masked ? '[REDACTED]' : shown(global?.value)}</pre></td>}</tr>;
        })}</tbody>
      </table>}
    </>}
  </section>;
}
