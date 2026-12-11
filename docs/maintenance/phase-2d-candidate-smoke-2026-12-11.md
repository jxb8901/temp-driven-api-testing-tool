# #468 isolated candidate runtime checkpoint — 2026-12-11

This records a preliminary local runtime attempt for the #468 review plan. It
is not Phase 2 acceptance, a comparison result, or release/cutover approval.
The local Studio UI rejected authentication before any API request, so no
Debug draft, refresh response, live-source digest, `Current`/`Stale`/`Unknown`
state, approval, or dispatch boundary was exercised.

## Inputs and review gates

| Item | Observed value |
| --- | --- |
| Phase 1 reference | `4.7.0` commit `eb52c9fe5f13908c407530be5abcc2b9318a2760`; #466 withholds overall Phase 1 acceptance, so this is a reference pending acceptance. |
| Candidate source | PR #477 exact head `b1f81a102e08267bf797527a787be0eea22474ec`, detached in `/Users/jeffrey/dev/att-468-debug-refresh-candidate`; source version is `4.6.2`. |
| Candidate WAR | `/Users/jeffrey/dev/att-468-debug-refresh-evidence/tomcat/webapps/tools#att.war`, SHA-256 `d280a69cbf44c6464ee45dd14dd7f5ffb4f12d451414baf8c387c2af5c86a74f`. |
| Hosted PR checks | #472 run `48773541974` succeeded; #475 run `48776060967` failed in Server unit/auth tests; #477 run `48780466161` failed in Server/full-distribution and Java 8 dependency jobs, cancelled the frontend job, and skipped UI browser acceptance; #476 run `48768124195` completed all eight jobs successfully. No reruns were started. |
| Stack state | #472, #475, and #477 remain drafts; final #449 approval route and identity wiring are pending. The #476 review plan remains a draft. No integrated Phase 2 candidate exists. |

The PR runs were read on 2026-12-11 UTC. A green #476 documentation/fixture
run is not candidate product acceptance. The #472/#475/#477 results do not
form a fully green stacked gate.

## Local setup and build evidence

The candidate source worktree was detached at `b1f81a102e08267bf797527a787be0eea22474ec` with no tracked source edits. A normal build in the default sandbox stopped in `att-remote` unit tests when the JVM could not bind a local listener (`Operation not permitted`). An authorized local build subsequently produced the WAR above, then reached packaged-WAR `ServerWarUiIT`; the test process was interrupted before its side-effecting job/schedule test methods ran, and the reported Failsafe test count was zero. This does not count as a successful test run or a complete acceptance build.

A focused offline `att-dist` `prepare-package` build with tests skipped succeeded
to assemble the matching `4.6.2` Local runtime JAR. Its copy in the isolated
Tomcat runtime is `att-local-4.6.2.jar`, SHA-256
`200d66ab60b49bc4f95dff715eee8ac37002cb8dcdadb19c07f77521fd367a38`.
No further build was started for this update.

The isolated Tomcat used the stock Tomcat `10.1.24` installation and a
separate `CATALINA_BASE`, database, fixture copies, and Server configuration.
The host log reports macOS `26.1`, ARM64, and Java `26.0.1`. Tomcat listened
only on `127.0.0.1:18080` under context `/tools/att`. Final bootstrap logged
`ATT Server 4.6.2 started; packageIds=2 maxConcurrent=1`. The disposable
Server configuration had authentication required, inline LOAD disabled,
scheduling disabled, and a single concurrent inspector. Synthetic Package
IDs were `default` and `payments`; copied fixture files were used. No live
Service, business Tool, Job, or Schedule was started.

Several earlier startup attempts failed before the final successful bootstrap:
missing ATT home, mismatched Local runtime, then invalid SUT Metrics catalog
entries from the inert `.example.invalid` descriptors. The final isolated
runtime configuration omitted those observability descriptors and used a
fresh startup root. That setup change enabled Server startup; it does not
verify SUT catalog, Preview, or Test behavior.

## Observed requests and result

The earlier final UI request to `GET /tools/att/ui/` returned HTTP `401`; the
browser reported `ERR_INVALID_AUTH_CREDENTIALS`. Record this as blocked UI
authentication, not proof of invalid fixture credentials or a product test
result. The access log is deliberately configured without a principal field,
so no identity value is retained here. Earlier requests for the UI root and
favicon returned `404` before the final application startup. The access log
contains no `/api`, `/jobs`, or `/schedules` request. It contains no
authenticated request and no evidence of a Job or Schedule dispatch.

A later read-only auth preflight confirmed `auth.mode=container`,
`authenticationRequired=true`, and one locally configured synthetic
`ATT_USER` principal. Its stored value matched the previously supplied local
fixture value; no credential value was printed or sent. The normal shell HTTP
client could not connect to `127.0.0.1:18080` (curl exit 7) even while the
loopback listener was visible, so no authenticated API request was possible.
The 401 cause remains unmeasured; the principal's presence does not prove the
browser authenticated successfully. No response latency, refresh duration,
epoch behavior, API result, SUT query, or bounded-workload measurement was
captured. The manual unlock/sign-in handoff had already been sent, so no
duplicate prompt was sent in this preflight.

The Mac was locked at the computer-use boundary and automatic unlock failed.
Manual unlock and local synthetic-account sign-in were requested. Until that
entry point is available, the run remains blocked at authentication. The next
step is to reuse the running disposable Tomcat and open
`http://127.0.0.1:18080/tools/att/ui/`; do not rebuild or start Run Now or a
Schedule. If authenticated Studio becomes available, create only a
non-dispatchable Debug draft and capture redacted request/response evidence.

## Fixture preparation smoke — separate from the WAR attempt

The existing #476 fixture-preparation record documents six successful
`att.sh validate --package` invocations against disposable copies: default and
payments in live and legacy selected-default modes, plus two payments SUT
binding sides. All used SIT. These are six validation invocations, not six
Testcase executions. The CLI reports ATT `4.6.2`; the evidence records fixture
source commit `17888c51031c5aa30e63267c2de9f86a796faa8a`. Each safe validation
reported one Template and one Tool, with `cases=0`, `suites=0`, zero warnings,
and zero errors. The fixture tree also contains a `case.yaml` definition, but
that file was not counted in the CLI `cases` summary; do not label the fixture
as having no case-definition files. These six validations are not six
Testcase executions: their summaries report zero cases and suites, and the
smoke ran no Testcase, Tool, or Job. The fixture descriptor hashes differ by
side, both URLs are `.example.invalid`, and measured endpoint requests were
zero. The script deleted its temporary data on exit.

Covered by that smoke: fixture-pair shape, selected-default file/hash
differences, executable-mode metadata, same-ID descriptor input differences,
and SIT Package validation. Not covered: UAT validation, transaction-backed
updates, packaged API/UI, Debug draft or status, refresh ordering, auth/role
changes, source-expiry handling, SUT catalog/Preview/query, Jobs/Schedules,
approval, or dispatch. Fixture validation is preparation evidence only.

## Planned defensive assertions and remaining coverage

The matrix additions in `phase-2d-qa.md` are planned checks, not test results:

- In P2D-10, invalidate the scoped browser cache only after a successful
  scoped Server refresh acknowledgement. Denial or failed refresh does not
  invalidate the cache. Gate an old-epoch response behind a deterministic
  barrier and prove it cannot overwrite the acknowledged new result.
- In P2D-11/22, verify public responses redact secrets and canonical server
  paths, expired identity maps to `Unknown`, failed authorization leaves the
  refresh epoch unchanged, and concurrent refresh work stays within a
  documented in-flight/queue budget. The budget must come from the Server
  contract before execution.
- In P2D-21/23, use synthetic same-ID SUT descriptors bound to distinct local
  mock transports, prove catalog/preview/query use one coherent observation,
  assert Preview makes no query, and verify a fresh startup root does not
  inherit stale runtime configuration. No real target is permitted.
- In P2D-24, bound approval/refresh workload using synthetic fixture sizes and
  separately compare benign RUN and short LOAD outcomes with Debug freshness
  projection. This is not authorization to execute business Tools or a live
  approval path.

Still not covered in this checkpoint: actual Studio Debug draft, same-request
refresh and revalidation, unchanged-source `Current`, changed-source `Stale`,
missing/expired or changed auth/selection `Unknown`, redaction, failed-auth
epoch behavior, bounded refresh coalescing, exact live digest, public status,
legacy `draftId`-only submit and zero new-path dispatch trace, UAT, complete
RUN/LOAD regressions, and any positive #449 approval/status verification.
These remain pending and the final #449/#447 gates remain closed.

## Checkpoint and rerun boundary

Before this documentation-only follow-up, the #476 worktree was clean at
published head `99b69cb8acd23e7d3afaea37a99490937aa4c793`. The candidate source
worktree remains clean at detached head `b1f81a102e08267bf797527a787be0eea22474ec`;
generated build outputs are ignored. The isolated evidence directory is
outside both worktrees. This follow-up changes only QA documentation; no CI
rerun was requested. The paired Phase 1 /
Phase 2 comparison remains gated on explicit Phase 1 acceptance and the final
integrated Phase 2 candidate.

When the entry point is available, continue in the existing isolated
environment and record the exact request IDs, HTTP status, redacted principal,
source digest, displayed status, and Job/Schedule counts. If any request is
unavailable, classify that matrix row `BLOCKED`; do not infer a pass from
server startup, fixture validation, or empty counters.
