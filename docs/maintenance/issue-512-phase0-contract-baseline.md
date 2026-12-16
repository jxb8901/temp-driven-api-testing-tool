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

### Proposed full-inventory policy for review

This is a concrete Phase 1 entry proposal, not current behavior or an approved implementation detail. It applies to new Job snapshots only; historical source records keep their bounded read-only adapters. All inventory roots come from trusted registration and server configuration, never from a Package manifest or caller-supplied host path.

| Logical input | Proposed inventory | Exclusions and boundary |
| --- | --- | --- |
| Package | Every regular file under the registered canonical Package root, independent of filename extension, including optional `package.yaml`; current examples include `flows/`, migration `templates/flows/`, `testcase/`, `tools/`, `testdata/`, `sql/`, `schemas/`, and `load/sut-metrics/{sources,groups,profiles}/`. These are examples, not an allowlist. Include custom and currently unreferenced files so selected-dependency closure cannot omit an executable or later-used Package resource. | Exclude only exact ATT-owned runtime/output roots resolved from effective configuration and VCS administration directories (`.git/`, `.hg/`, `.svn/`). Do not skip a Package directory just because its name is `output`, `logs`, `target`, `build`, or `reports`; if the configured output root overlaps a declared source/resource root, reject and require the roots to be separated. Files outside this one registered Package root, including sibling Packages, are rejected. |
| Effective shared Config | A canonical effective projection at logical path `config/config.yaml`: schema-valid shared defaults plus only the selected effective Environment and its bindings. Add authorized Resource descriptors referenced by that projection and their supported transitive file references. Current descriptor categories include `config/environments/`, `config/tools/`, `config/toolgroups/`, `config/tool-groups/`, `config/dbhelpers/`, `config/mqhelpers/`, `config/httphelpers/`, and `config/sshhelpers/`. Resolve references only within the registered Config root or another already-authorized root; do not scan unrelated Config files as an implicit dependency closure. The Worker must receive this same logical Config input; tests must prove unselected profiles/resources are not available through fallback. | Exclude `att-server.yaml` deployment policy, authentication/authorization state, H2/Job/Schedule/audit stores, revision journals, caches, logs, reports, artifacts, workspaces, and unselected profiles/resources. A reference outside the authorized root or into an excluded runtime area fails admission; never fall back to a live host path. Keep credential references under the existing approved resolution mechanism. Any source file whose values are needed by execution must remain private to the Job tree and must not be copied into public Job metadata, logs, or reports. |
| Workspace and evidence | Create a separate writable workspace and output/log roots under the Job lifecycle. Reads follow the approved source/workspace rules in the issue contract; generated output is not part of the source digest. | Do not include generated workspace files, process artifacts, reports, durable Job events, or output in a later Package capture. Old revision ZIPs, closure leases, promotion records, and source-history data are compatibility/recovery state, not new Package inputs. |

Package Tool descriptors remain Package-owned; the `config/tools/` and Tool Group paths above are legacy read-only compatibility inputs only. New execution paths do not create new global Tool entries.

Reject symlinks, Windows reparse points/junctions, special files, absolute paths, `.`/`..` segments, root escapes, backslashes, control characters, drive/alternate-stream syntax, Windows-reserved names, and path collisions after Unicode NFC and case-insensitive normalization. Treat an unsupported or ambiguous entry as a whole-capture failure rather than silently omitting it. Inventory explicit directory entries, including empty directories, as logical type/path records; directory mode and owner are not source identity. Copy accepted regular files into private Job storage; do not preserve hard-link aliases. Canonical paths are root-relative, UTF-8, `/`-separated, sorted by logical namespace/path, and contain no host root. The digest binds entry type, logical path, bytes, and execution metadata; it is distinct from authorization, which remains bound to the target/definition, inputs, Environment/Config, principal, registered roots/runtime identity, and expiry. Recheck identity before and after capture and publish only a verified, complete tree.

Proposed starting limits are aligned to the current [`ManagedSourceDigest`](../../att-engine/src/main/java/att/exec/ManagedSourceDigest.java) verifier, not evidence that full-inventory admission already enforces them: at most 20,000 files across Package and Config, 40,002 directories including the two roots, 64 MiB per file, 512 MiB total source bytes, 63 relative path segments deep, 255 UTF-8 bytes per path segment, and 1,024 UTF-8 bytes per canonical path. Exceeding any limit rejects admission before durable Job acceptance; no truncation or partial snapshot is allowed. The current [`ManagedSourcePromotionStore`](../../att-server/src/main/java/att/server/ManagedSourcePromotionStore.java) also has a 32 GiB / 250,000-file aggregate ceiling. Proposal: keep that as a simple aggregate admission budget on nonterminal and uncertain Job trees, without retaining a separate source store/owner graph; reserve capacity before copying, require at least the incoming bytes plus 1 GiB free-space headroom on the target volume, and release the charge only after confirmed process/descendant exit and artifact finalization. The 1 GiB headroom and aggregate ceiling need deployment-volume review; no deployment disk was inspected.

Executable metadata needs a platform-neutral contract. Proposed digest field: `posix-execute-mask-v1` with owner/group/other execute bits in bits 0/1/2 (mask 0–7) when the source filesystem exposes POSIX permissions, and a distinct `unavailable` value otherwise; never coerce missing metadata to “not executable” or grant execute bits by extension. Preserve the exact POSIX execute mask when staging on POSIX, and let the configured service account and normal OS permissions determine launchability. A directly launched POSIX script requires the captured execute mask; a script passed as input to an authorized interpreter requires read access but does not become executable by extension. Windows-native `.exe`/`.bat`/`.cmd` launch semantics remain native. A direct POSIX-script launch with unavailable trustworthy execute metadata must be reported unsupported until an explicit trusted source of that metadata exists. Keep the current Windows `.sh` compatibility warning and document an affected-package migration before cutover. The current digest/staging code reads POSIX mode directly, so this cross-platform encoding is proposed and still needs implementation and platform tests.

For a reviewable cutover, add synthetic tests for full unreferenced Package capture, referenced and unselected Config inputs, each exclusion, unsafe aliases, exact size/count/depth boundaries, output-root overlap, mode-only changes, and mode preservation. Also verify that rejected or unstable capture creates no accepted Job and never starts a Worker. No live deployment, credentials, external SUT, or real test data are needed for these contract tests.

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

| Issue | Local Phase 0 evidence | Unverified status and next evidence |
| --- | --- | --- |
| [#501](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/501) LOAD readiness | Current `LoadCatalogPage` renders two scenario buttons labelled Validate: one calls `onOpenValidation`, the other calls `validateItem`; only the latter updates the card’s validation/readiness state. Existing frontend tests pass, but do not assert one action or readiness from the first action. | **Not run in Track B.** Next evidence belongs to #513: reported Package/Environment acceptance, one Validate action reaches readiness, and browser/server event evidence that validation creates no Job or SUT traffic. |
| [#502](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/502) RUN Flow readiness latency | Added an opt-in synthetic `createRunDraft` baseline. One small one-file Flow: first call 751 ms; 10 warm runs P50 125 ms / P95 153 ms. One Flow plus 100 unrelated templates (101 files, 14,259 bytes): first call 1,912 ms; 10 warm runs P50 1,741 ms / P95 1,807 ms. This is server method timing, not a measured root cause. | **Not measured end-to-end.** Next evidence: instrument browser-to-Job-ready phases on the same synthetic Package and machine for 4.2.9, 4.7.0, and the final candidate; record package size, cold/warm P50/P95, queue/Worker timing, and environment. |
| [#503](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/503) managed-store startup permissions | The first local attempt used the repo-local JUnit temp directory but inherited the checkout as `ATT_HOME`, so the probe tried to initialize the old source store beside the checkout and hit `Operation not permitted`. With a synthetic `ATT_HOME` and JUnit temp root both under repo `target/`, the recovery suite completed: 22 total, 0 failures, 0 errors, 9 Linux-specific tests skipped on macOS. | **Mac synthetic recovery partially verified.** Next evidence: run the process-fence and managed-store startup cases on Linux under a non-root account, with the same synthetic roots; then test a synthetic 4.6.2-shaped tree. Populated migration and deployed logs/SHA remain owner-supplied evidence. |
| [#504](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/504) accepted provenance mismatch | The current ordinary Job path still uses selected closure capture and conditionally persists accepted live provenance. `LiveSourceReplayProvenanceTest` passes its synthetic case. | **Reported predicate not reproduced.** Next evidence: synthetic accepted RUN and Rerun with unchanged, changed, and unavailable source; assert the accepted identity is preserved, precise warning/fallback is shown, and no stale live source is silently used. |
| [#505](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/505) executable mode and revision dependency | Synthetic identity/staging tests cover content/mode changes, relocation, and permission preservation. The isolated `LiveSourceIdentityTest`, `LiveSourceStagingTest`, and `SourceFileTransactionTest` suites pass on this Mac. | **Cross-platform behavior not verified.** Next evidence: same synthetic chmod/revalidation fixture on Linux ext4/XFS under the service account, Mac after mode change without restart, and Windows NTFS for native commands plus POSIX-script unsupported diagnostics. |
| [#506](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/506) Explorer cold cache | Corrected the synthetic benchmark fixture to use a Package-local Tool descriptor instead of obsolete global Tool config. On 5 workbooks × 300 cases, 200 templates, 3 packages, one Inspector: first Case page after startup 1,449 ms; repeat same-package request 68 ms. Five measured warm Case first pages: P50 38 ms / P95 40 ms. | **Deployment comparison not available.** Next evidence: same Package and hardware on 4.2.9, 4.7.0, and final candidate; include cold startup, repeat request, HTTP/Tomcat, concurrent Inspector load, and exact source/revision counts. |
| [#507](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/507) Flow Tool resolution | Code inventory confirms ordinary Flow RUN still goes through revision/selected-closure capture and Worker configuration resolution. No issue-specific package/SUT reproducer was available. | **Not reproduced.** Next evidence: synthetic Package-local Tool used directly and by Flow with controlled stub processes; compare RUN, schedule, replay, and upgrade resolution without external DB/MQ/HTTP/Shell targets. Record exact omitted or misresolved path if any. |
| [#508](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/508) passing Case then Job integrity error | The Worker verifies the accepted snapshot before result publication and maps detected mutation to `WORKER_SOURCE_SNAPSHOT_CHANGED`. The broader Worker test run had one separate termination failure [recorded in the Worker test evidence below](#test-and-measurement-evidence); it does not reproduce #508. | **Not reproduced.** Next evidence: use a synthetic Package and controlled Tool that changes one source file during ordinary execution; verify the source-change diagnostic names no secret values, ordinary generated output remains valid, and the Job/artifacts/recovery result are retained. Then exercise the same test through the packaged WAR on Linux. |
| [#509](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/509) omitted Tool script | Current ordinary admission builds and materializes selected paths, so the approved full Package inventory is not yet the new-Job contract. Store/staging suites pass synthetic identity checks. | **Not reproduced.** Next evidence: synthetic Package with a Tool script not reachable from the selected dependency closure; verify full capture makes the same relative path available to a Worker in RUN/CASE/FLOW/TOOL and replay/schedule, then repeat through the Linux packaged WAR. Do not infer the omission root cause from the architecture gap alone. |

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

The startup-recovery suite first hit a path boundary because its Server probe inherited the checkout as `ATT_HOME` and tried to initialize the legacy source store beside the repository. That attempt failed with `Operation not permitted`; no product conclusion is drawn, and the external path was not inspected or cleaned. Rerunning with both `ATT_HOME` and `java.io.tmpdir` in synthetic repo-local `target/` storage completed with 22 total, 0 failures, 0 errors, and 9 Linux-specific skips. The 13 Mac-applicable tests passed; Linux process-fence behavior remains unverified.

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

## Static 4.2.9 comparison and unavailable checks

The static comparison point is commit `63a39563b9286854bb55dd025962ea7235a69f14`, an ancestor of the 4.7.0 base. Its tree contains resource/performance benchmark tests, but not the current `SourceRevisionStore`, `JobSourceClosureStore`, or `ManagedSourcePromotionStore` classes. The benchmark source has changed, so this is not a measured 4.2.9 performance comparison. No 4.2.9 tag/release was verified, and no second checkout was created to run it.

| Evidence item | Phase 0 status | Next evidence |
| --- | --- | --- |
| Full Package inventory and effective Config capture under the proposed rules | **Not run.** Existing tests cover selected closure and staged-tree verification, not a complete new-Job Package inventory. | Phase 1 synthetic tests for unreachable scripts/resources, selected versus unselected Config, exclusions, alias rejection, unstable capture, overlap, and every exact count/size/depth boundary. |
| Digest path independence and executable metadata on multiple platforms | **Partially verified on this Mac:** current synthetic identity/staging tests detect mode changes and preserve POSIX permissions. The proposed portable `unavailable` state and Windows behavior do not exist yet. | Run the same synthetic fixtures on Linux ext4/XFS as a non-root service account and Windows NTFS; record platform, filesystem, source/staged masks, digest stability, and unsupported-script diagnostics. |
| Synthetic startup/recovery and capacity tests | **Partially verified on macOS:** 13 tests passed; 9 Linux-specific process-fence/startup tests skipped. An initial attempt escaped the repo-local Config root; the corrected rerun kept `ATT_HOME` and JUnit temp data under `target/`. | Run the applicable process-fence and private-store tests on Linux with a non-root service account and repo-local synthetic Package/Config/H2 roots; verify restart, cancellation, active/uncertain retention, and cleanup evidence. |
| Exact deployed source SHA and logs | **Unavailable:** no deployment or runtime data was inspected. | Owner supplies the deployed commit SHA and sanitized logs; map each report to that SHA before drawing a deployment conclusion. |
| Populated 4.6.2 upgrade/recovery | **Not run:** no populated data was opened. | First validate against a synthetic 4.6.2-shaped data tree in repo-local temporary storage; later owner acceptance uses an isolated, access-controlled copy and records upgrade/restart/rollback evidence. |
| Linux packaged WAR, non-root permissions, and filesystem behavior | **Not run on this Mac.** | Build/test the exact candidate WAR in Linux with a non-root service account and synthetic package/config roots; include ext4 and XFS if both are supported deployment filesystems. |
| External DB/MQ/SUT and real target behavior | **Not run by Phase 0.** No real target or test data was accessed. | Use loopback/local fake DB, MQ, HTTP, and process fixtures for functional contract tests; any environment-specific owner acceptance remains separately identified. |
| 24-hour LOAD soak | **Not run; Phase 5 acceptance.** | Run against the final stabilized candidate with a synthetic workload and record resource, queue, error, and retained-evidence measures for the full 24 hours. |
| Same-fixture 4.2.9 performance comparison | **Not run.** The static ancestor inspection is not a benchmark and no 4.2.9 release/tag was verified. | Obtain a verified 4.2.9 runtime, then run the identical synthetic Package and timing harness on the same hardware/JVM as 4.7.0 and the final candidate. |
| Reported issue reproductions | **Not reproduced for #501/#504/#507/#508/#509.** #502 and #506 have synthetic local timing only. | Follow the issue-specific next-evidence steps in the [synthetic defect and acceptance matrix](#synthetic-defect-and-acceptance-matrix); use synthetic fixtures unless owner acceptance explicitly requires a separate controlled environment. |

Synthetic evidence does not substitute for any unavailable deployment or owner-acceptance evidence. The independent #513 work remains separate and is not a dependency for this architecture review.

## Phase 0 exit review

- **Verified:** exact source baseline and #500 merge; current source/execution/legacy consumers; the existing focused suites, 13 Mac-applicable recovery tests, and synthetic measurements in the [test and measurement evidence](#test-and-measurement-evidence); no deployment, live SUT, or real test data was accessed.
- **Proposed for review:** full Package and effective Config inventory, exclusions, path rejection, count/size/depth/disk budgets, and portable executable metadata. These are not current behavior and must be accepted before Phase 1 implementation.
- **Not run:** full-inventory new-Job tests, Linux packaged-WAR and Windows filesystem matrix, populated migration, exact deployed SHA, issue-specific manual reproductions, same-fixture 4.2.9 performance, and 24-hour LOAD soak. The next evidence for each is mapped in the [unavailable checks table](#static-429-comparison-and-unavailable-checks).
- **Environment-limited:** a first recovery attempt hit a sibling source-store path outside the writable checkout and was not treated as product evidence. The corrected repo-local synthetic rerun passed all Mac-applicable tests; nine Linux-specific tests remain skipped.
- **Known independent failure:** the Worker termination test failure is recorded as a baseline failure and is not attributed to #512. It must remain visible until separately resolved or dispositioned.
- Phase 1 remains blocked on review of this contract and test fixtures. Track A #513 remains independent and is being handled in its separate, higher-priority session.
