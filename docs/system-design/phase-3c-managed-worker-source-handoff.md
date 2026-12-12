# Phase 3C managed Worker source handoff

Status: review proposal for #451. This document defines the integration seam only; no Worker adapter, Job admission, storage resolver, dispatch path, or protocol change is implemented by this checkpoint.

## Why the current types cannot consume the staged tree

The #449 approval binds a logical selected-source digest and complete execution identity, including the registered Package and Config context, Environment, runtime/schema identity, expiry, and exact selected logical paths. Its public DTO intentionally omits some internal fields, so it cannot be treated as a Worker authorization token.

The current #473 draft PR #484 provides `JobSourceClosureStore.stageApprovedSourceForVerification(approval, context, stagingParent, clock)`. It returns a private `StagedSourceTrees` object with Package and Config roots and verifies the selected bytes and modes. The object is disposable and unowned: it has no Job binding, durable opaque handle, or Worker resolver.

The current #450 draft PR #480 provides a Server-package-private `JobSourceSnapshotOwnership.Binding(jobId, FinalizedManagedSource(handle, sha256))`. The handle is opaque, and the policy object deliberately has no path or filesystem resolver. Its storage and temporary H2 adapter are still being coordinated.

The current Worker `att-worker/v2` path is archive-backed. `WorkerSourceSnapshot.stage(WorkerRequest)` requires `sourceSnapshotArchivePath`, the archive SHA-256, the materialized directory, and a logical Config path. It verifies the archive against the tree and calls `SourceSnapshotIsolation.workerBoundaryDeclared()`. `SourceSnapshotIsolation.wrap` also requires that archive path when constructing the OS read-only boundary. A direct `packageRoot`/`config` path does not prove #449 identity, #450 ownership, or an OS-protected source tree; using those fields would fall through the existing legacy path. Recreating an archive would violate #451's no-duplicate-materialization goal.

For these reasons there is no standalone safe Worker adapter in the current types. The Worker must keep rejecting an incomplete tree-only `att-worker/v2` envelope and must not try `packageRoot` or the current live Package as fallback.

## Typed handoff proposal

The join point is the existing one-shot `att-worker/v2` request handling and `WorkerSourceSnapshot` opening path. Use one mutually exclusive source-authority value, not a second Worker protocol or a client-supplied root path. The proposed managed variant is conceptually:

```text
ManagedWorkerSourceHandoff {
  jobId
  opaqueManagedHandle
  managedTreeSha256
  approvedSourceDigest
  approvedIdentityFingerprint
}
```

`JobSourceSnapshotOwnership.Binding` remains the owner of the `jobId + opaqueManagedHandle + managedTreeSha256` association. The additional `approvedSourceDigest` and identity fingerprint bind that durable tree to the #449 approval. The Worker resolves the opaque handle only through a trusted resolver supplied by the #450 storage contract. The resolver returns an internal `ResolvedManagedSource` containing canonical Package/Config roots and the full internal approval identity; no request field carries those roots.

Before dispatch, the Worker adapter must:

1. Require the resolver to confirm the exact Job/handle/tree-digest binding and return the complete #449 identity. Missing, stale, conflicting, or unknown owner evidence fails closed.
2. Compare that identity to the existing Worker request's package, selected Environment, configuration identity, execution revision, and schema identity. Verify the selected closure's logical paths, bytes, and executable modes; reject unselected entries, links, unsupported nodes, or any mismatch.
3. Apply the existing OS-enforced read-only Worker/Tool descendant boundary to the resolved tree and keep its integrity watcher active through execution and descendant quiescence. Derive the internal `packageRoot` and Config path only from the resolver result.
4. Return lifecycle evidence to #450. Retain or quarantine the handle until the accepted Job is terminal and identity-aware Worker/Tool process evidence is quiescent; do not clean up on an unknown admission outcome.

The exact resolver API and storage transaction must be agreed with #450 before code is added. The implementation seam is `WorkerSourceSnapshot.stage(WorkerRequest)`: after that agreement, replace its archive-only decision with a single source-authority dispatch that preserves the existing archive variant for legacy v2 requests and adds the managed variant to the same request version. Add a direct-tree overload to `SourceSnapshotIsolation` only after proving that the existing boundary safely covers the resolved tree without an archive. Keep `att-worker/v1`, legacy archive execution, and external CLI/remote transports unchanged.

## Focused proof and limits

`WorkerManagedSourceHandoffGapTest.serverStagedManagedTreeCannotBeTreatedAsAnOwnedWorkerSnapshot` constructs an ordinary disposable staged Package/Config tree and supplies its paths with the current v2 fields but no archive. The Worker rejects the request as incomplete and leaves the fields unchanged; it does not promote the tree or fall back to the supplied paths. The adjacent tests retain the existing archive-backed requirements: partial envelopes fail, and complete archive envelopes fail before path reads when the OS isolation marker is absent.

These are defensive protocol-boundary tests only. They do not call Worker dispatch, create a real Job, access a live target, implement the resolver, or prove the proposed managed-source OS boundary. The next implementation gate is a shared #450 resolver/ownership contract that can consume #484's staged candidate and preserve the #449 identity through admission.
