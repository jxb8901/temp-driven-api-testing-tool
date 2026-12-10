# ATT #466 Phase 1C baseline and candidate comparison

Captured 2026-12-10 on JeffreyA, Apple Silicon. Remote `refs/heads/4.7.0` was verified as `780a422c1a2fa3399a790aa7f3de912312cb35c5`. M0 and all stock artifacts came from that exact revision; product metadata is ATT 4.6.2.

The disposable combined candidate is local only: `753ceba9d6253ba3161731defb89e8ce4eb1f169`. It has M0 as its base, Studio PR #469 head `06bbd68390356028af6736d556bd8058360171ec`, and Server/API PR #471 head `4d528abe2af45fe067e48b1b063490c4aa68bdbb`. No combined remote branch or PR was created. The QA branch contains only #466 documentation and harness changes.

## Environment and replay

- macOS 26.1 ARM64, OpenJDK 17.0.21, Maven 3.9.16, Node 26.12.0/npm 11.20.0 for the harness, Chrome 158.0.8127.108, Playwright 1.62.1, stock Tomcat 10.1.24. The Tomcat archive SHA-512 was verified. Both packaged WARs ran under non-root Tomcat on loopback at `/tools/att`; every run used a new H2 fixture with the same synthetic Packages, users, configuration and descriptors. No external service was contacted.
- M0's initial `ATT_MAVEN_THREADS=1 ./build.sh` stopped at the Engine multi-workload sample assertion below. M0 packaging recovery and the integrated candidate build both passed with `ATT_UI_SERVER_PLAYWRIGHT=1 ATT_MAVEN_THREADS=1 ATT_CI_SKIP_COVERED_TESTS=true ./build.sh`. Each packaged-WAR suite ran 8 `ServerWarUiIT` tests with 0 failures, errors or skips; distribution/archive checks completed. Because the build sets `ATT_CI_SKIP_COVERED_TESTS=true`, it does not replace the focused Engine test result below.
- Stock browser runs covered `false`, `central-only`, `package-only` and `true` in both `container` and `local` authentication. Operational smoke ran under container/false and local/true. See the [stock Tomcat harness instructions](../../tools/ui-acceptance/issue-466/README.md) for exact commands, ports and setup.
- The harness uses ordinary ADMIN-only, operator, Package-scoped operator and shared-editor accounts. It observes deep links, UAT, refresh, Workspace changes, HTTP status/request IDs, visible source state, dark theme, capabilities and browser errors. Operational operations use only disposable fixture data.

### Packaging-only build command

```sh
mvn -B -ntp -T 1 -Datt.gitCommit="$(git rev-parse --short HEAD)" \
  -Dmaven.test.skip=true -DskipITs=true -Datt.skipJava8ModuleTests=true \
  -Datt.skipFrontendUnitTests=true -Datt.skipServerUnitTests=true package
```

## M0 results

- The unskipped M0 reactor ran 1,349 Engine tests, with four skipped and one failure: `MultiWorkloadRuntimeTest.coordinatedRunKeepsPerWorkloadSuccessCapsIndependent` expected busy-workload `retainedSuccessCount=2` but got 1 at line 159. The exact focused rerun reproduced it. The cause remains unverified.
- In all 8 auth/flag fixtures, ADMIN-only direct navigation to `#/configuration?tab=source` landed on `#/settings` and Configuration navigation was absent. The same account could read the safe declared Config API (200) but Jobs remained denied (403, `ATT-SERVER-OPERATIONS-REQUIRED`). This is the #462/#464 Shared Configuration UI manifestation.
- In all 8 fixtures, ordinary roles could browse the safe read-only Tool source directly, by UAT link and after refresh. No blank-source or missing-Workspace-package symptom was reproduced. M0 showed no route/workspace context notice when the selected Workspace differed.
- The #462 authoring-fetch symptom did reproduce. Default-Package Tool browsing issued `GET /packages/default/authoring-source` with 403 in both auth modes regardless of flags. Package-scoped `payments` and shared-editor sessions returned 403 with `false` or `central-only`, and 404 with `package-only` or `true`. The safe Tool source still rendered, with no editable source controls or uncaught page errors.
- Container/false and local/true operations both passed Config, Package and Template Validate without adding a Job; RUN and DEBUG draft/admission/result; short LOAD; Schedule preview/create/trigger/result; safe monitoring, validation history, Jobs and Schedule history. Each Job reached PASS. No supported path returned HTTP 409.

### M0 request and Job correlation table

| Operation | Container/false | Local/true |
| --- | --- | --- |
| ADMIN safe declared Config / Jobs | `f8846975-7e31-48f1-81c5-0023dce36b1a` / `a9ab0274-6abc-4ab1-97a2-8c9c66fa4475` | `a6c898ee-df4e-46cb-9f07-02e2837b9266` / `6638f748-0097-45f8-a87e-546d3c4abd28` |
| Default Tool authoring GET | `273b3208-9eca-4ecf-93b2-34eec14be77e` (403) | `58fef77c-9ab0-4800-8661-3107608b14e0` (403) |
| Config Validate request | `15dcc065-14e7-45dd-aeda-9edb552d6375` | `a44dace4-ee0d-435f-a091-917f5f86c84b` |
| RUN / DEBUG / LOAD / Schedule Jobs | `J69F402B93B57409B` / `JBD1E03F1971B4290` / `J1B2DE6C4D84847B4` / `J269952105D3F43FD` | `J8F61E67C69DB4A8B` / `J1A3BB8566A834451` / `J35EE43E60D4A41AE` / `J8C696C162ECE462D` |

The M0 WAR used for the expanded matrix has SHA-256 `5bee6ef196a55fb2a95a746bcbad352620bfbe0de138416587d46420451e5beb`. The candidate WAR SHA-256 is `b263e25de3cc408612c1fd4c5f4d67147478b9cf58c7dedba54f0a71b5317b87`.

## Integrated candidate results

- All 8 candidate auth/flag fixtures passed through the packaged Studio UI. ADMIN-only Shared Configuration deep link remained on Configuration; safe Config, activation status and YAML file catalog returned 200, while Jobs remained 403. `config/config.yaml` rendered dark and read-only, including `environment: SIT`.
- Ordinary users retained safe Package Tool, Manifest, Testdata, SUT Metrics and LOAD catalog reads. Tool source remained visible and read-only on direct, UAT and refresh routes. The UI advertised `sourceEditing=false`; no source editing controls, authoring requests or uncaught browser errors were observed across the 8 fixtures. Switching Workspace to `payments` preserved the deep-linked default Package Tool and displayed “Browsing Package default; Workspace is payments.”
- Each candidate launch emitted both documented deprecation warnings for `server.centralConfigurationEditingEnabled` and `server.packageConfiguration.sourceEditingEnabled`. None of the four legacy flag combinations enabled authoring.
- Container/false and local/true operational smoke passed the same Validate/RUN/DEBUG/short LOAD/Schedule/history checks as M0. There was no 409.
- A separate M0 fixture with four PASS Jobs (RUN, DEBUG, LOAD and Schedule) and one Schedule was then upgraded in place to the candidate WAR and matching Local runtime JAR. Before swap, both Package and Central Runtime Config source-revision identities pointed at the same fixture paths, and the M0 H2 checksum was recorded in a backup. After restart, all four prior Job IDs and the prior Schedule remained in safe history; prior Job detail/result/artifact-status and Schedule detail/occurrence history returned 200. New Validate/RUN/DEBUG/LOAD/Schedule operations also passed. This is a same-product-version 4.6.2 code upgrade on disposable data, not cross-version migration or production upgrade.
- Candidate focused Engine rerun reproduced the exact M0 assertion: 1 test, 1 failure, expected 2 and got 1 at the same line. There are no `att-engine` changes between M0 and candidate. The matching failure is recorded as unresolved/blocked; the causal root was not verified, so this report does not label it a verified same-cause failure.
- The initial candidate harness pass had an observation bug that searched only `main` for the page-level Workspace notice and misread the intended “Workspace is unselected” notice as a missing-source state. The harness now checks main content for source absence and the full visible page for context. Final candidate matrix and upgrade reruns used the corrected harness. An upgrade-harness setup attempt also found omitted Base64 padding in its revision-identity validator; the validator was corrected and the successful rerun used a fresh M0 fixture. These were QA-tool corrections, not product regressions.

## Comparison matrix

| ID | Check | M0 | Integrated candidate | Status / owner |
| --- | --- | --- | --- | --- |
| D01 | Packaged WAR, matching Local runtime and non-root stock Tomcat | Recovery build and all 8 stock fixtures passed | Build and all 8 stock fixtures passed | PASS, #466 |
| F01 | ADMIN-only Shared Configuration navigation and direct YAML | UI redirected to Settings in both auth modes; safe API read worked | Direct Configuration and dark read-only YAML passed; Jobs stayed denied | M0 failure fixed, #464 |
| F02 | Ordinary safe Tool and Package reads | Tool source and listed fixture projections passed | Tool, Manifest, Testdata and catalogs passed | Partial coverage; Visual/Dependencies and additional Package projections remain BLOCKED, #464 |
| F03 | Direct/UAT/refresh, Workspace changes, Registry removal | Source routes passed; no missing-source symptom; no context notice | Source remained visible; context notice shown after Workspace change | Route/context PASS; Registry removal not exercised, BLOCKED, #464 |
| F04 | No authoring requests or edit controls during ordinary browse | Authoring GETs reproduced: 403 default; 403/404 Package scoped | Zero authoring calls/controls; capability false with all flags | M0 failure fixed, #464/#465 |
| F05 | Manifest, Testdata, catalogs, redacted Shared Config and file-expression references | Manifest/Testdata/catalog reads partly covered | Safe YAML and fixture projections passed | Secret-redaction and file-expression cases not in fixture, BLOCKED, #464 |
| F06 | Retired editor controls and legacy flags | Authoring GET symptoms present; no edit controls seen | UI exposes no authoring controls; all flag combinations warn and cannot enable authoring | EXPECTED RETIREMENT, #464/#465 |
| F07 | Retired API/data safety and authorization | No mutation or bypass workflow attempted | Safe role separation, capability and history behavior passed; retired mutation endpoints not invoked | EXPECTED RETIREMENT per [#471](https://github.com/jxb8901/temp-driven-api-testing-tool/pull/471); its API-specific 410 contract is not separately exercised here |
| F08 | Supported external Package and Central Runtime Config update path | Not established | Not exercised because no supported update path exists for transaction-backed Packages or changed Central Runtime Config | BLOCKED release issue; Phase 2/3, #465/#466 |
| R01 | Config/Package/Template Validate and safe diagnostics | PASS, no Job admission | PASS; health, monitoring and validation history remained readable | PASS for tested targets, #466 |
| R02 | RUN and DEBUG through admission and Worker result | PASS | PASS; result and safe Job detail retained | PASS for tested fixture, #466 |
| R03 | Short LOAD, Quick LOAD, reports and long-running workloads | Short LOAD PASS | Short LOAD PASS | Quick LOAD/report lifecycle and soak remain BLOCKED, #466/#463 |
| R04 | Schedule preview/create/trigger/occurrence/history | PASS | PASS; prior occurrence links also survived code upgrade | Schedule edit/source-isolation cases remain BLOCKED, #466 |
| R05 | Existing-data operation, artifacts, reports, CLI, full migration | Basic M0 Jobs/Schedule operations PASS | Prior Jobs, results, artifact-status, Schedule and new operations passed after restart | Tested subset PASS; full migration/CLI/report acceptance remains Phase 5 BLOCKED |
| R06 | Multi-workload success-cap sampler | Focused test failed: expected 2, got 1 | Same assertion failed in unchanged Engine code | BLOCKED; observed same assertion, root cause unverified, #466/Engine |
| K01 | #462 HTTP 409 after validation | Not reproduced by supported operations | Not reproduced by supported operations | No reproduced regression; original cause unverified, #462 |
| K02 | #462 transaction-backed Config activation truth | Fresh fixture active/published revisions matched | Fresh fixture active/published revisions matched; update not attempted | BLOCKED for out-of-band updates; Phase 2/3, #463/#465 |
| K03 | #462 default Package editor/Tool editing | No edit workflow evaluated | No controls or authoring calls in normal browse | EXPECTED RETIREMENT |
| K04 | 24-hour LOAD, full migration and source-lifecycle acceptance | Deferred | Not run | Phase 5 BLOCKED, #463 |

## Gate disposition

PASS, expected retirement, blocked items and the matching Engine assertion are kept separate. No new product regression was reproduced in the final tested paths. The reported #462 authoring-fetch behavior and ADMIN Shared Configuration redirect were reproduced on M0 and cleared in the integrated candidate. The #462 409 and missing-Workspace-source symptoms were not reproduced by these supported fixtures.

The documented deployment limitation remains a release blocker: an out-of-band edit does not replace a transaction-backed Package revision, and copying/restarting does not activate changed Central Runtime Config. There is no supported general update path for these cases until Phase 2/3. No update/bypass workflow was attempted. The 24-hour soak, full migration and Quick LOAD/report lifecycle also remain untested. Phase 1 acceptance is therefore still pending; this report does not declare #466 accepted.
