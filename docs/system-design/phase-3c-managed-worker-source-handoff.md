# Phase 3C managed Worker source handoff

Historical checkpoint for #451, written before #498. #498 removes the OS-enforced source boundary and enables managed Workers to use the retained owned tree through resolved host paths. This page remains a record of the earlier ownership handoff review; its managed-direct unavailability and isolation-gate conclusions are superseded. See [source change contracts](source-change-contracts.md) for the current trusted-code execution model. Legacy v1/v2 archive handling is unchanged.

## One source identity

For managed-source authority, the #449 logical `sourceDigest` is the sole selected-closure digest. It covers the approved logical namespace, selected bytes, and mode contract. The associated #449 validated execution identity binds that digest to the Package/Config context, Environment, definition, and runtime/schema identity. #451 must not add a second managed-tree checksum or approval fingerprint. The archive checksum remains part of the existing v1/v2 archive transport only.

The merged #484 promotion manifest carries the same #449 `sourceDigest`. Admission freshness and later integrity are separate: `verifyCaptured` still rejects an expired approval, while `verifyOwnedCapture` checks the captured namespace, bytes, and modes after durable `OWNED` without reapplying that expiry. An accepted Job can therefore be verified after its validation approval expires. Do not read mutable live sources as a fallback.

H2 ownership still binds `jobId`, opaque handle, `sourceDigest`, and the normalized admission-intent digest. The trusted resolver consumes that exact binding plus the approved definition and execution fingerprint. It does not invent a second digest or accept caller-supplied roots.

## Existing Worker boundary

The current `att-worker/v2` path is archive-backed. `WorkerSourceSnapshot.stage(WorkerRequest)` requires an archive, its digest, a materialized tree, and a logical Config path. Tree-only or mixed authority fields must continue to fail closed before any live Package/Config fallback. Legacy v1/v2 archive behavior remains unchanged.

The typed managed authority is:

```text
ManagedWorkerSourceHandoff {
  jobId
  opaqueManagedHandle
  sourceDigest
}
```

`ManagedWorkerSourceResolver` is the Server-side resolver for that handoff. It:

1. Requires an `OWNED` manifest and an exact H2 `BOUND` readback.
2. Reuses `verifyOwnedCapture` for namespace, bytes, and modes.
3. Derives canonical Package and Config roots from the store-owned tree, not from request paths.
4. Rejects pending, quarantined, mismatched, or tampered captures.

`WorkerRequest.managedSourceHandle` and `managedSourceDigest` are internal fields. Public submit paths clear them. If a Worker request carries either field, `WorkerMain` fails closed with `WORKER_MANAGED_SOURCE_UNAVAILABLE` and does not fall back to live Package/Config roots or the archive reader. Shared local RUN/DEBUG/LOAD dispatch uses the same `ServerRuntime.execute` fence: a managed handoff ends the Job with `ATT-MANAGED-SOURCE-HANDOFF-UNAVAILABLE` until isolation is proven.

## Isolation gate and platform limits

`SourceSnapshotIsolation.managedCommandPlan(workerCommand, managedSourceDirectory, outputDirectory)` remains package-private and returns no command on any platform.

- Managed-direct planning fails closed on macOS and Linux until a proven OS boundary hides sibling Job/control metadata, constrains writable output, and contains descendants.
- The resolver additionally rejects a Worker output path that overlaps the managed-store root, including sibling Job or metadata locations inside that store.
- Unsupported platforms, incomplete Package/Config root layouts, and output paths overlapping the selected managed tree also fail closed.

Focused tests resolve disposable owned trees, reject pending or tampered captures, reject store-overlapping output, and keep Worker/Server fail-closed. They do not start a production Worker against a managed tree or prove ancestor, metadata, alias, output, or descendant isolation. Actual platform enforcement and representative queued/long-running RUN/DEBUG/LOAD acceptance remain #474 integration gates.

## Integration gates

1. #480 still owns production admission, queue exposure, and reservation/cleanup. The current ownership acknowledgement remains uncalled by `ServerRuntime`.
2. #484's post-ownership verifier is now consumed by the #451 resolver. Admission expiry remains a pre-ownership check.
3. #451 now resolves only durable `OWNED` sources and leaves v1/v2 archive handling intact, but it still does not launch a managed-direct Worker.
4. #474 must prove the real OS boundary, allowed per-Job outputs, parent/store metadata protection, descendant quiescence, and cleanup behavior. Managed-direct mode remains unavailable on both macOS and Linux until those boundaries are established.
5. Shared RUN/DEBUG/LOAD dispatch currently fails closed if a managed handoff is present. No public endpoint, feature switch, new digest/manifest, live-source fallback, or production managed dispatch is enabled.

The earlier hosted `ServerJobStorageTest.failedOptionalLoadReportRetriesDoNotFenceAgeManualOrStorageRetention` failure is still unclassified against a baseline and is not waived.
