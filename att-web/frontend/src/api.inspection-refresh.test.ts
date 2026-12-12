// @vitest-environment jsdom
import { afterEach, describe, expect, it, vi } from 'vitest';
import { apiBaseUrl, request } from './api';
import { inspectionCache } from './inspectionCache';
import { AcknowledgedInspectionRefresh } from './useInspectionRefresh';

const deferred = <T,>() => {
  let resolve!: (value: T) => void;
  let reject!: (error: unknown) => void;
  const promise = new Promise<T>((yes, no) => { resolve = yes; reject = no; });
  return { promise, resolve, reject };
};

describe('explicit API inspection refresh', () => {
  afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks(); });

  it('resolves API requests below a non-root UI context', () => {
    const originalUrl = window.location.href;
    try {
      window.history.replaceState({}, '', '/tools/att/ui/index.html');
      expect(apiBaseUrl().pathname).toBe('/tools/att/api/v1/');
    } finally {
      window.history.replaceState({}, '', originalUrl);
    }
  });

  it('defers revision and subscriber invalidation until the refresh response is acknowledged', async () => {
    const context = `acknowledged-refresh-${Date.now()}`;
    inspectionCache.setContext(context);
    const pending = deferred<Response>();
    const fetchMock = vi.fn(async (input: URL | RequestInfo) => {
      const url = new URL(String(input));
      if (url.pathname.endsWith('/auth/capabilities')) return Response.json({ inspectionCacheContext: context });
      if (url.pathname.endsWith('/packages/payments/resources')) return pending.promise;
      throw new Error(`Unexpected fixture request: ${url.pathname}`);
    });
    vi.stubGlobal('fetch', fetchMock);
    const gate = new AcknowledgedInspectionRefresh('explorer:payments:SIT');
    const invalidatePackage = vi.spyOn(inspectionCache, 'invalidatePackage');
    const revision = vi.spyOn(inspectionCache, 'revision');
    const subscriber = vi.fn();
    const unsubscribe = inspectionCache.subscribe(subscriber);

    try {
      const refresh = gate.run(
        signal => request<{ items: unknown[]; total: number }>('packages/payments/resources?refresh=true', { signal }),
        () => inspectionCache.invalidatePackage('payments'),
      );
      await vi.waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(2));
      expect(invalidatePackage).not.toHaveBeenCalled();
      expect(revision).not.toHaveBeenCalled();
      expect(subscriber).not.toHaveBeenCalled();

      pending.resolve(Response.json({ items: [], total: 0 }, {
        headers: { 'X-ATT-Inspection-Revision': 'server-refresh-revision' },
      }));
      await expect(refresh).resolves.toMatchObject({ status: 'acknowledged', value: { items: [], total: 0 } });
      expect(revision).not.toHaveBeenCalled();
      expect(invalidatePackage).toHaveBeenCalledTimes(1);
      expect(subscriber).toHaveBeenCalledTimes(1);
    } finally {
      unsubscribe();
      gate.dispose();
    }
  });
});
