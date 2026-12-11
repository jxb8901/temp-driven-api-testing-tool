# ATT #468 Phase 2D QA matrix

This plan prepares the live-source integration checks owned by [issue #468](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/468), under [epic #463](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/463). It defines a paired Phase 1 baseline and Phase 2 candidate comparison. It does not certify either candidate or authorize execution cutover.

## Current status and comparison inputs

The preparation worktree starts at `origin/4.7.0` commit `780a422c1a2fa3399a790aa7f3de912312cb35c5`. This is a clean issue branch base, not the Phase 2D comparison baseline.

| Input | Current value | Status |
| --- | --- | --- |
| Phase 1 integrated baseline | Exact accepted #464/#465/#466 commit is pending. The latest #466 local comparison candidate is `9cba5f5ff75b4e99b45096c89a001fb45e32a23b`; the #466 record does not claim Phase 1 acceptance because populated pending-draft/history upgrade evidence is blocked. | PENDING |
| Phase 2 candidate | Final integrated candidate containing accepted #448, #449, and #467 heads. | PENDING |
| #448 provisional local reference | `3d822a63803c12ce22607744809f37fbc346d0a8` | Read-only reference; not included in this branch. |
| #449 provisional local reference | `3f9d6242a1681ace33a4bbc023d86febf3b74a04` | Read-only reference; not included in this branch. |
| #467 provisional local reference | `3573bd0e5dd7a4f9dfe707bed198e4987e826bda` | Read-only reference; not included in this branch. |
| #449 approval route and identity wiring | The provisional handoff remains read-only and `dispatchable=false`; a source search on provisional #467 found no production caller of `LiveSourceIdentity`. The existing `JobSourceClosureStore.verifyCapturedTree` check is legacy behavior, not the #449 live-source verifier. | PENDING; verify again on final candidate. |
| Phase 3 execution capture/cutover | Owned by #447. | DEFERRED; do not run new live-source execution. |

The Phase 2 comparison uses the exact accepted Phase 1 integration commit as
its baseline. Reuse #466's M0 evidence, comparison fixtures, and classification
rules where they still apply. M0 (`780a422c`) is context, not a substitute
for the accepted Phase 1 baseline. Do not run the full paired comparison until
both final comparison commits exist.

The current #466 record leaves its populated pending-draft/history upgrade
check blocked because its disposable M0 data could not be seeded through the
supported non-editor path. It also carries the external Package/Global Config
update-path limitation into Phase 2/3. Keep both facts visible; do not waive a
baseline failure or a blocked required test here.

The provisional #467 static check confirms that no new live-source approval
dispatch is wired to legacy admission: `LiveSourceIdentity` appears in
its definition, unit tests, and design notes, not as a production call site.
Its handoff is non-dispatchable. This is source inspection only; record a
runtime request/admission/Worker trace on the final candidate before accepting
#468. Do not interpret the legacy `JobSourceClosureStore` capture check
as wiring the new approval identity.

## Scope and safety

The matrix covers live Package and Global Config reads, safe refresh, source
identity, approval/verifier handoff, baseline regression classification, and
the Phase 3 handoff. It does not implement capture, Worker lifecycle, Job
admission, replay, Schedule migration, or source publication.

Use the synthetic fixture trees in
[tools/ui-acceptance/issue-468/fixtures](../../tools/ui-acceptance/issue-468/fixtures/README.md).
Give each comparison side an independent copy under a new private state root.
Exercise the actual packaged WAR on non-root Tomcat under `/tools/att`
for the final integrated candidate. Keep source roots, database, evidence,
checkouts, and Tomcat directories separate. Use the fixture's
`.example.invalid` endpoints only as inert descriptors; do not make
outbound service calls. Do not execute a fixture shell script.

For paired checks, hold constant the WAR build mode, Tomcat/context, JDK,
Node/browser versions, Server policy, registry, users/roles, source bytes and
modes, environment, database seed, and evidence collection. Record unavoidable
differences. Restart only where a case calls for it. Capture exact commit IDs,
WAR hashes, environment, fixture ID, request/correlation IDs, safe diagnostics,
and artifact checksums.

## Result classifications

Apply the #466 classifications to unaffected regression cases: `PASS`,
`FIXED`, `KNOWN-FAIL`, `BLOCKED`,
`REGRESSION`, or `EXPECTED REMOVAL`. Record a reproducible
cause, evidence, owner, impact, and retest milestone for every non-PASS result.
Matching status or text alone does not prove the same cause.

All direct Phase 2 functional, authorization, source-safety, refresh, digest,
and verifier requirements must pass. A direct test that cannot run is
`BLOCKED` and prevents Phase 2 acceptance. A new, worsened, or
unclassified regression blocks acceptance. A baseline exception applies only
to a verified, unrelated failure; it is not a waiver for #462 or a direct
Phase 2 requirement.

## Acceptance matrix

Every row is `NOT RUN` until the exact Phase 1 baseline and final Phase 2
candidate are available. `PENDING` records an integration dependency,
not a pass.

| ID | Case | Phase 1 baseline capture | Phase 2 candidate acceptance | Status |
| --- | --- | --- | --- | --- |
| P2D-01 | Read authority | Reuse #466 source and current external-update observations; record the exact live root, active pointer/revision identity, and response for the same fixture. | Read the configured live Package and Global Config. Invalid or missing live inputs fail actionably; no hidden stale revision or publication/import step supplies them. | NOT RUN |
| P2D-02 | Roles and Package context | Reuse #466 ADMIN-only, USER, default Package, Package-scoped role, and safe source/catalog evidence where setups match. | Through packaged UI/API, verify ADMIN-only, USER, default, and payments contexts stay distinct; authorized safe reads work, denied reads stay denied, and no source mutation or authoring capability appears. | NOT RUN |
| P2D-03 | Registry change | Record current registry revision/generation and current Package root. | Add, replace, and remove synthetic Package registrations using the established disposable Server-config workflow. Resolve only the current trusted registration; reject removed or mismatched context without fallback to another Package or old root. | NOT RUN |
| P2D-04 | Environment policy | Record the selected Environment and current effective Config identity for SIT and UAT on the same fixture. | Exercise the default, explicit UAT, and a policy-rejected/required-explicit selection through normal Server policy. Selection and policy bind consistently to validation/approval identity; callers cannot override policy. | NOT RUN |
| P2D-05 | Safe source viewing | Reuse #466 read-only Source/Visual/Dependencies, Manifest, Testdata, Tools, LOAD, Shared Config, redaction, and Workspace-context evidence where candidate/setup match. | On packaged Studio, inspect Source, Visual, Dependencies, File Expression refs, Testdata, Tools/Groups, Manifest, LOAD/SUT Metrics, and Shared Config under authorized ADMIN/USER roles. Content is safe/read-only, redacted, context-correct, and free of retired authoring probes or mutations. | NOT RUN |
| P2D-06 | Standalone Validate | Record current Validate outcome, target, and whether any Job or persistent source/archive path changes. | Validate the selected fixture Package and Global Config without a Job. Add one unrelated malformed Flow: selected-target validation still checks its required closure while full Package validation reports the unrelated semantic error. | NOT RUN |
| P2D-07 | Execution preview | Record Phase 1 preview/validation identity fields and current execution admission path. | Validate and inspect the approved definition/source identity through the supported preview contract. No-op refresh preserves identity; changed input requires stale/revalidate. Handoff omits raw roots/secrets and stays non-dispatchable until Phase 3. | PENDING #449 wiring |
| P2D-08 | Package source changes | Capture baseline identities for Manifest, Flow/Template, Testdata, File Expression content, Package SUT Metrics, and executable metadata. | Change each item separately in copied roots. Refresh/revalidate observes each in-scope edit and changes the appropriate identity; mode-only change is detected where the filesystem exposes executable metadata. | NOT RUN |
| P2D-09 | Global Config changes | Capture baseline selected Config, helper, SIT/UAT overlay, and shared SUT Metrics identities. | Change the configured Global Config, selected helper/overlay, and shared metrics descriptor separately. Current live data is used and selected identity changes; unselected unrelated files do not create spurious identity changes unless declared dependencies. | NOT RUN |
| P2D-10 | Refresh and repeat reads | Record current refresh response, cache scope, validation/Job history, and path-specific store sizes before requests. | View, refresh, validate, repeat unchanged reads, then repeat after restart. Refresh is scoped/read-only; unchanged source stays Current, changed source becomes Stale/revalidation-required, and unavailable identity is Unknown. History remains; no Job, publication/import, or snapshot is created. | NOT RUN |
| P2D-11 | Source errors and races | Record #466 context/error baselines and existing stale-response behavior with exact cause evidence. | Exercise malformed/missing files, wrong Package/environment context, normal unauthorized access, a deterministic two-observation edit, and out-of-order refresh responses. Results are safe/actionable; no fallback, cross-Package projection, or stale approval acceptance. Use a barrier, not timing sleeps. | NOT RUN |
| P2D-12 | Logical digest | Record the Phase 1 digest/revision fields for identical paths/bytes and relocation if available; do not infer a live digest from legacy aliases. | Compare identical fixture copies at different roots/timestamps, then change selected bytes, executable bit, Manifest, Config logical path, or environment. Identity is relocation/timestamp independent and changes for meaningful selected bytes/identity. Record selected paths; hashes alone do not prove external multi-file atomicity. | NOT RUN |
| P2D-13 | Dependencies and limits | Record currently supported dependency closure and existing Server/Worker limits used by the fixture. | Exercise supported File Expression, helper, overlay, Testdata, Tool/script, and SUT Metrics dependencies through existing closure/validation paths. Only selected supported inputs enter approval. Over-limit or unsupported input fails closed with bounded diagnostics; unrelated resource bodies are not parsed by selected validation. | NOT RUN |
| P2D-14 | Capture verifier contract | Record Phase 1's existing accepted-Job provenance and source isolation; no live verifier is assumed. | Use matching/mismatching disposable captured copies for bytes, mode, selected paths, runtime/trust identity, and expiry. Matching capture verifies; changed, incomplete, or expired capture rejects. This is contract-only and starts no Worker or source-authority AST persistence. | PENDING #449 wiring |
| P2D-15 | Legacy dispatch boundary | Record the Phase 1 Run Now path and any observed legacy admission/Worker call. The provisional #467 static check found no production caller of `LiveSourceIdentity` and a non-dispatchable handoff; runtime trace is not available yet. | Inspect the final approval route and admission call graph. Explicitly verify no new live-source approval reaches legacy dispatch, creates a Job/source tree, or starts a Worker while #447 is incomplete. State whether Run Now is legacy, deferred, or blocked. Do not execute the new live-source path. | PENDING final candidate / #447 |
| P2D-16 | Persistent side effects | Measure path-specific source revision/pointer rows/files and Job archive writes before and after equivalent Phase 1 read/Validate operations. Record unrelated log/session writes separately. | Repeat view/refresh/Validate and restart; verify the new read paths do not persist source publication/revision/archive state. Measure legacy startup/runtime artifacts rather than assuming the stores are absent. Preserve existing data and accepted Jobs. | NOT RUN |
| P2D-17 | Accepted Job and history | Reuse #466's disposable existing-Job and Schedule history fixture after the Phase 1 seeding blocker is resolved. Record prior provenance and byte identities. | Edit live Package/Config, then read prior Job/report/history without dispatching new execution. Existing accepted Job identity and historical reads do not rebind to live bytes; no history/archive is deleted. | PENDING Phase 1 fixture |
| P2D-18 | Unaffected regression matrix | Use exact #466 Phase 1 results for Validate, RUN/DEBUG/short LOAD, Quick LOAD, Schedule, reports/artifacts, CLI/client, operations, #443/#445, and retained Studio reads. | Re-run equivalent cases only when necessary against the final paired commits. Apply #466 cause-based classifications; no new/worsened regression. Direct Phase 2 requirements cannot be waived as baseline failures. | NOT RUN |
| P2D-19 | Phase 3 handoff | Record #466 deferred issues and existing runtime/snapshot behavior; keep unresolved dependencies visible. | Document supported source context/verifier contract, capture/dependency scope, migration guard, remaining legacy callers, status/errors, and mandatory Run Now/queue/running/schedule/replay/cleanup/restart/long-LOAD tests. Mock verification is not end-to-end success. | PENDING #447 |
| P2D-20 | Docs and performance | Reuse #466 environment/latency context only if the fixture and measurements are comparable. | Update operator/developer docs in English and Traditional Chinese. Explain Refresh vs publication, external deployment coordination/atomicity, and true restart cases. Measure validation/refresh latency and disk/I/O where practical with fixture size, environment, warm/cold condition, and exact commits recorded. | PENDING final candidate |

## Required Phase 3 handoff

The integration report must identify the supported Package and Global Config
context, source and execution identity fields, verifier contract,
dependency/capture scope, migration guard, remaining legacy callers, and
error/status semantics. The mandatory Phase 3 suite must cover Run Now,
admission/queue races, queued/running source isolation after live edits,
Schedule and replay policy, cancellation/terminal cleanup, Worker/descendant
exit, restart recovery, long LOAD, and deferred #462 defects. Keep all new
live-source execution checks deferred until #447 supplies capture and
lifecycle protection.

## Evidence bundle

Record the accepted Phase 1 baseline commit, final Phase 2 candidate commit,
accepted #448/#449/#467 PR heads, #462/#443/#445 dispositions, #457 reuse
decision, WAR hashes, JDK/Maven/Node/Playwright/Tomcat versions, fixture
checksum, role/environment setup, matrix results, request IDs, sanitized logs,
store-path observations, and owners/retest milestones for every non-PASS case.
The full build, CI, packaged-WAR run, and paired regression comparison remain
pending until the accepted comparison commits exist.
