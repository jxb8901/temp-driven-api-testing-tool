# #468 isolated candidate runtime checkpoint — 2026-12-11

Historical checkpoint from before #498. Bubblewrap and `ATT_TEST_MANAGED_MOUNT` references below record the former Worker source sandbox setup; they are not current 4.7.0 deployment or CI requirements on this branch. #498 removes that OS-enforced boundary; see [source change contracts](../system-design/source-change-contracts.md) for the updated trusted-code model.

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
| Hosted PR checks | #472 head `854262a0ce14d2a257630367840d94d9ac9afcb8`, run `48791736117`, completed all eight jobs successfully. #475 current head `e7c3492178c0e204115700fb92ea2a9d59b7cbfa`, run `48794700417`, failed only Java 17 Server unit/auth: `ApiServletIntegratedLimitsTest.packageFileIndexPagesCanonicalReferencesWithCallSitesAndRejectsStaleCursors` expected 409 but got 200; the other seven jobs passed. #477 head `b1f81a102e08267bf797527a787be0eea22474ec`, run `48780466161`, failed Server/full-distribution (`ServerWarUiIT.packagedWarServesAuthenticatedUiAssetsUnderNonRootContext`, Playwright exit 1) and Java 8 CLI/Engine/Worker (`StageTemplateRunnerTest.primitiveArrayElementsAreRedactedWhenEchoedAlone`, expected `false` but got `true` for value `5678`), cancelled frontend, and skipped UI browser acceptance; its other four jobs passed. #476 published head `4cda836ede87a0309184e5f3c0c870be6150221c`, run `48792312558`, completed with Server/full-distribution cancelled and the other seven jobs passing. No manual reruns were started. |
| Stack state | #472, #475, and #477 remain drafts; final #449 approval route and identity wiring are pending. #477 still has merge base `05f535f833e8073bc1b6a30f1d3f3a7eb8e5f89e`, while current #475 is `e7c3492178c0e204115700fb92ea2a9d59b7cbfa`; GitHub compare reports 8 ahead / 6 behind. No integrated Phase 2 candidate exists. #476 remains a review-only draft. |

The PR runs and exact refs were read on 2026-12-11 UTC. A green #476
documentation/fixture run is not candidate product acceptance. The
#472/#475/#477 refs do not form a fully green, current stacked gate; #477 must
be restacked onto current #475 and all required checks must pass.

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

After Jeffrey confirmed the Mac unlocked, the existing WAR was rechecked at
SHA-256 `d280a69cbf44c6464ee45dd14dd7f5ffb4f12d451414baf8c387c2af5c86a74f`
and the candidate source worktree remained at PR #477 head
`b1f81a102e08267bf797527a787be0eea22474ec`; no rebuild was performed. On
2026-12-11 at 21:50 local time, the existing disposable Tomcat was restarted
with its explicit local `ATT_HOME` and `ATT_SERVER_CONFIG` and deployed that
WAR successfully on `127.0.0.1:18080`. Chrome opened the isolated Studio URL,
but returned `ERR_INVALID_AUTH_CREDENTIALS`; the Tomcat access log records a
second `GET /tools/att/ui/` as HTTP `401` at 21:54 local time. There was no
authenticated API request, Debug draft, or refresh. The Mac was locked again
at the browser boundary despite the earlier unlock confirmation. No login
bypass, auth-policy edit, or credential change was attempted. The UI portion
remains blocked pending normal authentication through the synthetic fixture
principal.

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
side and both URLs are `.example.invalid`. The previous evidence JSON's
network, endpoint, Tool, Job, and service-start zero/false fields were
hard-coded by the preparation harness, not instrumented counts. They now read
as explicitly **not measured** with a by-construction basis: this script calls
only local CLI `VALIDATE` and has no service-start operation, network client,
transport counter, Tool caller, or Server Job submission. This does not
establish host-wide network isolation or measure requests at a receiver. The
script deletes its temporary data on exit.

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
missing/expired or changed auth/selection `Unknown`, public redaction and
sensitive-digest behavior, failed-auth global epoch behavior, bounded refresh
coalescing, exact live digest, legacy `draftId`-only submit and zero new-path
dispatch trace, UAT/alternate Config, complete RUN/Quick/Advanced LOAD
regressions, and any positive #449 approval/status verification. These remain
pending and the final #449/#447 gates remain closed.

The six prep invocations are SIT-only. No UAT, alternate Config root, or
per-mutation validation was run. CI does not invoke the fixture smoke; use the
documented rerun and hash/summary comparison procedure in the fixture README.
`recordedCodeCommit` names the original checkout at
`17888c51031c5aa30e63267c2de9f86a796faa8a`; the original capture did not
record whether that checkout was clean, and it does not equal the current
#476 head. New smoke output now records both the source commit and
working-tree cleanliness.

## Checkpoint and rerun boundary

Before this docs-only follow-up, the #476 worktree was clean at published head
`4cda836ede87a0309184e5f3c0c870be6150221c`. The candidate source worktree
remains clean at detached head `b1f81a102e08267bf797527a787be0eea22474ec`;
the deployed WAR hash is recorded above. The isolated evidence directory is
outside both worktrees. This follow-up changes only QA docs, fixture evidence
semantics, and a docs inventory generator; it changes no production code. No
manual CI rerun was requested. The normal branch update will trigger its
ordinary CI run. The paired Phase 1 / Phase 2 comparison remains gated on
explicit Phase 1 acceptance and the final integrated Phase 2 candidate.

When the entry point is available, continue in the existing isolated
environment and record the exact request IDs, HTTP status, redacted principal,
source digest, displayed status, and Job/Schedule counts. If any request is
unavailable, classify that matrix row `BLOCKED`; do not infer a pass from
server startup, fixture validation, or empty counters.

## 2026-12-12 follow-up

#472, #475, and #481 are now merged into `4.7.0` at
`afd3178650f10fd5c8611547ae64ca1ee52f5ad6`. The candidate above came from the
closed #477 draft and is superseded; it is not the integrated candidate.

On Linux x86_64 with OpenJDK 21 and a CLI built from the #476 branch, the six
fixture Package validations were rerun after the Flow and Case fixtures were
renamed to `flow.yaml` and `testcase.yaml`. All six passed with `cases=1`.
The extended run in
[`extended-validation-evidence-2026-12-12.json`](../../tools/ui-acceptance/issue-468/fixtures/extended-validation-evidence-2026-12-12.json)
validated payments under SIT, UAT, and the alternate Config path and applied
each mutation alone. The malformed Config, the unrelated invalid Flow, and a
non-executable Tool script each fail Package validation with the expected
diagnostic codes. Selected CLI validation of the Native Case or Flow is
`BLOCKED`: no supported CLI selector accepts these fixtures.

The authenticated packaged WAR/API/UI matrix was not run in this follow-up,
and no Studio login, Debug draft, refresh, digest, status, approval, or
dispatch was observed. Earlier local Server unit tests that need the Linux
Worker source sandbox failed until `bubblewrap` was installed on this host;
those local failures are not product results. Locally, `mvn -pl att-worker,att-server -am -Dit.test=ServerWarUiIT verify`
passed all 8 `ServerWarUiIT` tests, including
`packagedWarServesAuthenticatedUiAssetsUnderNonRootContext` with
`server-api-smoke.cjs` finding both canonical Source reference links. The WAR
was `att-server-4.6.2.war`, SHA-256
`20d7ef3fdb0d91f6e648b5842cf353947a5ce5ec674f4250f1a96ae258d9679b`, built from the merged branch with the uncommitted
QA doc edits present; fixture and docs changes do not enter the WAR. The
exact-head hosted result is in the PR checks. The identical-length,
preserved-mtime replacement case was not run.

## 2026-12-12 packaged API follow-up

Head `f293cb127246eab1dc3e123f16a580014838a8ad` passed hosted run
[48915469574](https://github.com/jxb8901/temp-driven-api-testing-tool/actions/runs/48915469574),
all eight jobs.

A later local packaged run used a newly built WAR, SHA-256
`9e1692d974ff8ce70f527e2cb2d028b2deadec7da850c36fce981fe67ea6fdfa`,
on Tomcat 10.1.24 at `127.0.0.1:18080` under `/tools/att`. The observations
are in
[`packaged-api-evidence-2026-12-12.json`](../../tools/ui-acceptance/issue-468/fixtures/packaged-api-evidence-2026-12-12.json).
Startup required three disposable setup corrections that the committed
fixtures do not themselves provide: a container BASIC security constraint,
loopback SUT URLs in place of `.example.invalid`, and `ATT_SECRET_` secret
environment variables. After that, a USER principal reached the API and UI.
An ADMIN-only principal was denied operational Package reads. Package, Flow,
Template, and declared LOAD validation passed. Native Case selected
validation returned `ATT-TC-001`, and the Explorer case list was empty.
Debug, RUN, Quick LOAD, and Advanced LOAD drafts were created with
`dispatchable=false`. Unchanged revalidation kept the same `sourceDigest`.
A selected byte edit and an identical-length replacement with preserved mtime
each changed that digest, including before an explicit refresh. Restoring the
original bytes restored the baseline digest. Catalog read did not increment
the loopback mock counters. A client-supplied `liveSourceApproval` was
rejected. A `draftId`-only Debug submit reached `PASS` on the legacy path.

The browser status display, old-epoch barrier, SUT Test action, and paired
comparison were not run. No matrix row is PASS.
