import { useCallback, useContext, useEffect, useRef, useState } from 'react';
import { AppShellContext } from '../../AppShell';
import { inspectionCache } from '../../inspectionCache';
import { useAcknowledgedInspectionRefresh } from '../../useInspectionRefresh';
import { compareLiveSourceApprovals, isCompleteLiveSourceApproval, liveSourceApprovalExpiresAt } from './LiveSourceApprovalStatus';

export type LiveSourceComparison = 'current' | 'stale' | 'unknown';
export type LiveSourceValidationTicket = {
  scopeKey: string;
  generation: number;
  previousApproval?: unknown;
  refreshAcknowledged: boolean;
};
export type LiveSourceRefreshTicket = { scopeKey: string; generation: number };
type LiveSourceView = {
  scopeKey: string;
  generation: number;
  status: LiveSourceComparison;
  lastValidatedApproval?: unknown;
  diagnosticApproval?: unknown;
  statusExpiresAt?: number;
};
type ComparisonContext = {
  scopeKey: string;
  generation: number;
  previousApproval?: unknown;
  refreshAcknowledged: boolean;
};
type PackageRefresh = (packageId: string, signal: AbortSignal) => Promise<unknown>;

function emptyView(scopeKey: string, generation: number): LiveSourceView {
  return { scopeKey, generation, status: 'unknown' };
}

/**
 * Tracks only explicit, same-scope validation observations. The refresh acknowledgement
 * is consumed by one manual validation; edits, session changes and newer requests clear it.
 */
export function useLiveSourceApprovalComparison(routeScopeKey: string) {
  const authContextKey = useContext(AppShellContext)?.authContextKey || '';
  const authContextTrusted = Boolean(authContextKey && !authContextKey.startsWith('auth:'));
  const scopeKey = JSON.stringify([routeScopeKey, authContextKey, inspectionCache.sessionEpoch]);
  const contextRef = useRef<ComparisonContext>({ scopeKey, generation: 0, refreshAcknowledged: false });
  const [view, setView] = useState<LiveSourceView>(() => emptyView(scopeKey, 0));
  if (contextRef.current.scopeKey !== scopeKey) {
    contextRef.current = { scopeKey, generation: contextRef.current.generation + 1, refreshAcknowledged: false };
  }
  const currentContext = useCallback(() => contextRef.current.scopeKey === scopeKey ? contextRef.current : undefined, [scopeKey]);
  const currentView = view.scopeKey === scopeKey && view.generation === contextRef.current.generation
    ? view : emptyView(scopeKey, contextRef.current.generation);

  const beginRefresh = useCallback((): LiveSourceRefreshTicket => {
    const context = currentContext();
    if (!context) return { scopeKey, generation: -1 };
    context.generation++;
    context.refreshAcknowledged = false;
    setView({ ...emptyView(scopeKey, context.generation), lastValidatedApproval: context.previousApproval });
    return { scopeKey, generation: context.generation };
  }, [currentContext, scopeKey]);

  const acknowledgeRefresh = useCallback((ticket: LiveSourceRefreshTicket): boolean => {
    const context = currentContext();
    if (!context || ticket.scopeKey !== scopeKey || ticket.generation !== context.generation) return false;
    context.refreshAcknowledged = true;
    setView({ ...emptyView(scopeKey, context.generation), lastValidatedApproval: context.previousApproval });
    return true;
  }, [currentContext, scopeKey]);

  const failRefresh = useCallback((ticket: LiveSourceRefreshTicket): boolean => {
    const context = currentContext();
    if (!context || ticket.scopeKey !== scopeKey || ticket.generation !== context.generation) return false;
    context.refreshAcknowledged = false;
    setView({ ...emptyView(scopeKey, context.generation), lastValidatedApproval: context.previousApproval });
    return true;
  }, [currentContext, scopeKey]);

  const beginValidation = useCallback((): LiveSourceValidationTicket => {
    const context = currentContext();
    if (!context) return { scopeKey, generation: -1, refreshAcknowledged: false };
    context.generation++;
    const ticket: LiveSourceValidationTicket = {
      scopeKey,
      generation: context.generation,
      previousApproval: context.previousApproval,
      refreshAcknowledged: context.refreshAcknowledged,
    };
    context.refreshAcknowledged = false;
    setView({ ...emptyView(scopeKey, context.generation), lastValidatedApproval: context.previousApproval });
    return ticket;
  }, [currentContext, scopeKey]);

  const completeValidation = useCallback((ticket: LiveSourceValidationTicket, approval: unknown): boolean => {
    const context = currentContext();
    if (!context || ticket.scopeKey !== scopeKey || ticket.generation !== context.generation) return false;
    const usable = isCompleteLiveSourceApproval(approval);
    const previousExpiry = liveSourceApprovalExpiresAt(ticket.previousApproval);
    const candidateExpiry = liveSourceApprovalExpiresAt(approval);
    if (usable) context.previousApproval = approval;
    const status = ticket.refreshAcknowledged && authContextTrusted
      ? compareLiveSourceApprovals(ticket.previousApproval, approval)
      : 'unknown';
    const statusExpiresAt = status !== 'unknown' && previousExpiry !== undefined && candidateExpiry !== undefined
      ? Math.min(previousExpiry, candidateExpiry) : undefined;
    setView({ scopeKey, generation: context.generation, status,
      lastValidatedApproval: usable ? approval : ticket.previousApproval,
      diagnosticApproval: approval, statusExpiresAt });
    return true;
  }, [authContextTrusted, currentContext, scopeKey]);

  const failValidation = useCallback((ticket: LiveSourceValidationTicket): boolean => {
    const context = currentContext();
    if (!context || ticket.scopeKey !== scopeKey || ticket.generation !== context.generation) return false;
    context.refreshAcknowledged = false;
    setView({ ...emptyView(scopeKey, context.generation), lastValidatedApproval: context.previousApproval });
    return true;
  }, [currentContext, scopeKey]);

  const invalidate = useCallback(() => {
    const context = currentContext();
    if (!context) return;
    context.generation++;
    context.previousApproval = undefined;
    context.refreshAcknowledged = false;
    setView(emptyView(scopeKey, context.generation));
  }, [currentContext, scopeKey]);

  useEffect(() => {
    const expiry = currentView.statusExpiresAt;
    if ((currentView.status !== 'current' && currentView.status !== 'stale') || expiry === undefined) return;
    const generation = currentView.generation;
    const delay = Math.max(0, expiry - Date.now());
    const timer = window.setTimeout(() => setView(previous =>
      previous.scopeKey === scopeKey && previous.generation === generation
        ? { ...previous, status: 'unknown', statusExpiresAt: undefined }
        : previous), Math.min(delay, 2_147_000_000));
    return () => window.clearTimeout(timer);
  }, [currentView.generation, currentView.status, currentView.statusExpiresAt, scopeKey]);

  return { ...currentView, beginRefresh, acknowledgeRefresh, failRefresh, beginValidation,
    completeValidation, failValidation, invalidate };
}

/** Performs only the explicit bounded Package refresh; it never revalidates or dispatches. */
export function useLiveSourceApprovalStatus(scopeKey: string, packageId: string, refreshPackage?: PackageRefresh) {
  const comparison = useLiveSourceApprovalComparison(scopeKey);
  const activeScopeKey = comparison.scopeKey;
  const runAcknowledgedRefresh = useAcknowledgedInspectionRefresh(activeScopeKey);
  const [refreshView, setRefreshView] = useState<{ scopeKey: string; state: 'idle' | 'refreshing' | 'acknowledged' | 'error' }>({ scopeKey: activeScopeKey, state: 'idle' });
  useEffect(() => { setRefreshView({ scopeKey: activeScopeKey, state: 'idle' }); }, [activeScopeKey]);

  const beginValidation = useCallback(() => {
    setRefreshView({ scopeKey: activeScopeKey, state: 'idle' });
    return comparison.beginValidation();
  }, [activeScopeKey, comparison.beginValidation]);
  const completeValidation = useCallback((ticket: LiveSourceValidationTicket, approval: unknown) => {
    setRefreshView({ scopeKey: activeScopeKey, state: 'idle' });
    return comparison.completeValidation(ticket, approval);
  }, [activeScopeKey, comparison.completeValidation]);
  const failValidation = useCallback((ticket: LiveSourceValidationTicket) => {
    setRefreshView({ scopeKey: activeScopeKey, state: 'idle' });
    return comparison.failValidation(ticket);
  }, [activeScopeKey, comparison.failValidation]);
  const invalidate = useCallback(() => {
    setRefreshView({ scopeKey: activeScopeKey, state: 'idle' });
    comparison.invalidate();
  }, [activeScopeKey, comparison.invalidate]);

  const refresh = useCallback(async (): Promise<boolean> => {
    if (!packageId || !refreshPackage) return false;
    const ticket = comparison.beginRefresh();
    setRefreshView({ scopeKey: activeScopeKey, state: 'refreshing' });
    try {
      const result = await runAcknowledgedRefresh(
        signal => refreshPackage(packageId, signal),
        () => inspectionCache.invalidatePackage(packageId),
      );
      if (result.status !== 'acknowledged') {
        comparison.failRefresh(ticket);
        setRefreshView(previous => previous.scopeKey === activeScopeKey ? { scopeKey: activeScopeKey, state: 'idle' } : previous);
        return false;
      }
      const accepted = comparison.acknowledgeRefresh(ticket);
      setRefreshView(previous => previous.scopeKey === activeScopeKey
        ? { scopeKey: activeScopeKey, state: accepted ? 'acknowledged' : 'idle' } : previous);
      return accepted;
    } catch {
      comparison.failRefresh(ticket);
      setRefreshView(previous => previous.scopeKey === activeScopeKey ? { scopeKey: activeScopeKey, state: 'error' } : previous);
      return false;
    }
  }, [comparison.acknowledgeRefresh, comparison.beginRefresh, comparison.failRefresh,
    activeScopeKey, packageId, refreshPackage, runAcknowledgedRefresh]);

  return { ...comparison, beginValidation, completeValidation, failValidation, invalidate,
    refresh, refreshState: refreshView.scopeKey === activeScopeKey ? refreshView.state : 'idle' as const };
}
