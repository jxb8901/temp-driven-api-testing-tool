# Phase 3 managed-source promotion boundary

This is the selected contract for the uncalled #473 promotion and ownership-acknowledgement
slice. Captured Package and Global Config trees stay in one private directory and are promoted
by one same-filesystem `ATOMIC_MOVE`. There is no ZIP round trip, second source copy, Worker
root handoff, public route, or managed Job admission in this slice. Startup reconciliation and
the Worker-start fence are wired; they do not queue or rerun work.

The promotion manifest is versioned, private, and named by an opaque managed handle. Schema
`att-managed-source-promotion/v2` binds that handle to the exact Job ID and #449 `sourceDigest`,
plus the approved logical namespace, execution fingerprint, definition digest, and later the
admission-intent digest. `sourceDigest` remains the only source-content digest. Older v1
pending manifests can still be read; an `OWNED` manifest must carry the admission-intent
binding. The states are:

| State | Meaning |
| --- | --- |
| `PREPARING` | Durable intent recorded before rename; rename or final metadata write may be unknown. |
| `PENDING_DB` | Tree rename and metadata are durable; this alone does not authorize dispatch. |
| `OWNED` | The store confirmed the exact Job, handle, source digest, admission intent, execution fingerprint, and definition digest in H2 and then fsynced the matching manifest. |
| `QUARANTINED` | Commit, identity, or recovery outcome is ambiguous; retain for reconciliation. |

Admission freshness and later integrity are separate checks. `verifyCaptured` rejects an expired
approval and then checks the captured namespace, bytes, and modes. After durable ownership,
`verifyOwnedCapture` repeats only that integrity check. It requires an `OWNED` manifest, an exact
H2 `BOUND` readback, and a store-minted proof. It does not reapply the draft expiry and it does
not authorize dispatch. An accepted Job can therefore be verified after its validation approval
expires, while an expired unaccepted candidate cannot reach the H2 commit.

`acknowledgeOwnership` is the uncalled handoff. Under the store lock it:

1. Requires the pending manifest to match the validated approval.
2. Reads H2. Confirmed absence may proceed to first admission. An exact prior commit may be
   recovered without repeating admission, including after the approval has expired.
3. Before the first H2 commit, rechecks the current registry/runtime context, captured integrity,
   and approval freshness.
4. Accepts `BOUND` only when the H2 adapter rebuilds the proof from the persisted Job row. The
   proof must match the Job, handle, source digest, admission intent, execution fingerprint, and
   definition digest. The adapter recomputes the definition digest from the persisted execution
   spec and does not echo the caller's expected fingerprint.
5. Writes and reads back `OWNED` only after that proof. The acknowledgement grants no queue or
   Worker capability.

The H2 adapter uses the shared #450 admission-intent digest and `sourceSnapshotOwnership` v2
codec. Before the Job transaction it checks the Job package, principal, environment, Worker
command/environment, and the definition digest recomputed from the execution spec against the
approved identity. The admission-intent digest must be the digest of that normalized Job, not a
caller-chosen value. A mismatch returns conflict and writes no Job row, ownership metadata, or
replay intent. Public Job projections continue to omit the private binding. A missing Job row is
confirmed absence. A legacy row, malformed metadata, or failed read is unknown and leaves the
candidate `PENDING_DB`. A present row bound to a different handle, digest, intent, owner, or
approved definition is a conflict: the pending candidate is quarantined and retained. A commit
that succeeds before its acknowledgement is lost is recovered by the next exact readback; the
Job row is not inserted again. A scheduled retry normalizes the same schedule provenance before
the intent digest is compared.

The #450 coordinator uses `ManagedSourceOwnershipPort` as its source-store port. The port holds
the store lock, invokes the coordinator's H2 callback once, and writes `OWNED` only after that
callback returns the exact binding. A first admission still rechecks freshness before the
callback. Recovery of an already committed row reconfirms the same callback without a second
insert, including after the approval has expired. `readyForQueue` stays false while the manifest
is `PENDING_DB`, even if the Job row is already `QUEUED`. The coordinator result still grants no
dispatch permission. Code holding a JobStore monitor or H2 transaction must never call into the
source store.

The combined coordinator path builds a workbook Worker request from the approved Run
definition and rejects a Job whose semantic inputs are missing or additional. That check is not
full approved-request equivalence for resource RUN, DEBUG, native Case or Suite, or LOAD. Those
paths must use the server-validated draft request before managed admission can be enabled.
Command, principal, and the persisted environment must match that approval before the H2
callback writes a Job. The coordinator captures one normalized admission intent and the port
rejects a Job that changes after that capture. A rejected admission writes no Job or replay row.

`ServerRuntime` opens the managed-source store only when the filesystem supports private POSIX
modes and directory synchronization. If that capability is unavailable, Server startup and
legacy Jobs continue, the reason is logged, and any managed binding stays undispatched. Before
the existing restart interrupt, startup reconciliation reads each manifest and the matching H2
row. A retained, unknown, or failed entry is logged with its Job and handle even when the
manifest was already `OWNED`. Successful reconciliation is the only outcome omitted from that
log. The other entries continue.
The in-memory draft
is not required. An exact `PENDING_DB` row whose Job, handle, source digest, admission intent,
definition digest, and recomputed execution fingerprint match can become `OWNED` after
captured-tree integrity is checked. Expiry is not reapplied after the Job commit. A pending
candidate with no Job row stays `PENDING_DB`. A contradictory binding, or an `OWNED` manifest
whose Job row is confirmed absent, is `QUARANTINED`. An unavailable H2 lookup, `PREPARING`, or
unknown commit is retained. Reconciliation never deletes, queues, or reruns.

`ownershipRecorded` is a metadata and tree-integrity receipt. It is not Worker permission. The
Worker start path asks `JobSourceDispatchFence` before a queued Job can run. A legacy Job with
no managed binding keeps the existing source-lease check. A Job with a managed binding cannot
start a Worker until a trusted managed-root resolver exists. A missing or changed owned tree,
a mismatched definition, `PENDING_DB`, invalid metadata, or a failed read cannot be treated as
runnable. Restart still interrupts stale `QUEUED`, `PREPARING`, and `RUNNING` Jobs and does not
rerun them.

Cleanup of rejected candidates requires a later explicit policy with proof that H2 ownership
was not committed; this component has no deletion API for finalized trees. Production admission
still does not submit managed Jobs through this path. Worker root selection, aggregate
reservation, and process-fenced cleanup remain open.

A crash at `PREPARING` may leave either the staging name or the managed name. The manifest does
not persist absolute staging paths; restart recovery therefore retains any unreferenced staging
tree and never guesses which capture it belongs to.

`listManifests()` returns validated snapshots alongside per-entry issue codes. An unreadable,
malformed, unsafe, or invalidly named entry is reported without hiding other valid manifests;
its bytes and any managed tree are left untouched. An issue is not equivalent to an absent
candidate and cannot authorize admission.

Worker source roots must be resolved server-side only after checking the durable H2 binding,
`OWNED` manifest state, handle, Job ID, digest, exact logical namespace, and captured-tree
content/mode against the approved identity. No API in this slice returns a managed filesystem
path.

Focused tests cover atomic promotion, corrupt-manifest enumeration, expiry separation, real H2
commit/readback, lost acknowledgement recovery, startup reconstruction, the dispatch fence,
conflicting bindings, legacy Job rows, and registry change before first admission. They do not
prove Worker root resolution, cross-process lock behavior, aggregate storage reservation, or
managed Job admission through `ServerRuntime`.
