import { afterEach, describe, expect, it, vi } from 'vitest';
import { inspectionCache } from './inspectionCache';
import { AcknowledgedInspectionRefresh } from './useInspectionRefresh';

const deferred = <T,>() => {
  let resolve!: (value: T) => void;
  let reject!: (error: unknown) => void;
  const promise = new Promise<T>((yes, no) => { resolve = yes; reject = no; });
  return { promise, resolve, reject };
};

describe('acknowledged inspection refresh', () => {
  let gate: AcknowledgedInspectionRefresh | undefined;
  afterEach(() => { gate?.dispose(); gate = undefined; });

  it('keeps subscribers untouched until the scoped Server refresh is acknowledged', async () => {
    gate = new AcknowledgedInspectionRefresh('explorer:payments:SIT');
    const pending = deferred<string>();
    const subscriber = vi.fn();
    const invalidate = vi.fn(() => inspectionCache.invalidatePackage('payments'));
    const unsubscribe = inspectionCache.subscribe(subscriber);

    const refresh = gate.run(() => pending.promise, invalidate);
    await Promise.resolve();
    expect(subscriber).not.toHaveBeenCalled();
    expect(invalidate).not.toHaveBeenCalled();

    pending.resolve('server-acknowledged');
    await expect(refresh).resolves.toEqual({ status: 'acknowledged', value: 'server-acknowledged' });
    expect(invalidate).toHaveBeenCalledTimes(1);
    expect(subscriber).toHaveBeenCalledTimes(1);
    unsubscribe();
  });

  it('does not invalidate on a failed refresh and supports a later retry', async () => {
    gate = new AcknowledgedInspectionRefresh('configuration:shared:SIT');
    const invalidate = vi.fn();
    const failure = new Error('server rejected the refresh');

    await expect(gate.run(async () => { throw failure; }, invalidate)).rejects.toBe(failure);
    expect(invalidate).not.toHaveBeenCalled();

    await expect(gate.run(async () => 'retry-succeeded', invalidate)).resolves.toEqual({
      status: 'acknowledged', value: 'retry-succeeded',
    });
    expect(invalidate).toHaveBeenCalledTimes(1);
  });

  it('aborts a pending refresh when its route, Package, or Environment scope changes', async () => {
    gate = new AcknowledgedInspectionRefresh('explorer:payments:SIT');
    const pending = deferred<string>();
    const invalidate = vi.fn();
    let signal: AbortSignal | undefined;

    const refresh = gate.run(current => { signal = current; return pending.promise; }, invalidate);
    await Promise.resolve();
    gate.updateScope('explorer:orders:UAT');
    expect(signal?.aborted).toBe(true);
    pending.resolve('late response');

    await expect(refresh).resolves.toEqual({ status: 'stale' });
    expect(invalidate).not.toHaveBeenCalled();
  });

  it('aborts a pending refresh when the authenticated session changes', async () => {
    gate = new AcknowledgedInspectionRefresh('configuration:shared:SIT');
    const pending = deferred<string>();
    const invalidate = vi.fn();
    let signal: AbortSignal | undefined;
    const refresh = gate.run(current => { signal = current; return pending.promise; }, invalidate);
    await Promise.resolve();

    inspectionCache.resetSession();
    expect(signal?.aborted).toBe(true);
    pending.resolve('late response');

    await expect(refresh).resolves.toEqual({ status: 'stale' });
    expect(invalidate).not.toHaveBeenCalled();
  });

  it('allows only the newest refresh in one scope to invalidate subscribers', async () => {
    gate = new AcknowledgedInspectionRefresh('explorer:payments:SIT');
    const first = deferred<string>();
    const second = deferred<string>();
    const invalidate = vi.fn();

    const earlier = gate.run(() => first.promise, invalidate);
    const later = gate.run(() => second.promise, invalidate);
    second.resolve('newer');
    await expect(later).resolves.toEqual({ status: 'acknowledged', value: 'newer' });
    first.resolve('older');
    await expect(earlier).resolves.toEqual({ status: 'stale' });
    expect(invalidate).toHaveBeenCalledTimes(1);
  });
});
