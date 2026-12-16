# Issue #512 Phase 0 contract and baseline

This document records the current implementation and synthetic baseline for [issue #512](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/512). It is a Phase 0 review artifact. It does not implement the new execution path or retire stored data.

## Baseline and ownership

| Item | Verified value |
| --- | --- |
| Integration branch | `feature-4.7.0-source-simplification` |
| Exact base and current source baseline | `db3a5aac15af1ca1d6a417bcae35c1c0d9c6e52e` |
| Release branch | `4.7.0` at the same SHA |
| PR #500 | Squash-merged into `4.7.0`; this baseline contains the trusted Worker decision from #498 |
| Deployed commit | Not available from the issue evidence or this local environment; no deployment was inspected |
| Test platform | macOS 26.1 as reported by Java, arm64, OpenJDK 26.0.1, 8 processors |

The Phase 0 evidence was gathered on the single integration checkout. No deployed/runtime Package, Config, Job, Schedule, database, or SUT data was opened or changed. Synthetic benchmark data lives in test temporary directories; generated JSON under `target/` is ignored by Git.

### In-flight GitHub work checked

| PR | Current state | Phase 0 handling |
| --- | --- | --- |
| [#500](https://github.com/jxb8901/temp-driven-api-testing-tool/pull/500) | Merged into `4.7.0`; the selected base is the resulting SHA above. | Already reconciled. Do not duplicate its #498 trusted-Worker change. |
| [#497](https://github.com/jxb8901/temp-driven-api-testing-tool/pull/497) | Open draft; base `4.7.0` at `464204d47e280f434631ac957623be65e0f25e19`, head `134626e985eb7d1770e40d46c7e187512d7d36e6`. | Earlier Phase 5 draft, not based on the current base. Do not reuse or merge mechanically. |
| [#460](https://github.com/jxb8901/temp-driven-api-testing-tool/pull/460), [#461](https://github.com/jxb8901/temp-driven-api-testing-tool/pull/461) | Open drafts on an older chained branch sequence. | Not a base for the #512 integration branch. Preserve their history and review separately; do not cherry-pick without a later compatibility review. |

The remote did not contain a branch named `feature-4.7.0-source-simplification` when checked. This #512 work did not create, push, change, or use a Track A branch or PR as a base.

Track B owns #512 architecture work. A separate Codex session is handling #513 Track A, which has priority. The defect matrix below records evidence and gaps; #512 does not implement or duplicate Track A fixes. If the new architecture later removes a path, carry over its regression tests and evidence before deleting that path.

Review this Phase 0 artifact in the single draft integration PR for #512, with `4.7.0` as base. The issue remains the scope and acceptance source. Phase 1 waits for review of this contract and its fixtures.

## Eight approved decisions

1. **Ownership:** a Job ID and the existing Job lifecycle own each new source tree. New Jobs do not receive independent Source IDs, lease or reference-count graphs, promotion stores, or general source garbage collection.
2. **Capture:** capture the complete policy-approved Package inventory and effective authorized Config inputs once into a disk-backed Job tree before accepting or queueing the Job. The Worker reads that tree directly. New execution does not depend on ZIP/extract/materialize chains, persistent revisions, active pointers, or persisted compiled plans as authority.
3. **Identity:** use one path-independent canonical digest for logical paths, contents, and execution-relevant metadata, including executable bits. Bind approval separately to target/definition, inputs, environment/config, authorization, registration/runtime identity, and expiry. Explorer and Validate read registered live roots; admission checks freshness and captures the approved source without mixing versions. Document external atomic-publish requirements. Any cache is optional, in-memory, correctness-preserving, and justified by profiling.
4. **Workspace:** keep immutable source separate from a writable workspace and separate output/logs. Preserve relative reads, generated-file read-after-write, supported File expressions, script/CWD behavior, and compatible workflows. Use explicit resolution rules, not a generic overlay or virtual filesystem. Document incompatible cases before cutover.
5. **Security:** follow #498 trusted execution. Use least-privilege service-account permissions and retain authorization, registered roots, containment, secret handling, accepted identity, and required integrity checks. Do not add or claim an OS sandbox. Trusted code can access files the operating system permits. Preserve real and transient mutation detection where supported; separate source-change diagnostics from runtime output; never fall back silently to mutable live source.
6. **Worker:** do not refactor the Worker pool as part of this work. Give RUN/CASE/FLOW/TOOL/DEBUG/LOAD and schedule/replay one request, identity, and source-root contract. A cold Worker is acceptable when a prewarmed Worker cannot preserve context.
7. **Legacy:** retain bounded, read-only adapters for supported old records. Preserve active accepted Jobs, reports, retention, and authorized legacy replay/schedule behavior. New paths do not write the old format. New completed Jobs and idle schedules retain metadata/digests, not source copies. Do not migrate destructively or delete data manually.
8. **Development:** use this one branch from exact `4.7.0`, reconcile #500 and other in-flight work, and submit one integrated architecture PR with sequential phase review. Track A may progress independently. Phase 5 performance/final acceptance follows the stabilized candidate. Do not release, merge to `master`, tag, or deploy from this work without owner approval.

## Current source and execution paths

| Area | Current 4.7.0 behavior at the baseline | Phase 0 implication |
| --- | --- | --- |
| Startup | [`ServerRuntime`](../../att-server/src/main/java/att/server/ServerRuntime.java) constructs `SourceFileTransaction`, registers the central Config and Package roots in `SourceRevisionStore`, recovers transaction journals, checks legacy active revisions, opens `JobSourceClosureStore`, and attempts to open `ManagedSourcePromotionStore`. A managed-store failure is caught: legacy Jobs continue, while managed Jobs stay undispatched. `ConfigActivationCoordinator` and `SourcePublicationLifecycle` are also initialized. | Startup still has revision and managed-store dependencies. Map each caller before removal; keep publication, audit, and supported recovery consumers. Test #503 only with in-bounds synthetic roots until its current fixture is made sandbox-safe. |
| Explorer and Validate | `resolveLiveSourceContext` resolves the Package from `PackageRegistry` and the configured Global Config root/path. Live inspection and validation use that context. `LiveSourceIdentity` hashes the selected logical Package and Config paths, content, and POSIX mode; it excludes absolute roots. The execution fingerprint separately binds the definition, principal, environment, registration/runtime/schema identities, and expiry. | The live-root read path already exists. Its digest remains a selected-path closure, not the full policy-approved Package inventory required for new Jobs. Keep selected-target semantic validation; unrelated semantic errors must not block the target. |
| Admission | Ordinary RUN/DEBUG/LOAD still calls Package/Config revision pins, computes legacy revision identities, resolves a selected dependency closure and File-expression plans, and acquires a `JobSourceClosureStore` lease. It writes a ZIP plus manifest/plans and a materialized `{package,config}` tree. The separately managed path is gated to an explicitly allowlisted manual RUN of a validated Case; it stages/promotes a capture and records Job ownership before enqueue. | The managed Case route is a characterization seam, not the target architecture. General RUN, Flow, Tool, DEBUG, LOAD, schedule, and replay admissions have not converged on the #512 Job-owned full inventory. Do not generalize the current promotion/ownership graph. |
| Worker request | [`WorkerRequest`](../../att-server-api/src/main/java/att/server/api/WorkerRequest.java) and WorkerMain accept `att-worker/v1`, source-snapshot `att-worker/v2`, and managed-source `att-worker/v3`. The ordinary snapshot path carries archive identity and a server-materialized tree; WorkerMain verifies and uses the tree. The managed path resolves a durable handle and verifies its identity. Neither protocol creates an OS sandbox under #498. | Replace request fields and resolution together after a single contract is integrated. Keep fail-closed identity checks; do not add a mutable-source fallback. |
| Execution and workspace | The Worker receives a Package root, Config path, and Job `output` directory. Cold Workers start with the accepted Package root as their process working directory; Tool commands use an explicit command working directory. Current Jobs do not have the target `workspace/` sibling. | Define the new writable workspace contract before implementation. Add tests for relative reads, generated-file read-after-write, File expressions, CWD, and output separation. The current benchmarks do not exercise these semantics. |
| Schedule and replay | `LoadSchedule` persists `sourceLeaseId`, provenance, and source policy/version data. Normal schedule occurrences retain the Schedule owner as a Job owner; revalidated occurrences can acquire a temporary occurrence owner. Replay has strict/current source policy checks and confirmed replay returns through `submit`. | Preserve active and authorized legacy schedules/replays through bounded readers. New idle schedules should retain identity metadata/digests, not a source copy. Replay must verify the original identity or require explicit approval of latest source. |
| Cleanup and recovery | Startup reconciles managed ownership, then interrupts stale Workers without rerunning them. Job output/artifacts and terminal source cleanup are separately tracked. Managed cleanup is retried periodically and uncertain/conflicting candidates are retained. Legacy closure leases and revisions have their own retention/history accounting. | A Job source can be deleted only after terminal state, confirmed Worker/descendant exit, artifact finalization, and durable ownership/release evidence. Keep output, reports, provenance, and recovery receipts. Cleanup must remain bounded and idempotent. |
| Persistent consumers | H2 stores Jobs, versioned execution specs, Schedule JSON, audit/publication history, and minimal managed ownership metadata in existing Job metadata. `JobSourceClosureStore` and revision/managed stores are filesystem-backed. Historical consumers include active/queued Jobs, retained reports, authorized reruns/replays, schedules, source publication/rollback, and startup recovery. | No destructive migration or schema drop is part of Phase 0. Inventory actual old records in a populated 4.6.2 data directory during later migration acceptance. |

### Digest and capture boundary

The current [`LiveSourceIdentity`](../../att-server/src/main/java/att/server/LiveSourceIdentity.java) digest uses selected logical paths. It includes the configured logical Config path and file mode/content, with 20,000 selected-file, 64 MiB per-file, and 512 MiB total limits. These are selected-closure limits, not an approved maximum for a full Package inventory.

[`ManagedSourceDigest`](../../att-engine/src/main/java/att/exec/ManagedSourceDigest.java) can verify every file in an already-staged tree, including its logical name, content, size, and POSIX mode. The current allowlisted Case flow stages only the validated selection. Therefore this verifier does not make current admission a full-inventory capture.

Before implementation, define the full-inventory policy for excluded runtime/output/legacy/unauthorized content, count/size/depth limits, unsafe aliases and symlinks, and executable metadata. Capture must reject a source change between approval and publication. A digest is not authorization: preserve the separate approval binding and re-check the current registration/runtime context.

### Removal candidates and gates

These are candidates to remove from the **new execution path** only after their consumers migrate and compatibility tests pass. They are not deletion instructions.

| Candidate | Current consumers or constraints | Removal gate |
| --- | --- | --- |
| `SourceRevisionStore` and Package/Config revision pins, active pointers, execution copies | Startup registration; ordinary admission; source identity checks; Config activation; publication/rollback/audit and history retention. | Route all new admission and live inspection correctly first. Preserve shared publication and explicitly supported legacy lookup/recovery; coordinate shared authoring code with #485. |
| `SourceFileTransaction` journals and publication lifecycle | Package/Config publication, activation rollback, audit replay, and startup recovery can use these beyond Job execution. | Enumerate every publication/restore/recovery caller. Do not retire shared transaction handling as an execution-only cleanup. |
| `JobSourceClosureStore` ZIP, lease, materialized-tree, and compiled File-plan pipeline | Ordinary Job dispatch, schedule owner reuse, replay, and old accepted records read the snapshot and lease metadata. | Move each supported new mode to one Job-owned tree; identify exact legacy records and read-only adapter behavior; verify no new ZIP/lease/materialization writes. |
| `ManagedSourcePromotionStore`, ownership handoff/dispatch graph | Current allowlisted Case path, startup reconciliation, ownership proof, dispatch fencing, and periodic cleanup. | Replace with Job-owned directory + existing Job lifecycle. Do not preserve a second promotion/ownership subsystem for new Jobs. Keep receipts needed to recover old managed Jobs until their safe terminal cleanup. |
| Persisted compiled File plans and duplicate source protocols | Snapshot manifests and Worker requests can carry plan metadata and multiple source protocol envelopes. | Prove new execution rebuilds or resolves only required approved metadata without persisted plans as authority. Preserve old protocol readers only for identified supported records. |
| Source-history cleanup writers or filesystem bytes | Revision history, Job/Schedule owners, publication history, active Jobs, and authorized legacy replay can still reference them. | Retire writers only after no new path depends on them. Data retirement requires separate backup, upgrade/rollback, divergence, and operator-safe migration evidence. |

Keep report/artifact archives, testcase snapshots, telemetry, durable Job events, and required legacy recovery data. Do not delete files because their names contain “source”, “archive”, or “snapshot”.

## Synthetic defect and acceptance matrix

“Deployed reproduction” refers to the report attached to an issue. “Local evidence” is what was verified on this Mac at the baseline. These are separate claims.

| Issue | Local Phase 0 evidence | Still unverified |
| --- | --- | --- |
| [#501](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/501) LOAD readiness | Current `LoadCatalogPage` renders two scenario buttons labelled Validate: one calls `onOpenValidation`, the other calls `validateItem`; only the latter updates the card’s validation/readiness state. Existing frontend tests pass, but do not assert one action or readiness from the first action. | Re-run the reported package/environment acceptance and verify no Job or SUT traffic from validation. The separate #513 session owns this Track A fix. |
| [#502](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/502) RUN Flow readiness latency | Added an opt-in synthetic `createRunDraft` baseline. One small one-file Flow: first call 751 ms; 10 warm runs P50 125 ms / P95 153 ms. One Flow plus 100 unrelated templates (101 files, 14,259 bytes): first call 1,912 ms; 10 warm runs P50 1,741 ms / P95 1,807 ms. This is server method timing, not a measured root cause. | Browser rendering, HTTP/Tomcat overhead, queue phases, exact deployed package/hardware, and the reported deployment timing remain unavailable. The harness does not time Job execution. |
| [#503](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/503) managed-store startup permissions | Static code confirms managed-store initialization failure is caught and managed Jobs remain undispatched. The recovery test fixture attempted writes under a sibling path outside the writable workspace and failed with `Operation not permitted`; the run was stopped. No product behavior conclusion is drawn from that attempt. | Safe startup/restart matrix, synthetic 4.6.2-shaped directory, active legacy Jobs, populated data, and actual deployment logs/commit. |
| [#504](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/504) accepted provenance mismatch | The current ordinary Job path still uses selected closure capture and conditionally persists accepted live provenance. `LiveSourceReplayProvenanceTest` passes its synthetic case. | Exact warning predicate, accepted RUN/Rerun behavior, fallback behavior, and deployed SHA. Do not suppress the consistency check. |
| [#505](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/505) executable mode and revision dependency | Synthetic identity/staging tests cover content/mode changes, relocation, and permission preservation. The isolated `LiveSourceIdentityTest`, `LiveSourceStagingTest`, and `SourceFileTransactionTest` suites pass. | Linux/XFS under the actual non-root service account, full Explorer/Validate after chmod without restart, and the exact deployed call chain. |
| [#506](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/506) Explorer cold cache | Corrected the synthetic benchmark fixture to use a Package-local Tool descriptor instead of obsolete global Tool config. On 5 workbooks × 300 cases, 200 templates, 3 packages, one Inspector: first Case page after startup 1,449 ms; repeat same-package request 68 ms. Five measured warm Case first pages: P50 38 ms / P95 40 ms. | The reported 45 s deployment cold visits, exact package sizes, browser/Tomcat timing, concurrent real traffic, and same-hardware 4.2.9 comparison. These synthetic results do not explain or refute the deployment report. |
| [#507](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/507) Flow Tool resolution | Code inventory confirms ordinary Flow RUN still goes through revision/selected-closure capture and Worker configuration resolution. No issue-specific package/SUT reproducer was available. | Same package-local Tool through standalone and Flow RUN with controlled DB/MQ/HTTP/Shell fixtures, then schedule/replay/upgrade cases. Root cause remains unknown. |
| [#508](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/508) passing Case then Job integrity error | The Worker verifies the accepted snapshot before result publication and maps detected mutation to `WORKER_SOURCE_SNAPSHOT_CHANGED`. The broader Worker test run had one separate termination failure described below; it does not reproduce #508. | Exact changed path, mutation origin/timing, and distinction between transient source mutation and legitimate runtime output under the reported WAR. |
| [#509](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/509) omitted Tool script | Current ordinary admission builds and materializes selected paths, so the approved full Package inventory is not yet the new-Job contract. Store/staging suites pass synthetic identity checks. | Exact missing-script stage and packaged-WAR reproduction. Do not infer the omission root cause from the architecture gap alone. |

The synthetic RUN harness excludes HTTP, browser rendering, and Job execution. The Explorer harness calls `ServerRuntime.inspectResource` through its bounded persistent Inspector and excludes HTTP/Tomcat. Neither harness is comparable to the manually reported deployment until the same package, hardware, and request path are measured.

## Test and measurement evidence

The following focused suites passed on the baseline:

```text
LiveSourceIdentityTest                    8 passed
LiveSourceStagingTest                    24 passed
LiveSourceReplayProvenanceTest            1 passed
JobSourceClosureStoreTest                15 passed
SourceFileTransactionTest                18 passed
Total                                    66 passed
```

The frontend checks passed: `LoadCatalogPage.test.tsx` and `RunPage.test.tsx`, 43 tests total. Maven’s frontend production build and TypeScript check also completed successfully during the focused server runs.

The broad Worker-focused run executed 20 `WorkerMainTest` tests and failed one: `terminatingWorkerStopsAnActiveCommandBackedTool` observed an ATT-started Tool command completing after its Worker was terminated. This is a real local baseline failure at the unchanged source SHA; it is separate from #512 and was not modified here.

The startup-recovery suite could not be completed in this filesystem sandbox: its fixture attempts to create a sibling source-store directory outside the repository’s writable root. Its errors are environment/path failures, not evidence that startup recovery passed or failed. The pre-existing sibling directory was not modified or removed.

The opt-in benchmarks write detailed reports to ignored build output paths:

- `target/issue-176-resource-discovery-large.json`
- `att-server/target/issue-512-run-draft-baseline.json`

The JSON files record the fixture, platform, run count, samples, and scope. The report values above are copied into this document so the PR review does not depend on ignored files.

Rerun both synthetic benchmarks with the following command. Replace `BASE_SHA` with the exact reviewed source baseline.

```sh
mvn -B -ntp -pl att-server -am \
  -Dtest=PackageResourceInspectionPerformanceBenchmark,Issue512Phase0RunDraftBaselineBenchmark \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Datt.skipFrontendUnitTests=true \
  -Datt.server.inspection.benchmark.runs=5 \
  -Datt.server.inspection.benchmark.warmups=1 \
  -Datt.server.inspection.benchmark.concurrentRuns=10 \
  -Datt.server.inspection.benchmark.concurrentWarmups=2 \
  -Datt.server.inspection.benchmark.revision=BASE_SHA \
  -Datt.server.benchmark.runDraft=true \
  -Datt.server.benchmark.runDraft.runs=10 \
  -Datt.server.benchmark.runDraft.warmups=2 \
  -Datt.server.benchmark.runDraft.largeTemplates=100 \
  -Datt.server.benchmark.runDraft.revision=BASE_SHA \
  test
```

## 4.2.9 comparison and unavailable checks

The static comparison point is commit `63a39563b9286854bb55dd025962ea7235a69f14`, an ancestor of the 4.7.0 base. Its tree contains resource/performance benchmark tests, but not the current `SourceRevisionStore`, `JobSourceClosureStore`, or `ManagedSourcePromotionStore` classes. The benchmark source has changed, so this is not a measured 4.2.9 performance comparison. No 4.2.9 tag/release was verified, and no second checkout was created to run it.

Phase 0 cannot verify the exact deployed commit, a populated 4.6.2 migration, Linux packaged-WAR behavior, real external database/message-queue/SUT behavior, 24-hour LOAD soak, or the manual #501/#504/#505/#507/#508/#509 repros. These remain gates for the matching later phase and owner acceptance; synthetic results do not substitute for them.

## Phase 0 exit review

- The integration and deployed baselines are distinguished; the deployed SHA remains unknown.
- The #500 merge and current live, admission, Worker, schedule/replay, cleanup/recovery, and old-format consumers are mapped.
- The target’s eight architecture decisions are recorded; current selected-closure semantics and the target full-inventory contract are distinguished.
- Removal candidates have explicit consumer and compatibility gates; no data deletion or production behavior change was made.
- Synthetic functional/performance evidence and the exact unavailable checks are recorded per issue.
- Phase 1 remains blocked on review of this contract and test fixtures. Track A #513 remains independent and is being handled in its separate, higher-priority session.
