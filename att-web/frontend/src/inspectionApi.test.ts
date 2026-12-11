import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from './api';
import { inspectionCache } from './inspectionCache';
const json = (value: unknown, status = 200, headers: Record<string, string> = {}) => new Response(JSON.stringify(value), { status, headers });

describe('inspection transport caching', () => {
  beforeEach(() => inspectionCache.resetSession());
  afterEach(() => { inspectionCache.resetSession(); vi.unstubAllGlobals(); });

  it('routes shared configuration without a Package and never reuses a stale HTTP projection', async () => {
    const reads = vi.fn(async (_url: URL, init: RequestInit) => { expect(init.cache).toBe('no-store'); return json({ state: 'ready' }); });
    vi.stubGlobal('fetch', reads);
    await api.getDeclaredConfiguration('');
    await api.getEffectiveConfiguration('', { environment: 'SIT' });
    await api.compareConfiguration('', { left: 'SIT', right: 'UAT', section: 'dbhelpers' });
    await api.listConfigurationFiles!('', '', undefined, 0);
    await api.getConfigurationFileSource!('', 'config/config.yaml');
    const paths = reads.mock.calls.map(([url]) => url.pathname);
    expect(paths.every(path => path.includes('/configuration') && !path.includes('/packages/'))).toBe(true);
    inspectionCache.select('jeffreyjiang', 'SIT');
    await api.getDeclaredConfiguration('');
    expect(reads).toHaveBeenCalledTimes(6);
  });

  it('sends explicit refresh through the existing authenticated read routes', async () => {
    const reads = vi.fn();
    vi.stubGlobal('fetch', vi.fn(async (url: URL, init: RequestInit) => {
      expect(init.method || 'GET').toBe('GET');
      expect(init.cache).toBe('no-store');
      if (url.pathname.endsWith('/auth/capabilities')) return json({ inspectionCacheContext: 'alice:USER:policy-1' });
      reads(url.toString()); return json({ items: [], total: 0, fields: {} });
    }));
    await api.listResources('payments', { type: 'all', refresh: true });
    await api.getPackageManifest('payments', 'effective', 'SIT', undefined, true);
    await api.listConfigurationFiles!('', undefined, undefined, 0, undefined, true);
    const urls = reads.mock.calls.map(([value]) => new URL(String(value)));
    expect(urls[0].pathname).toBe('/api/v1/packages/payments/resources');
    expect(urls[0].searchParams.get('refresh')).toBe('true');
    expect(urls[1].pathname).toBe('/api/v1/packages/payments/package-configuration/effective');
    expect(urls[1].searchParams.get('refresh')).toBe('true');
    expect(urls[2].pathname).toBe('/api/v1/configuration/files');
    expect(urls[2].searchParams.get('refresh')).toBe('true');
  });

  it('bypasses browser query caching for every explicit refresh and keeps a rejected refresh from bumping the shared epoch', async () => {
    const reads = vi.fn();
    vi.stubGlobal('fetch', vi.fn(async (url: URL, init: RequestInit) => {
      expect(init.method || 'GET').toBe('GET');
      expect(init.cache).toBe('no-store');
      if (url.pathname.endsWith('/auth/capabilities')) return json({ inspectionCacheContext: 'alice:USER:session-1:policy-1' });
      const read = reads.mock.calls.length + 1;
      reads(url.toString());
      if (read === 3) return json({ error: { code: 'FORBIDDEN', summary: 'refresh rejected' } }, 403);
      return json({ items: [{ resourceId: `resource-${read}`, type: 'template', state: 'ready' }], total: 1 }, 200,
        { 'X-ATT-Inspection-Revision': `revision-${read}` });
    }));

    const first = await api.listResources('payments', { limit: 1, refresh: true });
    const sharedEpoch = inspectionCache.sharedEpoch;
    const second = await api.listResources('payments', { limit: 1, refresh: true });
    expect(first.items[0]?.resourceId).toBe('resource-1');
    expect(second.items[0]?.resourceId).toBe('resource-2');
    expect(reads).toHaveBeenCalledTimes(2);
    expect(inspectionCache.sharedEpoch).toBe(sharedEpoch);

    await expect(api.listResources('payments', { limit: 1, refresh: true })).rejects.toMatchObject({ status: 403 });
    expect(reads).toHaveBeenCalledTimes(3);
    expect(inspectionCache.sharedEpoch).toBe(sharedEpoch);
  });

  it('reuses pages, detail, safe source and ordinary configuration after a live context check', async () => {
    const reads = vi.fn();
    vi.stubGlobal('fetch', vi.fn(async (url: URL, init: RequestInit) => {
      expect(init.cache).toBe('no-store');
      if (url.pathname.endsWith('/auth/capabilities')) return json({ inspectionCacheContext: 'alice:USER:policy-1' });
      reads(url.toString()); return json({ items: [], total: 0, resource: { resourceId: 'x' }, available: true });
    }));
    const identity = { packageId: 'p', type: 'template' as const, resourceId: 'x' };
    const queries = [() => api.listResources('p', { type: 'all', limit: 50 }), () => api.getResource(identity),
      () => api.getSafeSource(identity), () => api.getDeclaredConfiguration('p'),
      () => api.getEffectiveConfiguration('p', { environment: 'SIT', section: 'tools', offset: 0, limit: 50 })];
    for (const query of queries) { await query(); await query(); }
    expect(reads).toHaveBeenCalledTimes(5);
  });

  it('separates changed identity, role, session and policy contexts and excludes privileged projections', async () => {
    let context = 'alice:ADMIN:session-1:policy-1'; const reads = vi.fn();
    vi.stubGlobal('fetch', vi.fn(async (url: URL) => {
      if (url.pathname.endsWith('/auth/capabilities')) return json({ inspectionCacheContext: context });
      reads(); return json({ state: 'ready', items: [] });
    }));
    for (const changed of ['alice:ADMIN:session-1:policy-1', 'alice:USER:session-1:policy-1', 'bob:USER:session-2:policy-1', 'bob:USER:session-2:policy-2']) {
      context = changed; await api.listResources('p', { type: 'all' }); await api.listResources('p', { type: 'all' });
    }
    expect(reads).toHaveBeenCalledTimes(4);
    const admin = { environment: 'SIT', includeAllFields: true };
    await api.getEffectiveConfiguration('p', admin); await api.getEffectiveConfiguration('p', admin);
    expect(reads).toHaveBeenCalledTimes(6);
  });

  it('uses separate environment, query, sort, cursor and source-reference keys', async () => {
    const reads = vi.fn();
    vi.stubGlobal('fetch', vi.fn(async (url: URL) => {
      if (url.pathname.endsWith('/auth/capabilities')) return json({ inspectionCacheContext: 'context' });
      reads(); return json({ state: 'ready', items: [] });
    }));
    for (const environment of ['SIT', 'UAT']) await api.getEffectiveConfiguration('p', { environment });
    for (const query of [{ type: 'all' as const }, { type: 'all' as const, query: 'x' }, { type: 'all' as const, sort: 'state' as const }, { type: 'all' as const, cursor: 'next' }]) await api.listResources('p', query);
    const identity = { packageId: 'p', type: 'template' as const, resourceId: 'x' };
    await api.getResourceSourceFile(identity, 'ref-1'); await api.getResourceSourceFile(identity, 'ref-2');
    expect(reads).toHaveBeenCalledTimes(8);
  });

  it('does not reuse an older permission probe after suspension or session invalidation', async () => {
    let finishOld!: (value: Response) => void;
    let checks = 0;
    vi.stubGlobal('fetch', vi.fn(async (url: URL) => {
      if (url.pathname.endsWith('/auth/capabilities')) {
        if (++checks === 1) return new Promise<Response>(resolve => { finishOld = resolve; });
        return json({ inspectionCacheContext: 'current account' });
      }
      return json({ items: [], total: 0 });
    }));
    const old = api.listResources('p', { type: 'all' });
    const rejected = expect(old).rejects.toMatchObject({ name: 'AbortError' });
    await Promise.resolve(); inspectionCache.clear(true);
    expect(await api.listResources('p', { type: 'all' })).toEqual({ items: [], total: 0 });
    finishOld(json({ inspectionCacheContext: 'prior account' }));
    await rejected;
    expect(checks).toBe(2);
  });

  it('preserves a source 401 so the active reader can show the expired-session message', async () => {
    const identity = { packageId: 'p', type: 'template' as const, resourceId: 'x' };
    const sourceRead = vi.fn(async () => json({ error: { code: 'UNAUTHORIZED', summary: 'sensitive server detail' } }, 401));
    vi.stubGlobal('fetch', vi.fn(async (url: URL) => {
      if (url.pathname.endsWith('/auth/capabilities')) return json({ inspectionCacheContext: 'alice:USER:policy-1' });
      return sourceRead();
    }));

    await expect(api.getSafeSource(identity)).rejects.toMatchObject({ status: 401 });
    expect(sourceRead).toHaveBeenCalledTimes(1);
  });

  it('falls back to uncached transport with older Servers and keeps auth/session responses uncached', async () => {
    const fetcher = vi.fn(async () => json({ items: [], configurationAdmin: false })); vi.stubGlobal('fetch', fetcher);
    await api.listResources('p', { type: 'all' }); await api.listResources('p', { type: 'all' });
    expect(fetcher).toHaveBeenCalledTimes(4);
    await api.getCurrentUser(); await api.getCurrentUser(); expect(fetcher).toHaveBeenCalledTimes(6);
  });
});
