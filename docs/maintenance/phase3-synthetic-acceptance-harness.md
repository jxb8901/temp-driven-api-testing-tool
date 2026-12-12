# Phase 3 synthetic acceptance harness

Baseline: `4.7.0` at `93ce6aac95959b4f05c4742a551320da5b7d3379`.

The offline fixture in `tools/phase3_acceptance_harness.py` checks one narrow source-handoff property: a synthetic Job cannot be exposed to its queue until a durable owner receipt names a verified managed source tree, and the Worker-side fixture consumes that same tree and rejects later source-tree mutation. The companion unit tests cover the receipt ordering, exact-root identity, executable-bit changes, failure when the owner receipt is missing or points outside managed storage, a rejected enqueue that is not retried after restart, an ambiguous `ATTEMPTING` enqueue that remains `UNKNOWN` and is never retried, and recovery when an owned root is missing despite a newer live fixture.

The enqueue fixture is **single-caller only**. It does not synchronize concurrent callers or prove concurrency safety. If a prior attempt remains `ATTEMPTING`, the helper reports `UNKNOWN`, does not call the executor again, and leaves the durable record ambiguous. This fixture adds no recovery or JobStore behavior; authoritative admission and reconciliation belong in Java/H2 integration.

Run it with the standard library only:

```sh
python3 -B tools/phase3_acceptance_harness.py
python3 -B -m unittest discover -s tools -p 'test_phase3_acceptance_harness.py'
```

The report lists these six planned workflow cases:

| Case | Integration dependencies | Current integration status |
| --- | --- | --- |
| New local RUN | #473, #450, #451 | `PENDING_INTEGRATION` |
| New local DEBUG | #473, #450, #451 | `PENDING_INTEGRATION` |
| New local LOAD | #473, #450, #451 | `PENDING_INTEGRATION` |
| Quick LOAD | #473, #450, #451 | `PENDING_INTEGRATION` |
| Scheduled Run Now and occurrence | #473, #450, #451, #452 | `PENDING_INTEGRATION` |
| Strict Replay and explicitly latest rerun | #473, #450, #451, #452 | `PENDING_INTEGRATION` |

Each `PASS` in this report means only that the offline synthetic fixture exercised its local handoff assertions. It does not mark any Server, admission, schedule, replay, database, queue, or Worker integration check as passed. The harness imports no ATT production code and makes no network calls. Its fixture receipt demonstrates local write/rename ordering, not crash-safe production ownership or a platform isolation guarantee. Focused fault tests model a lost commit acknowledgement, a rejected executor enqueue whose durable terminal state is not retried after restart, an ambiguous `ATTEMPTING` outcome that remains unknown without retry, and recovery with a missing owned root while a newer live source remains present. They do not exercise H2, `ServerRuntime.submit`, the real executor, or Worker process recovery.

The fixture digest is **illustrative only**. It hashes fixture-relative file paths and bytes plus one boolean for executable status, while skipping directory and special-entry metadata. It is not equivalent to #449's canonical modes, namespace, or source-authority contract and must not be used as product identity; real acceptance must use the canonical #449 verifier and captured tree.

## Deterministic integration fault cases still required

- **Ambiguous database commit:** fault after the Job row commits but before the caller receives confirmation. Read the row and its source owner back before releasing anything; recover the same accepted source without creating a duplicate Job. If the outcome remains unknown, preserve ownership and report uncertainty.
- **Failed enqueue:** inject executor rejection after ownership and Job state are durable. Verify that no task runs, the acceptance response is not returned, and the Job row plus owner are reconciled before cleanup. Do not release the source while a queued task or accepted Job may still refer to it.
- **Recovery without source fallback:** restart with a queued Job whose owner record or verified root is missing/corrupt while the live Package has changed. Fail closed with a source-specific diagnostic, do not read the latest live or legacy-active source, and do not rerun the interrupted Job.

The local harness has synthetic fixture tests for all three states above. The corresponding production-boundary tests still remain pending integration and acceptance.

## Handoff contract to integrate

Before a newly accepted Job can be returned as accepted or exposed to a queue, the verified temporary source tree must have one durable owner associated with that Job. Ownership and Job admission must have a defined commit/recovery boundary: if the outcome is uncertain, recovery must preserve or reconcile the tree and must not silently delete it or accept an unowned Job. Rejected admission must leave no accepted Job and must clean only staging data whose ownership is known.

The queue-to-Worker handoff must identify that server-owned Job and its exact verified source tree. The Worker must resolve the handoff only through trusted ownership metadata, recheck the approved identity at the required boundary, and execute from that same tree. It must not accept a client-supplied filesystem path, substitute a mutable live or legacy-active source, silently fall back, or make a second source copy. Missing, corrupt, changed, or unsupported source/isolation conditions fail closed with a distinct diagnostic.

The source remains owned until the Worker and its descendants can no longer read it and required result/report finalization is complete. Enforced read-only/source-boundary isolation remains a Worker/platform responsibility; file permissions or this synthetic check do not prove that guarantee. The source tree's approved inputs must account for meaningful executable modes and selected Package/Config dependencies.

These are semantic requirements, not prescribed class, field, message, or interface names. #473 owns capture and admission, #450 owns lifecycle and recovery, #451 owns exact-root Worker consumption and isolation, and #452 owns schedule/replay policy. No production dispatch or live-approved execution is enabled by this harness. Real packaged-WAR and platform isolation acceptance remains part of #474 after those contracts are integrated.
