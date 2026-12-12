# Phase 3C managed Worker source handoff

Status: review proposal for #451. The current code refuses to produce a managed-direct Worker command plan on every platform and keeps the existing v1/v2 archive boundary unchanged. It adds no managed Worker resolver, Job admission, dispatch, or production OS-isolation path.

## One source identity

For managed-source authority, the #449 logical `sourceDigest` is the sole selected-closure digest. It covers the approved logical namespace, selected bytes, and mode contract. The associated #449 validated execution identity binds that digest to the Package/Config context, Environment, definition, and runtime/schema identity. #451 must not add a second managed-tree checksum or approval fingerprint. The archive checksum remains part of the existing v1/v2 archive transport only.

The current #484 promotion manifest carries the same #449 `sourceDigest`. Its current captured-source verifier also checks approval expiry. Before #451 can resolve already-owned work, #484 needs to separate admission freshness from captured-source integrity: expiry, authorization, registry, Environment, definition, and admission intent are checked before durable ownership; after `OWNED`, a queued or running Job must be able to verify the captured namespace, bytes, and modes against the same `sourceDigest` without rejecting solely because the admission approval later expired. Do not read mutable live sources as a fallback.

The current #480 `JobSourceSnapshotOwnership.Binding` binds `jobId`, opaque handle, and that same `sourceDigest`. Its review identifies the missing exact persisted execution definition and admission-intent binding for idempotent recovery. #451 must consume that finalized #480 binding once it includes the exact definition/intent; it must not invent a second digest or fingerprint.

## Existing Worker boundary

The current `att-worker/v2` path is archive-backed. `WorkerSourceSnapshot.stage(WorkerRequest)` requires an archive, its digest, a materialized tree, and a logical Config path. Tree-only or mixed authority fields must continue to fail closed before any live Package/Config fallback. Legacy v1/v2 archive behavior remains unchanged.

A future typed managed authority is conceptually:

```text
ManagedWorkerSourceHandoff {
  jobId
  opaqueManagedHandle
  sourceDigest
}
```

The #480 owner record is authoritative for the Job/handle/`sourceDigest` binding. The trusted resolver must also load and verify the exact approved execution definition and admission intent from the persisted Job record; those values are not caller-supplied roots or another digest. A resolver returns canonical Package and Config roots only from a durable `OWNED` record. The Worker reuses the canonical #449/#484 selected-closure verifier for namespace, bytes, and modes. The verifier used after ownership must not apply the admission expiry check.

## Isolation gate and platform limits

`SourceSnapshotIsolation.managedCommandPlan(workerCommand, managedSourceDirectory, outputDirectory)` is package-private, has no production caller, and returns no command on any platform.

- Managed-direct planning fails closed on macOS and Linux. The previous Linux candidate mounted the host filesystem read-only, which did not hide other Jobs or metadata, and accepted a writable output path without proving Job ownership. The helper now emits no launch arguments until a trusted resolver can prove the exact owned handle, full managed-store visibility boundary, and per-Job output scope.
- Unsupported platforms, incomplete Package/Config root layouts, and output paths overlapping the selected managed tree also fail closed.

Focused policy tests use disposable directories to verify Linux and macOS direct plans are refused, plus unsupported-platform and malformed-root rejection. They do not start a Worker or sandbox, or prove ancestor, metadata, cross-Job, alias, output, or descendant isolation. Actual platform enforcement and representative queued/long-running RUN/DEBUG/LOAD acceptance remain #474 integration gates.

## Integration gates

1. #480 must persist the exact approved execution definition and admission intent with the Job/handle/`sourceDigest` binding, and confirm durable ownership before queue exposure.
2. #484 must expose an integrity verifier independent of admission expiry while preserving the existing admission-expiry check before ownership.
3. #451 must resolve only durable `OWNED` sources, verify the shared logical `sourceDigest`, derive roots from trusted storage, and leave v1/v2 archive handling and fail-closed downgrade checks intact.
4. #474 must prove the real OS boundary, allowed per-Job outputs, parent/store metadata protection, descendant quiescence, and cleanup behavior. Managed-direct mode remains unavailable on both macOS and Linux until those boundaries are established.
5. Connect every local RUN/DEBUG/LOAD dispatch path only after those contracts exist. No public endpoint, feature switch, new digest/manifest, live-source fallback, Job creation from this helper, or production dispatch is part of this checkpoint.

The earlier hosted `ServerJobStorageTest.failedOptionalLoadReportRetriesDoNotFenceAgeManualOrStorageRetention` failure is still unclassified against a baseline and is not waived.