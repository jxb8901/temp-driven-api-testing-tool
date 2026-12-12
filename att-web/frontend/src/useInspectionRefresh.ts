import { useCallback, useEffect, useLayoutEffect, useRef, useSyncExternalStore } from 'react';
import { inspectionCache } from './inspectionCache';
let revision = 0;
inspectionCache.subscribe(() => { revision++; });
export function useInspectionRefresh(shared = false) {
  return useSyncExternalStore(inspectionCache.subscribe, () => shared ? inspectionCache.sharedEpoch : revision);
}

export function useInspectionSessionEpoch() {
  return useSyncExternalStore(inspectionCache.subscribeSession, () => inspectionCache.sessionEpoch);
}

export type AcknowledgedInspectionRefreshResult<T> =
  | { status: 'acknowledged'; value: T }
  | { status: 'stale' };

function isAbortError(error: unknown): boolean {
  return Boolean(error && typeof error === 'object' && 'name' in error && error.name === 'AbortError');
}

/**
 * Coordinates one server-acknowledged refresh. Cache subscribers are invalidated
 * only after the scoped refresh request succeeds and its scope is still current.
 */
export class AcknowledgedInspectionRefresh {
  private generation = 0;
  private controller: AbortController | null = null;
  private readonly unsubscribeSession: () => void;

  constructor(private scope: string) {
    this.unsubscribeSession = inspectionCache.subscribeSession(() => this.cancel());
  }

  updateScope(scope: string) {
    if (this.scope === scope) return;
    this.scope = scope;
    this.cancel();
  }

  cancel() {
    this.generation++;
    this.controller?.abort();
    this.controller = null;
  }

  dispose() {
    this.cancel();
    this.unsubscribeSession();
  }

  async run<T>(
    request: (signal: AbortSignal) => Promise<T>,
    invalidate: (value: T) => void,
    externalSignal?: AbortSignal,
  ): Promise<AcknowledgedInspectionRefreshResult<T>> {
    const previous = this.controller;
    const generation = ++this.generation;
    previous?.abort();
    const controller = new AbortController();
    const scope = this.scope;
    const sessionEpoch = inspectionCache.sessionEpoch;
    this.controller = controller;
    const abortWithCaller = () => controller.abort();
    externalSignal?.addEventListener('abort', abortWithCaller, { once: true });
    if (externalSignal?.aborted) controller.abort();

    const isCurrent = () => this.controller === controller
      && this.generation === generation
      && this.scope === scope
      && !controller.signal.aborted
      && sessionEpoch === inspectionCache.sessionEpoch;
    try {
      const value = await request(controller.signal);
      if (!isCurrent()) return { status: 'stale' };
      invalidate(value);
      return { status: 'acknowledged', value };
    } catch (error) {
      if (!isCurrent() || isAbortError(error)) return { status: 'stale' };
      throw error;
    } finally {
      externalSignal?.removeEventListener('abort', abortWithCaller);
      if (this.controller === controller) this.controller = null;
    }
  }
}

export type AcknowledgedInspectionRefreshRunner = <T>(
  request: (signal: AbortSignal) => Promise<T>,
  invalidate: (value: T) => void,
  externalSignal?: AbortSignal,
) => Promise<AcknowledgedInspectionRefreshResult<T>>;

/**
 * Supplies the shared acknowledgement gate to refresh buttons. Include the
 * current route, Package, Environment, and session epoch in scopeKey so an
 * obsolete refresh is aborted as its viewing context changes.
 */
export function useAcknowledgedInspectionRefresh(scopeKey: string): AcknowledgedInspectionRefreshRunner {
  const gateRef = useRef<AcknowledgedInspectionRefresh | null>(null);
  if (!gateRef.current) gateRef.current = new AcknowledgedInspectionRefresh(scopeKey);
  const gate = gateRef.current;

  useLayoutEffect(() => { gate.updateScope(scopeKey); }, [gate, scopeKey]);
  useEffect(() => () => gate.dispose(), [gate]);

  return useCallback<AcknowledgedInspectionRefreshRunner>(
    (request, invalidate, externalSignal) => gate.run(request, invalidate, externalSignal),
    [gate],
  );
}
