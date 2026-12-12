# Phase 3 managed-source promotion boundary

This is the selected contract for the uncalled #473 promotion slice. Captured Package and
Global Config trees stay in one private directory and are promoted by one same-filesystem
`ATOMIC_MOVE`. There is no ZIP round trip, second source copy, Worker integration, JobStore
write, queue operation, public route, or production wiring in this slice.

The promotion manifest is versioned, private, and named by an opaque managed handle. It binds
that handle to the exact Job ID and #449 `sourceDigest`, plus the approved logical namespace
and context needed for later reconciliation. `sourceDigest` remains the only source-content
digest; manifest schema version is format metadata. The states are:

| State | Meaning |
| --- | --- |
| `PREPARING` | Durable intent recorded before rename; rename or final metadata write may be unknown. |
| `PENDING_DB` | Tree rename and metadata are durable; this alone does not authorize dispatch. |
| `OWNED` | Future coordinator has confirmed the exact Job ID/handle/digest binding in H2 and acknowledged it in the store. |
| `QUARANTINED` | Commit, identity, or recovery outcome is ambiguous; retain for reconciliation. |

The later #450 coordinator must use one lock order: the store's canonical-root JVM mutex, the
store's OS file lock, then the synchronized JobStore/H2 transaction. While holding the store
lock, it records `PREPARING`, commits the exact Job ID/handle/digest binding in H2, then records
and fsyncs `OWNED`. It releases both locks before queueing. All call sites must respect this
order; code holding a JobStore monitor or H2 transaction must never call into the source store.
The in-process mutex prevents same-JVM overlapping file-lock errors. The OS lock serializes
processes. Neither lock supplies crash durability: file and directory `force(true)`, atomic
rename, and H2 transaction commit are separate durability events.

Recovery must reconcile the manifest and H2 row without executing work. An exact Job ID,
handle, and digest match can complete `PENDING_DB` to `OWNED`. A contradictory binding is
`QUARANTINED`. An unavailable H2 lookup, `PREPARING`, or unknown commit is retained and
quarantined; missing or ambiguous evidence never triggers deletion, automatic retry, queueing,
or rerun. A crash after `OWNED` but before queue submission is also not an automatic rerun.
Cleanup of rejected candidates requires a later explicit policy with proof that H2 ownership
was not committed; this component has no deletion API for finalized trees.

A crash at `PREPARING` may leave either the staging name or the managed name. The manifest
does not persist absolute staging paths; restart recovery therefore retains any unreferenced
staging tree and never guesses which capture it belongs to. A later explicit reconciler can
quarantine the manifest, but cleanup still needs a separately approved policy.

`listManifests()` returns validated snapshots alongside per-entry issue codes. An unreadable,
malformed, unsafe, or invalidly named entry is reported without hiding other valid manifests;
its bytes and any managed tree are left untouched. An issue is not equivalent to an absent
candidate and cannot authorize admission. Failure to enumerate the metadata directory itself
still fails the operation. This is only a safe enumeration primitive: it does not reconcile H2,
quarantine entries, remove temporary metadata, or run a production recovery loop.

Worker source roots must be resolved server-side only after checking the durable H2 binding,
`OWNED` manifest state, handle, Job ID, digest, exact logical namespace, and captured-tree
content/mode against the approved identity. No API in this slice returns a managed filesystem
path. The staged candidate can be discarded by its caller only before rename; after rename,
all failures retain the final tree and write `QUARANTINED` where possible.

Focused tests here cover successful atomic promotion to `PENDING_DB`, restart metadata reading,
quarantine retention, per-entry corrupt-manifest reporting without hiding healthy entries or
changing suspect data, expiry after rename, and rejecting candidates outside the private
staging root. They do not prove H2 crash recovery, OS lock behavior across processes, queue
behavior, Worker root resolution, or filesystem guarantees on every supported deployment filesystem.
