# ATT #466 Phase 1C baseline and candidate comparison

Captured 2026-12-10 on JeffreyA, Apple Silicon. The remote `refs/heads/4.7.0` was verified independently as `780a422c1a2fa3399a790aa7f3de912312cb35c5` using `git ls-remote origin refs/heads/4.7.0`. M0 was run from a detached checkout and the stock artifacts were built from a separate checkout at that same revision. Product metadata at M0 remains 4.6.2. Candidate SHA, integration branch, applied commits and CI run are pending. GitHub reported #443 and #445 closed and PR #457 open. No changes from #457 were applied for this check.

## Environment and replay

- Recorded environment: macOS 26.1 on ARM64, Homebrew OpenJDK 17.0.21, Maven 3.9.16, Node 26.12.0 and npm 11.20.0 for the harness, Chrome 158.0.8127.108, and Playwright 1.62.1. Maven itself installed the pinned frontend Node 22.22.2 and npm 10.9.0. The project's Maven test Tomcat version is 10.1.24. The additional stock Tomcat run uses the SHA-512 verified 10.1.24 archive from Maven Central, one fresh H2 data directory per authentication and legacy-flag setting, packed WAR, loopback, and context `/tools/att`. The stock runtime is version-matched to the WAR. M0 and candidate use separately generated copies of the same synthetic data.
- Set `JAVA_HOME` to the recorded Java installation. From M0 run `ATT_MAVEN_THREADS=1 ./build.sh`. The initial reactor stopped at Engine Surefire. Run the packaging recovery as `ATT_UI_SERVER_PLAYWRIGHT=1 ATT_MAVEN_THREADS=1 ATT_CI_SKIP_COVERED_TESTS=true ./build.sh`. Keep the original failure and any recovery attempt logs as separate evidence. Independent packaging completed using the command below.
- Browser dependencies are pinned by `tools/ui-acceptance/package-lock.json`. Install with `npm ci --no-audit --no-fund` in that directory. For the project's packaged-WAR suite, set `ATT_UI_SERVER_PLAYWRIGHT=1` when running the Maven verify command. Retain the Failsafe XML, standard output, and browser artifacts. For focused retests, use `mvn -B -ntp -pl att-server -am -Dit.test=ServerWarUiIT -Dfailsafe.failIfNoSpecifiedTests=false -Datt.skipJava8ModuleTests=true -Datt.skipFrontendUnitTests=true -Datt.skipServerUnitTests=true verify` on the pinned revision.
- Follow the [stock Tomcat instructions](../../tools/ui-acceptance/issue-466/README.md) for the separately deployed packed WAR. Compare stock browser route and HTTP observations from each `studio.jsonl`. Record sanitized correlation IDs and causal stages for failures.
- Reuse the repository integration fixtures for RUN, DEBUG, validation, multi-workload LOAD, schedules, and archive checks. The standalone fixture contains two Packages, SIT and UAT, one log-only template, a grouped Tool, generated Testdata, and a short loopback-only LOAD descriptor. It has no external services. Users are ADMIN-only, ordinary operator with default Package, operator whose ID matches the secondary Package, and shared editor. The stock harness browses resources and captures Studio requests. The optional operations smoke submits ordinary requests from the established Studio session, using the disposable Package and H2 store.

```sh
mvn -B -ntp -T 1 -Datt.gitCommit="$(git rev-parse --short HEAD)" \
  -Dmaven.test.skip=true -DskipITs=true -Datt.skipJava8ModuleTests=true \
  -Datt.skipFrontendUnitTests=true -Datt.skipServerUnitTests=true package
```

## M0 evidence recorded

- The initial `build.sh` executed 1,349 Engine tests, with four skipped and one failure in `MultiWorkloadRuntimeTest.coordinatedRunKeepsPerWorkloadSuccessCapsIndependent`. At line 159, `retainedSuccessCount` for the busy workload was 1, below the expected 2. The test's workload-level failure cause remains unverified.
- The explicit packaging-only run completed all ten modules, including frontend typecheck and static bundle, the WAR and the Local, Server and source tarballs. The stock WAR SHA-256 was `a82875ed638b39d9b61f2d5410b46b8149bfb5c1e195f0072a418a54bebf06b8`.
- In both auth modes, an ADMIN-only visit to `#/configuration?tab=source` landed at `#/settings` and the Configuration navigation link was absent. The same account received HTTP 200 for the safe declared Config projection and HTTP 403 `ATT-SERVER-OPERATIONS-REQUIRED` for Jobs. The browser behavior matches the ADMIN-without-operate redirect in `AppShell.tsx`. The safe API route already works for that role. Container correlation IDs were `bad4b460-c13f-4d77-8bdb-ed577ecb334f` (declared Config) and `a5069538-11e9-4876-bd2a-5976b094efa3` (Jobs). Local correlation IDs were `d8243764-e414-452b-8935-1c2f196e405a` and `07fc9531-4674-4b53-908b-8e2721751b5e`. This directly affected check must pass in Phase 1.
- Ordinary Tool browsing reproduced #462's authoring request symptom. With legacy flags false in container mode and true in local mode, opening the default Package Tool Source directly and reloading caused Studio to make authoring-source GETs returning 403 while the safe Tool source rendered. Example correlations are `df14d579-35b1-4480-b33f-ef89a206c245` and `e6e3c3db-a68b-422c-8cbd-7f2776ea373b`. On local mode with the flags true, the owner-named USER and shared editor also generated authoring-source requests returning 404 for the Tool. The safe source rendered for all three USER fixtures. The fixture did not reproduce the reported missing Workspace Package symptom on ordinary Tool direct links, UAT URLs, or reload.
- Standalone Config Validate returned PASS with the Jobs list unchanged in both modes. Ordinary RUN and DEBUG each returned a validated draft (201), an accepted Job (202), and a PASS terminal Job and result. Short LOAD and the manually triggered Schedule occurrence also reached PASS in both modes. There was no 409 admission failure in these paths. See the correlation samples below.
- The archived WAR inventory gate passed at 10,203,754 bytes with zero duplicate classes. The extracted Local distribution reported `ATT V4.6.2`, opened remote CLI help, and validated the shipped default Package: 11 Cases and 21 Tools with PASS.
- Initial harness iterations had an incorrect identity endpoint for container mode and incomplete synthetic descriptor metadata. Corrected stock runs used fresh fixture data. The earlier empty Tool catalogs are fixture errors and provide no #462 evidence.

| Operation | Container mode evidence | Local mode evidence |
| --- | --- | --- |
| Config Validate request | `9de56bd6-6536-410d-aa23-82cfefa8c81f` | `afdee554-9df4-470c-99a8-d933e1ea4ffc` |
| RUN Job | `J488B01F1D1FA4FDE` | `J7D089CE6847D48EB` |
| DEBUG Job | `JF90F9A428A2143C0` | `J9CF6E06A4F434613` |
| LOAD Job | `JEE62908CFD0947F7` | `J4B8AEA1AF762472C` |
| Scheduled occurrence Job | `JDBE54D254E254338` | `JDCDBA7B7546A450B` |

## Comparison matrix

| ID | Check and candidate expectation | M0 | Candidate | Owner and required retest |
| --- | --- | --- | --- | --- |
| D01 | Full distribution, version-matched Worker and packed WAR start at non-root. Repeat in both auth modes. | Packaging and stock deployment passed; full recovery verify pending | Pending integrated SHA | #466, Phase 1 |
| F01 | ADMIN-only Shared Configuration navigation and direct Source view with no Package selected. Existing operational grants remain excluded. | **FAIL** in both modes. Safe read is 200; Studio redirects to Settings. | Pending | #464, Phase 1 blocking |
| F02 | USER/default, former owner and editor see authorized safe Source, Visual, Dependencies and contextual references. | Stock safe grouped Tool Source PASS across USER fixtures. Additional projections pending. | Pending | #464, Phase 1 blocking |
| F03 | Tool and group link, direct route, refresh, SIT/UAT and Package changes, Registry removal. Keep catalog/capability failures separate from Workspace selection symptoms. | Stock direct links, UAT URLs and reload PASS. Reported no-selection state unverified. Registry removal pending. | Pending | #464, Phase 1 blocking |
| F04 | Browse, refresh, deep link, Workspace switch and auth changes cause no authoring requests. Record ordinary UI network observations. | **FAIL**. Ordinary Tool Source load/reload initiated authoring GETs in both modes. | Pending | #464/#465, Phase 1 blocking |
| F05 | Manifest, Testdata preview, LOAD catalog, SUT Metrics, redacted Shared Config and File-expression link inspection. Verify each resource type independently. | Stock Manifest read and local-mode Testdata records returned 200. Additional browser/fixture coverage pending. | Pending | #464, Phase 1 blocking |
| F06 | Retired editor menus, workflow and old URLs. Legacy flags cannot enable authoring. Account for old client contract and sanitized startup warning. | Expected removal if legacy authoring is observed; retirement itself pending | Pending | #464/#465, Phase 1 blocking |
| F07 | Retirement, data safety and authorization evidence from implementation owners. Review capabilities, route inventory and source/history/draft side effects using approved defensive checks. | No active bypass or exploit exercise in this baseline | Pending integrated evidence | #465, Phase 1 blocking |
| F08 | Supported CLI/client and current operator Package/Global Config deployment procedure retained or final production release blocker recorded. | Extracted CLI smoke passed. Document and verify Package and Config deployment path separately. | Pending | #465/#466, Phase 1 handoff to Phase 2/3 if blocked |
| R01 | Standalone Config and selected Flow/Package Validate via Studio and REST, with safe diagnostics and no Job admission. | Standalone Config API PASS in both modes. Selected Flow/Package Studio validation pending WAR suite. | Pending | #466, Phase 1 |
| R02 | Validate to Run Now, completed RUN, DEBUG, real Worker and pinned source. | Stock draft, Job admission and terminal RUN/DEBUG PASS both modes. Worker isolation assertions pending WAR suite. | Pending | #466, Phase 1 |
| R03 | Multi-workload LOAD, Quick LOAD and reports; saved scenario lifecycle across H2 and Worker. | Stock short LOAD PASS both modes. Quick LOAD/archives/saved scenario lifecycle pending WAR suite. | Pending | #466, Phase 1 |
| R04 | Schedule create, preview, edit, manual run, occurrence link, persistence/restart and source isolation. | Stock preview/create/trigger and occurrence result PASS both modes. Restart, edit and job link assertions pending WAR suite. | Pending | #466, Phase 1 |
| R05 | Existing Jobs, artifacts, reports, CLI and operational Settings; populated 4.6.2 upgrade without deleting rows/source. | Pending WAR suites and upgrade | Pending | #466, Phase 1 and Phase 5 full migration |
| R06 | Engine multi-workload sampler, busy workload success cap. | Observed assertion failure in first full M0 build. Cause unverified. | Pending | Engine/LOAD and #466, repeat under equivalent conditions |
| K01 | #462 reported HTTP 409 after successful Validate. Correlate safe stage/code with logs; compare only supported ordinary execution. | Not reproduced by passing supported stock RUN/DEBUG/LOAD and Schedule requests. Original cause unverified. | Pending | #462, Phase 1 diagnostics handoff |
| K02 | #462 truthful legacy Config revision/activation status. Distinguish configured mirror from bound release identity and any diagnostic gap. | Reported, unverified on M0 | Pending | #462, plus #463 Phase 2/3 and #447 for retirement of underlying architecture |
| K03 | #462 default Package editor and Tool editing requests. | Canceled scope, no editing defect assessment | Expected removal per F06/F07 | #463/#464/#465 |
| K04 | No production-scale 24-hour LOAD, full migration, or Option B source-lifecycle acceptance in Phase 1. | Deferred | Phase 5 retest | #463, final release gate |

Direct Phase 1 failures and blockers remain gating. An unaffected known failure requires both exact executions, the same verified causal stage, and no worsened impact. Matching text or HTTP status is insufficient. A failed upstream prerequisite leaves downstream rows BLOCKED, with an explicit owner, impact, rationale and retest. No candidate regression can be classified before the integrated candidate runs. Phase 1 acceptance remains pending.
