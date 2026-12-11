<!-- att-doc-status: planned issue=468 -->
# ATT #468 Phase 2D QA matrix

This plan prepares the live-source integration checks owned by [issue #468](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/468), under [epic #463](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/463). It defines a paired Phase 1 baseline and Phase 2 candidate comparison. It does not certify either candidate or authorize execution cutover.

## Current status and comparison inputs

This review branch is based on the verified current `4.7.0` tip
`eb52c9fe5f13908c407530be5abcc2b9318a2760` (merge PR #470). It contains
merged #469/#471 and the latest #466 QA record. This is the current integrated
Phase 1 comparison candidate, but #466 explicitly does not declare overall
Phase 1 acceptance; baseline acceptance remains pending.

| Input | Current value | Status |
| --- | --- | --- |
| Phase 1 comparison baseline | Current integrated candidate: `4.7.0` at `eb52c9fe5f13908c407530be5abcc2b9318a2760` (merge #470). The exact #470 head's hosted run `48722369245` completed all eight jobs green on attempt 2. Open issue #466 closes the populated pending-draft/history evidence gap: durable history and all three active pointers were preserved; loss of M0's process-local unpublished draft is `EXPECTED REMOVAL`. R06 remains unresolved and was internally deferred only to Engine's next test cycle; R07's fresh M0-based hosted Java 8 check passed 20 tests. The external transaction-backed Package/Global Config update path remains a production blocker. The #466 record withholds overall Phase 1 acceptance. See [the final #466 evidence](phase-1c-qa.md). | PENDING acceptance |
| Phase 2 candidate | Final integrated candidate containing accepted #448, #449, and #467 heads. | PENDING |
| #448 current draft | PR [#472](https://github.com/jxb8901/temp-driven-api-testing-tool/pull/472), current head `854262a0ce14d2a257630367840d94d9ac9afcb8`, based on `4.7.0` `eb52c9fe5f13908c407530be5abcc2b9318a2760`. Exact-head workflow run [48791736117](https://github.com/jxb8901/temp-driven-api-testing-tool/actions/runs/48791736117) completed all eight jobs successfully. | Draft; pending review and acceptance |
| #449 current draft | PR [#475](https://github.com/jxb8901/temp-driven-api-testing-tool/pull/475), current head `e7c3492178c0e204115700fb92ea2a9d59b7cbfa`, stacked on #472 head `854262a0ce14d2a257630367840d94d9ac9afcb8`. Exact-head workflow [48794700417](https://github.com/jxb8901/temp-driven-api-testing-tool/actions/runs/48794700417) failed only Java 17 Server unit/auth: `ApiServletIntegratedLimitsTest.packageFileIndexPagesCanonicalReferencesWithCallSitesAndRejectsStaleCursors` expected HTTP 409 but received 200. The other seven jobs passed. This is unresolved current-head behavior and must be diagnosed/retested; it is not a green stack gate. | Draft; pending review and acceptance |
| #449 earlier draft | PR [#460](https://github.com/jxb8901/temp-driven-api-testing-tool/pull/460) remains open at head `13c8d668635cf2254291e15f3cf5f630fa4a2588` on the older #448/#457 stack (`669e4f8dcf0830ff26ed9dc6b458c090521dcacd`). | Older draft; not the current comparison head |
| #467 current review state | PR [#477](https://github.com/jxb8901/temp-driven-api-testing-tool/pull/477), head `b1f81a102e08267bf797527a787be0eea22474ec`, still has merge base `05f535f833e8073bc1b6a30f1d3f3a7eb8e5f89e`; current #475 head is `e7c3492178c0e204115700fb92ea2a9d59b7cbfa`. GitHub compare reports the PR head and current #475 branch diverged (8 commits ahead, 6 behind), so it is not an integrated candidate. Its draft-only refresh/status projection and actual live-source digest/current-state behavior remain unverified through packaged API/UI. Browser invalidation must follow a successful scoped Server acknowledgement; denial or failed refresh must not invalidate the browser cache. Exact-head workflow [48780466161](https://github.com/jxb8901/temp-driven-api-testing-tool/actions/runs/48780466161) failed Server/full-distribution (`ServerWarUiIT.packagedWarServesAuthenticatedUiAssetsUnderNonRootContext`, Playwright exit 1) and Java 8 CLI/Engine/Worker (`StageTemplateRunnerTest.primitiveArrayElementsAreRedactedWhenEchoedAlone`, expected assertion `false` but got `true` for value `5678`); frontend was cancelled and UI browser acceptance skipped. The other four jobs passed. Failure causes are not diagnosed here. A prior Quick LOAD fixture reported `ATT-SOURCE-SCHEMA-IDENTITY-MISMATCH`; classify/retest that older fixture separately. | Draft; stale stack, review and integrated verification pending |
| #468 QA review state | PR [#476](https://github.com/jxb8901/temp-driven-api-testing-tool/pull/476) is the review-only matrix and synthetic fixture guide targeting `4.7.0`. Published head before this local update was `4cda836ede87a0309184e5f3c0c870be6150221c`; exact-head workflow [48792312558](https://github.com/jxb8901/temp-driven-api-testing-tool/actions/runs/48792312558) completed with the Server/full-distribution job cancelled and the other seven jobs passing. This QA-only follow-up is committed locally and will get a fresh ordinary CI run when pushed. The runtime observations in [the isolated checkpoint](phase-2d-candidate-smoke-2026-12-11.md) remain preliminary, not product acceptance evidence. | Draft; review-only |
| #449 approval route and identity wiring | Draft #475 computes a live-source identity for draft responses and sets `dispatchable=false`; it is not a final accepted approval route. Static inspection found no use of that handoff by the existing `submit`/Worker/Schedule dispatch path. The existing `JobSourceClosureStore.verifyCapturedTree` check is legacy behavior, not the #449 live-source verifier. Neither #475 nor #477 proves positive approval/status behavior or runtime isolation. | PENDING review and integrated verification |
| Phase 3 execution capture/cutover | Owned by #447. | DEFERRED; do not run new live-source execution. |

GitHub PR state, exact heads, and workflow summaries above were checked on
2026-12-11 UTC. The #477 branch is behind and diverged from current #475; refresh
the stack and checks before selecting any final paired comparison commits.
The #468 review PR body is maintained against this snapshot and must be
refreshed again when a later QA-only commit is published.

The Phase 2 comparison must use the exact Phase 1 integration commit accepted
for this gate. Reuse #466's M0 evidence, comparison fixtures, and
classification rules where they still apply. M0 (`780a422c`) is context, not a
substitute for the accepted Phase 1 baseline. Do not run the full paired
comparison until the Phase 1 baseline is accepted and both final comparison
commits exist.

The final #466 record closes the pending-draft/history evidence gap using a
supported M0 seed and exact-candidate upgrade: durable history and all three
active revision pointers were preserved, retired mutation/history routes
returned 410, and the unpublished in-memory draft was classified as
`EXPECTED REMOVAL`. #470's exact-head hosted run `48722369245` completed all
eight jobs green on attempt 2. R06 remains unresolved and internally deferred
only to Engine's next test cycle; it is not PASS or release approval. R07's
fresh M0-based hosted Java 8 check passed all 20 `LoadRuntimeTest` cases; the
earlier failure cause remains unverified and is not part of the R06 deferral.
The external transaction-backed Package/Global Config update-path limitation
remains a Phase 2/3 production blocker. The 24-hour soak and full migration
remain Phase 5 work. Do not waive a baseline failure or a blocked direct Phase
2 test.

Static source inspection of #475 confirms that `LiveSourceIdentity` produces
a non-dispatchable draft handoff and that no use from this handoff into the
existing `submit`, Worker, or Schedule dispatch path was found. #477 adds a
draft-only refresh/status projection; its `Unknown` state, browser-cache
invalidation, and refresh epoch are not positive current/stale verification.
The required ordering is: Server accepts a scoped refresh, returns successful
acknowledgement, then the browser invalidates its scoped cache; denial or a
failed refresh must not invalidate the browser cache. Failed authorization
must leave the refresh epoch unchanged. A timeout without a successful
acknowledgement must not trigger client cache invalidation. The final #449
approval route and identity wiring remain pending. Record the actual live-source digest and
displayed `Current`/`Stale`/`Unknown` state from the packaged API/UI on the
final integrated candidate. Separately characterize
the legacy `draftId`-only submit behavior, reject a client-supplied
`liveSourceApproval`, and capture request/admission/Job/Worker evidence showing
zero dispatch through a new live-source path. Do not interpret the legacy
`JobSourceClosureStore.verifyCapturedTree` check as wiring the new approval
identity.

This branch is a reviewable test plan and synthetic fixture guide. A
disposable local fixture preparation and `att.sh validate --package` smoke is
recorded in
[`preparation-smoke-evidence.json`](../../tools/ui-acceptance/issue-468/fixtures/preparation-smoke-evidence.json).
The local CLI reports ATT `4.6.2`; this verifies fixture preparation and input
validity only. It is not an integrated WAR, transaction-backed update,
selected-target execution, API/UI refresh, SUT query, approval, or dispatch
test. The combined packaged-WAR checks, full Phase 1/Phase 2 comparison, and
positive approval/status verification remain pending; do not merge before
integrated Phase 2 acceptance.

The local candidate runtime attempt is recorded separately in
[`phase-2d-candidate-smoke-2026-12-11.md`](phase-2d-candidate-smoke-2026-12-11.md).
The isolated loopback Server deployed the existing candidate WAR, but both
Studio UI attempts were rejected with HTTP 401 before any API request. It did
not verify a Debug draft, refresh response, identity, status, approval, or
dispatch behavior. Treat these attempts as blocked/incomplete, not a pass.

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
| P2D-01 | Read authority and selected-default divergence | Reuse #466 source and current external-update observations; record the exact live root, active pointer/revision identity, and response for the same fixture. | From a supported transaction-backed disposable Package and Global Config setup, keep the same manifest and config but make the live and legacy selected Template, File Expression bytes, and `debug.yaml` defaults diverge. Read the configured live values and prove the normalized live approval identity and digest came from that same live observation. Missing/invalid live inputs fail actionably; no hidden stale revision or publication/import supplies them. If the transaction-backed update path is unavailable, mark this direct check `BLOCKED`; do not replace it with path edits. | NOT RUN |
| P2D-02 | Roles and Package context | Reuse #466 ADMIN-only, USER, default Package, Package-scoped role, and safe source/catalog evidence where setups match. | Through packaged UI/API, verify ADMIN-only, USER, default, and payments contexts stay distinct; authorized safe reads work, denied reads stay denied, and no source mutation or authoring capability appears. | NOT RUN |
| P2D-03 | Registry change | Record current registry revision/generation and current Package root. | Add, replace, and remove synthetic Package registrations using the established disposable Server-config workflow. Resolve only the current trusted registration; reject removed or mismatched context without fallback to another Package or old root. | NOT RUN |
| P2D-04 | Environment policy | Record the selected Environment and current effective Config identity for SIT and UAT on the same fixture. | Exercise the default, explicit UAT, and a policy-rejected/required-explicit selection through normal Server policy. Selection and policy bind consistently to validation/approval identity; callers cannot override policy. | NOT RUN |
| P2D-05 | Safe source viewing | Reuse #466 read-only Source/Visual/Dependencies, Manifest, Testdata, Tools, LOAD, Shared Config, redaction, and Workspace-context evidence where candidate/setup match. | On packaged Studio, inspect Source, Visual, Dependencies, File Expression refs, Testdata, Tools/Groups, Manifest, LOAD/SUT Metrics, and Shared Config under authorized ADMIN/USER roles. Content is safe/read-only, redacted, context-correct, and free of retired authoring probes or mutations. | NOT RUN |
| P2D-06 | Standalone Validate | Record current Validate outcome, target, and whether any Job or persistent source/archive path changes. | Validate the selected fixture Package and Global Config without a Job. Add one unrelated malformed Flow: selected-target validation still checks its required closure while full Package validation reports the unrelated semantic error. | NOT RUN |
| P2D-07 | Execution preview, sensitive redaction, and live identity | Record Phase 1 preview/validation identity fields and current execution admission path. | Through the packaged API/UI, capture actual live-source digest, selected Definition identity, preview, approval state, and displayed `Current`/`Stale`/`Unknown`; compare UI status to the observed digest, not mocked report fields. Include a synthetic sensitive canary and assert public draft/status/validation responses omit the canary, credentials, and canonical roots. Explicitly assert sensitive/redacted drafts do not expose public `definitionDigest` or `executionFingerprint`; an unsalted public digest on a non-sensitive response is an identifier, not redaction or proof that source values are secret. No-op refresh preserves identity; changed selected input requires stale/revalidate. Handoff remains non-dispatchable until Phase 3. | PENDING #449 review / final candidate |
| P2D-08 | Package source changes | Capture baseline identities for Manifest, Flow/Template, Testdata, File Expression content, Package SUT Metrics, and executable metadata. | Change each item separately in copied roots. Refresh/revalidate observes each in-scope edit and changes the appropriate identity; mode-only change is detected where the filesystem exposes executable metadata. | NOT RUN |
| P2D-09 | Global Config changes | Capture baseline selected Config, helper, SIT/UAT overlay, and shared SUT Metrics identities. | Change the configured Global Config, selected helper/overlay, and shared metrics descriptor separately. Current live data is used and selected identity changes; unselected unrelated files do not create spurious identity changes unless declared dependencies. The existing fixture smoke validates only SIT and does not cover UAT or alternate Config roots. | NOT RUN |
| P2D-10 | Refresh ordering, expiry, and repeat reads | Record refresh response, cache scope, validation/Job history, and path-specific store sizes before requests. | Hold an old-epoch detail/projection response behind a deterministic barrier and submit a scoped refresh. Invalidate the browser cache only after a successful scoped Server acknowledgement; denial or failed refresh without a successful acknowledgement must not invalidate it. A timeout without an acknowledgement must not trigger client invalidation. An old response must not overwrite the new result. Leave a page open until its Current status expires and verify it becomes `Unknown` without polling or a prior response being promoted. Unchanged selected source remains `Current`, a changed selected source becomes `Stale`/revalidation-required, and unavailable or expired identity is `Unknown`. History remains; no Job, publication/import, or snapshot is created. Use barriers, not timing sleeps. | NOT RUN |
| P2D-11 | Source errors, auth/scope changes, and races | Record #466 context/error baselines and existing stale-response behavior with exact cause evidence. | Exercise malformed/missing files, wrong Environment, unauthorized access, Package switch and Principal/role change during refresh, a deterministic two-observation source edit, and out-of-order responses. Verify an unauthorized refresh leaves both scoped UI cache and any shared/global epoch unchanged for the initiating and other authorized users/Packages. Public errors/status redact credentials and server filesystem roots. Re-run the older Quick LOAD fixture that reported `ATT-SOURCE-SCHEMA-IDENTITY-MISMATCH`; classify that schema mismatch independently from direct refresh requirements. Results are safe/actionable; no fallback, cross-Package projection, old-Principal data, or stale approval acceptance. | NOT RUN |
| P2D-12 | Logical digest | Record the Phase 1 digest/revision fields for identical paths/bytes and relocation if available; do not infer a live digest from legacy aliases. | Compare identical fixture copies at different roots/timestamps, then change selected bytes, executable bit, Manifest, Config logical path, or Environment. Obtain the digest from the actual packaged live-source API/UI observation and compare it with selected input bytes; do not accept mocked report fields. Identity is relocation/timestamp independent and changes for meaningful selected bytes/identity. Record selected paths; hashes alone do not prove external multi-file atomicity. | NOT RUN |
| P2D-13 | Dependencies and limits | Record currently supported dependency closure and existing Server/Worker limits used by the fixture. | Exercise supported File Expression, helper, overlay, Testdata, Tool/script, and SUT Metrics dependencies through existing closure/validation paths. Only selected supported inputs enter approval. Over-limit or unsupported input fails closed with bounded diagnostics; unrelated resource bodies are not parsed by selected validation. | NOT RUN |
| P2D-14 | Capture verifier negatives — Phase 3 handoff only | Record Phase 1's existing accepted-Job provenance and source isolation; no live verifier is assumed. | Handoff cases for #447: a matching captured copy plus negatives for added resolution candidates; mismatched owner, registry, Definition, or runtime/trust identity; changed selected bytes; executable mode-bit change; incomplete or expired capture. Specify the expected fail-closed result and safe diagnostic, but do not claim verifier acceptance until #447 supplies the capture contract. Contract planning only; start no Worker or source-authority AST persistence. | PENDING #447; HANDOFF ONLY |
| P2D-15 | Legacy `draftId` and live-source dispatch boundary | Record the Phase 1 Run Now path and any observed legacy admission/Worker call. Static inspection of draft #475 found a `dispatchable=false` handoff and no use of it by the existing submit/Worker/Schedule dispatch path. Runtime trace is not available yet. | Separately characterize the supported legacy normal-submit flow using its `draftId`-only contract, then reject a client-supplied `liveSourceApproval` body before admission. Capture request, admission, Job/source-tree and Worker evidence. Verify zero new-path dispatch and state whether Run Now remains legacy, deferred, or blocked. Use only a disposable local candidate with a safe no-op/assignment target; do not execute a live-source approval path while #447 is incomplete. | PENDING final route / #447 |
| P2D-16 | Persistent side effects | Measure path-specific source revision/pointer rows/files and Job archive writes before and after equivalent Phase 1 read/Validate operations. Record unrelated log/session writes separately. | Repeat view/refresh/Validate and restart; verify the new read paths do not persist source publication/revision/archive state. Measure legacy startup/runtime artifacts rather than assuming the stores are absent. Preserve existing data and accepted Jobs. | NOT RUN |
| P2D-17 | Accepted Job and history | Reuse #466's disposable existing-Job and Schedule history evidence and record prior provenance and byte identities. #466's supported upgrade fixture preserved durable history and active pointers. | Edit live Package/Config, then read prior Job/report/history without dispatching new execution. Existing accepted Job identity and historical reads do not rebind to live bytes; no history/archive is deleted. | PENDING paired edit/read check |
| P2D-18 | Unaffected regression matrix | Use exact #466 Phase 1 results for Validate, RUN/DEBUG/short LOAD, Quick LOAD, Schedule, reports/artifacts, CLI/client, operations, #443/#445, and retained Studio reads. | Re-run equivalent cases only when necessary against the final paired commits. Apply #466 cause-based classifications; no new/worsened regression. Direct Phase 2 requirements cannot be waived as baseline failures. | NOT RUN |
| P2D-19 | Phase 3 handoff | Record #466 deferred issues and existing runtime/snapshot behavior; keep unresolved dependencies visible. | Document supported source context/verifier contract, capture/dependency scope, migration guard, remaining legacy callers, status/errors, and mandatory Run Now/queue/running/schedule/replay/cleanup/restart/long-LOAD tests. Carry P2D-14 capture-negative cases and P2D-15 dispatch evidence as handoff requirements. Mock verification is not end-to-end success. | PENDING #447 |
| P2D-20 | Docs and performance | Reuse #466 environment/latency context only if the fixture and measurements are comparable. | Update operator/developer docs in English and Traditional Chinese. Explain Refresh vs publication, external deployment coordination/atomicity, and true restart cases. Measure validation/refresh latency and disk/I/O where practical with fixture size, environment, warm/cold condition, and exact commits recorded. | PENDING final candidate |
| P2D-21 | Same-ID SUT binding and mixed-time reads | Record #466's existing SUT Metrics source/Preview observations and exact source identity where comparable. | Bind the same synthetic SUT Metrics ID to two safe loopback mock transports in independently copied Package/Config contexts. Compare the displayed catalog, Preview, and separately authorized Test action against the selected context; assert Preview makes no query and Test reaches only its intended local mock. Use a deterministic barrier to edit the Environment/binding after context resolution but before catalog/preview/Test consumption; require one coherent observation or fail closed. Instrument mock request counters at the receiving loopback stubs; the preparation smoke itself does not measure endpoint traffic. Never query `.example.invalid` or a real service. | NOT RUN |
| P2D-22 | Public response safety, open-page expiry, and refresh load | Capture the public response schema and current expiry/error behavior from the accepted Phase 1 baseline where available. | With synthetic sensitive source identities, assert public status/errors never reveal the canary, secrets, or canonical server roots; sensitive draft/status responses omit public `definitionDigest` and `executionFingerprint`. Keep a page open beyond status expiry and require `Unknown` without approving the expired identity. A denied refresh must leave the caller's cache and shared/global epoch unchanged for other users/Packages. Coalesce overlapping refresh requests within a documented bounded in-flight/queue budget; record accepted, coalesced, rejected, and peak-work counts. Fix the budget from the Server contract before running; do not introduce timing sleeps. | NOT RUN |
| P2D-23 | Coherent SUT observation and fresh startup roots | Record active runtime-config root, selected SUT descriptor, catalog, process start, and previous-root markers. | In disposable copies, bind one SUT Metrics ID to different loopback mock targets and prove catalog, preview, and separately authorized query derive from one coherent observation, never a mixed old/new descriptor. Exercise first startup with no legacy pointer and a configured root under a symlinked parent; assert documented path-policy behavior and fail closed for invalid/mismatched roots. Restart with a fresh configuration root and prove the Server does not reuse a prior startup root or stale activation. Assert Preview performs zero queries; the explicit Test request reaches only its intended local mock. | NOT RUN |
| P2D-24 | Bounded approval workload and RUN/LOAD divergence | Capture baseline RUN, DEBUG, Quick LOAD, and Advanced LOAD outcomes plus admission/Inspector limits using #466 evidence where comparable. | Use bounded synthetic fixture sizes and per-draft concurrency to measure approval/refresh work, peak in-flight requests, memory, latency, Inspector capacity, queueing, and timeout behavior; enforce declared caps and fail closed when exceeded. Separately compare benign RUN, Quick LOAD, and Advanced LOAD against Debug freshness projection so Run/Load results and status cannot be misreported as Debug source status. Use safe no-op/local mocks only; execute no business Tool or real target. | NOT RUN |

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
Hosted CI has completed for the review PR heads: #472 and #476 are green;
#475 and #477 are failed or incomplete. The candidate WAR was
assembled and deployed locally, but the browser was unauthenticated and no
product API test ran. Full acceptance build evidence, paired WAR behavior,
transaction-backed updates, exact baseline regressions, Debug refresh/status,
and approval/dispatch boundary checks remain pending until the Phase 1
baseline is accepted, the integrated Phase 2 candidate exists, and the local
Studio entry point is available.
