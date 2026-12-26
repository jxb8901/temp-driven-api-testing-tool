# Manual migration guide for the 4.8.0 candidate

[繁體中文](migration-4.8.0.zh.md) · [4.8.0 development plan](../system-design/4.8.0-development-plan.md)

**Status:** this guide and its fixtures target the unreleased 4.8.0 candidate. The original Package and workbook stay intact. Work on a separate copy and use a non-production environment.

This guide covers two manual steps:

1. Convert an `att-template/v3.6` definition to an `att-flow/v3.6` definition.
2. Convert an eligible one-Stage Excel/Sidecar group to an `att-testcase/v1` Definition with one fixed Flow.

It documents actual supported behavior; it does not generate a migration or promise an automatic, lossless conversion. The sample Package is sanitized and uses only local file reads and a local per-Case receipt Tool. It makes no real business calls.

## Files in the worked example

The [legacy Package](../../examples/migrations/v4.8.0/legacy-package/) and [Native Package](../../examples/migrations/v4.8.0/native-package/) share the same two-sheet [workbook](../../examples/migrations/v4.8.0/legacy-package/testcase/migration.xlsx), payload, SQL text, Tool scripts and nested Flow. The copies of the workbook are byte-identical. [Runtime config](../../examples/migrations/v4.8.0/runtime/config/config.yaml) is outside both Package roots.

The legacy Sidecar maps the Hong Kong and Overseas sheets to separate groups. Each group has one required Stage. The Template selector cell is a YAML map with the observed keys `ExpectedCtStus`, `cinNo`, and `ExpectedResult`. The two Native Definitions bind those groups to separate canonical Flow IDs and retain the same Case IDs, order, tags and physical workbook rows. The legacy display names are `香港付款樣本` and `海外付款樣本`; the manually authored Native names are `香港付款流程` and `海外付款流程`. Unicode support is retained, while the literal names are intentionally changed.

## Before changing a Package

1. Copy the Package, workbook, Sidecar and runtime config to a separate working area. Keep the original workbook and sidecar byte-for-byte unchanged.
2. Record the original file hashes and modes. Preserve payloads, SQL, Tools, Helper descriptors, Testdata, environment overrides, historical Jobs and external config roots.
3. Keep Package root and runtime-config root distinct. The package-relative resource directories in the config still resolve under the selected Package.
4. Validate the copy using the actual 4.2.11 package before editing. Do not run the fixture against business endpoints.
5. Keep a mapping table from each old Template name/path and workbook group/row to the new Flow ID and qualified Native Case ID.

For the fixture, old Case IDs are `migration.hk.HK01`, `migration.hk.HK02`, `migration.overseas.OS01`, and `migration.overseas.OS02`. The Native Definitions use IDs `migration.hk` and `migration.overseas`; their suffixes produce those same qualified IDs.

## Template to Flow

The fixture maps `templates/LEGACY_HK/template.yaml` to `migration.hk.v1` and `templates/LEGACY_OVERSEAS/template.yaml` to `migration.overseas.v1`. The Native names `香港付款流程` and `海外付款流程` retain Unicode but are not literal copies of the legacy names. Each Flow keeps the ordered file reads, nested Flow and conditional local Tool effect. An `assign` Action initializes `EXEC.VARS.overlayValid`; the following `set` Action checks and asserts the typed status mapping with a two-attempt retry policy, then cleanup and the final log run. Read-only payload and SQL paths are still package-contained.

For a descriptor under `templates/LEGACY_HK/`, `&{./request.yaml}` resolves next to that descriptor and `&{../../sql/lookup.sql}` resolves from the descriptor directory to a file under the Package root. The Flow descriptor under `templates/flows/migration/hk/` uses `&{./request.yaml}` and `&{../../../../sql/lookup.sql}`. Bare locators start at the canonical Package root. Confirm the canonical target of every `./` or `../` reference; a parent path that leaves the Package is rejected.

| Legacy reference | Manual Flow adaptation |
|---|---|
| Template's ordered Actions | Keep their order in the Flow's `actions` map. |
| Template or Stage input | Map the value into the Case's `EXEC.INPUT`; use `EXEC.VARS` for explicitly published mutable state. |
| `META.TEMPLATE.id` | There is no alias. The legacy value can be a Template display name; carry it as an explicit constant or typed input if you need to preserve that text. Use `META.TARGET.id` only when the actual resolved top-level target is intended. These values differ in the worked example. Inside a Flow call, use scoped `META.FLOW.id` for the active Flow. |
| `META.TEMPLATE.path` | No runtime alias. Keep a static package-contained file reference or an explicit authored path value. |
| `CASE.STAGES.*` live Stage state | No live Native Case equivalent. Move required business values into typed Case inputs and use ordinary Action results. Historical Stage records remain historical evidence. |
| Nested Flow | Retain the canonical `use: <flow-id>` call and verify its input and scope. |
| Retry, assertion, continuation and rollback policy | Preserve only the semantics supported by the active Action and resource contract. Do not retry a mutating external Tool unless it is idempotent. DB transaction rollback is resource lifecycle policy; it is not a replacement for compensating an already completed HTTP/MQ/SSH effect. |

Each Flow call gets its own `EXEC.ACTIONS` scope and temporarily publishes `META.FLOW`. `EXEC.VARS` remains shared as specified by the active contract. Do not replace retired Template metadata with a fabricated marker. If an old expression has no equivalent, identify it and decide its manual rewrite before executing.

## One-Stage Excel and Sidecar to Native Case

The Native Case has a fixed Flow binding. In the fixture, the Hong Kong sheet becomes `testcase/hk/testcase.yaml` with `migration.hk.v1`; the Overseas sheet becomes `testcase/overseas/testcase.yaml` with `migration.overseas.v1`. Each definition points at the unchanged workbook and one named sheet.

The Native adapter reads the old Template YAML cell as typed `DATA.selector`. The legacy selector map was overlaid directly into that Stage's `EXEC.INPUT`; the Native Flow reads the same values under `EXEC.INPUT.selector`. This is an intentional, visible mapping:

| Legacy effective Stage input | Native mapped input |
|---|---|
| selector-map `ExpectedCtStus` | `selector.ExpectedCtStus` |
| selector-map `cinNo` | `selector.cinNo` |
| selector-map `ExpectedResult` | `selector.ExpectedResult` |
| Stage `channel`, `enabled`, `payload` | top-level `channel`, `enabled`, `payload` |
| Case `caseName` and expected-value columns | top-level `caseName` and `expected` |

The original legacy loader copies selector-map keys (including `name`) into the Stage Context. Stage `dataColumns` then add Stage values. If a key occurs in both that selector map and the Stage's `dataColumns`, validation rejects the Sidecar; it does not choose a winner. The separate [conflict fixture Package](../../examples/migrations/v4.8.0/legacy-conflict-package/) intentionally maps `ExpectedResult` both ways. Resolve the source explicitly, then write one Native value and one mapping. Do not silently discard either source.

Case-to-Stage duplicates follow a different rule. A Case-level `channel` and `payload` are legal in the workbook; the Stage's same-named `dataColumns` replace them in `EXEC.INPUT` for that Stage, and the Case values are restored after the Stage. The worked fixture deliberately gives them different typed values: Case `channel: "case/HK01"` and `payload: {origin: case, amount: 912}`, versus Stage `channel: local` and `payload: {amount: 12, enabled: true, note: null}`. `caseChannelSource` and `casePayloadSource` keep the original Case values available to compare. The Legacy tool argument and `effectiveChannel`/`effectivePayload` log must show the Stage values. The Native Definition maps the same columns to `caseChannelSource`/`casePayloadSource` and maps the Stage columns to `channel`/`payload`; this is the explicit manual choice that preserves both source values and the legacy effective winner.

Use `(yaml)` on Excel columns that carry maps, lists, booleans, numbers or explicit nulls. Compare both value and presence. The fixture includes a nested explicit null and another row where the optional key is absent. Its `ScalarNull(yaml)` cell contains the YAML null token `~`; a separate mapped `BlankScalar` cell is blank. In both pinned packages, the literal text `null` is normalized as a blank marker before YAML parsing, so that spelling becomes a present String `""`. The `~` token reaches the YAML parser: the 4.2.11 Legacy loader converts a parsed scalar null document to a present String `""`, while Native preserves it as a present null. A blank mapped cell is present as String `""` in both. Nested `note: null` and an absent nested `note` remain distinct in both paths.

| Source cell | Pinned 4.2.11 Legacy effective value | Native effective value | Manual decision |
|---|---|---|---|
| mapped blank cell | present String `""` | present String `""` | No change. |
| `(yaml)` cell containing literal text `null` | present String `""` | present String `""` | The shared blank-marker normalization runs before YAML parsing. |
| `(yaml)` cell containing YAML null token `~` | present String `""` | present null | This fixture records the changed meaning. To preserve old effective behavior in a separate working copy, map an authored blank cell to the Native input; keep the original workbook unchanged and record that extra mapping. |
| nested `note: null` | present null | present null | Preserve as typed null. |
| nested `note` omitted | absent | absent | Preserve absence; do not insert null. |

Keep one Native Definition per eligible sheet/group and one Flow per Definition. If rows within one group select different Templates, split them into separate reviewed Definitions only when their identities, tags, order and provenance can be mapped without loss. If that cannot be shown, mark the group unsupported. Multi-Stage execution and mixed-Flow execution inside one Definition are not represented by this contract.

The Native definition keeps the workbook as a read-only Excel Data Source and records the worksheet and one-based physical source row in Case provenance. Original-workbook result writing, layout/formula preservation and report equivalence are deferred to 4.8.2. Do not add `report.template: sourceWorkbook` or write into the source workbook as part of this migration.

### Direct Flow smoke

`migration.hk.v1` and `migration.overseas.v1` are migrated Case flows: their `recordEffect` call reads `META.SOURCE.caseId`. Do not call either unchanged as a standalone target or in LOAD, where there is no Native Case source identity. The Native Package therefore includes a separate no-resource `migration.direct.v1` smoke Flow with typed input fixture `templates/flows/migration/direct/debug.yaml` and `load/migration-direct.yaml`. It exercises only a log Action, so RUN, DEBUG and the bounded one-user/one-second LOAD make no external calls.

Set ATT_PACKAGE_ROOT and the external --config path. Validate, RUN and DEBUG use the canonical Flow ID. Validate also accepts the previous encoded resource ID.

```sh
"$ATT_HOME/att.sh" validate flow migration.direct.v1 \
  --config "$RUNTIME_ROOT/config/config.yaml" --env SIT --format json
```

The following actual candidate commands each returned PASS. The RUN/DEBUG log showed `label: run-debug-load-smoke`, integer `count: 3`, boolean `enabled: true`, and present `optional: null`. The authored LOAD scenario used one VU for one second with a fixed 100 ms think time; its result was PASS with 9/9 iterations successful and no failures:

```sh
"$ATT_HOME/att.sh" run flow migration.direct.v1 \
  --config "$RUNTIME_ROOT/config/config.yaml" --env SIT \
  --input "$ATT_PACKAGE_ROOT/templates/flows/migration/direct/debug.yaml" \
  --run-id migration-direct-run --format json
"$ATT_HOME/att.sh" debug flow migration.direct.v1 \
  --config "$RUNTIME_ROOT/config/config.yaml" --env SIT \
  --input "$ATT_PACKAGE_ROOT/templates/flows/migration/direct/debug.yaml" \
  --debug-id migration-direct-debug --format json
"$ATT_HOME/att.sh" load load/migration-direct.yaml \
  --config "$RUNTIME_ROOT/config/config.yaml" --env SIT --format json
```

This is a manually authored compatible Flow smoke, not a conversion of Template Debug input or a migration of existing LOAD scenarios. LOAD uses `att-load/v1.9` and the existing scheduler.

## Validate and run the copies

The runtime config path below is absolute and remains outside the Package root at `$RUNTIME_ROOT/config/config.yaml`. Set `ATT_HOME` to the extracted package being tested, `ATT_PACKAGE_ROOT` to the corresponding Package copy, and `RUNTIME_ROOT` to the parent of the external `config/` directory.

For the fixed 4.2.11 baseline:

```sh
export ATT_HOME=/path/to/att-4.2.11-local
export ATT_PACKAGE_ROOT=/path/to/legacy-package-copy
"$ATT_HOME/att.sh" validate --config "$RUNTIME_ROOT/config/config.yaml" --env SIT --package
"$ATT_HOME/att.sh" run --config "$RUNTIME_ROOT/config/config.yaml" --env SIT \
  --suite testcase/migration.xlsx --format json
```

Use the same external config path and the Native Package copy. Check for 4.8.0-rc.1 with att.sh version. The earlier paired results below used a development build labeled 4.2.11.

```sh
export ATT_HOME=/path/to/candidate-local-package
export ATT_PACKAGE_ROOT=/path/to/native-package-copy
"$ATT_HOME/att.sh" validate suite testcase/hk/testcase.yaml \
  --config "$RUNTIME_ROOT/config/config.yaml" --env SIT --case migration.hk.HK01 --format json
"$ATT_HOME/att.sh" run suite testcase/hk/testcase.yaml \
  --config "$RUNTIME_ROOT/config/config.yaml" --env SIT \
  --case migration.hk.HK02 --case migration.hk.HK01 --format json
"$ATT_HOME/att.sh" run suite testcase/overseas/testcase.yaml \
  --config "$RUNTIME_ROOT/config/config.yaml" --env SIT --format json
```

Repeated Native selectors retain source order. Compare the legacy and Native cases by qualified ID, source sheet/row, tags, mapped typed inputs, ordered Actions, nested Flow output, assertions, final status and controlled Tool output. Ignore generated Run/Execution IDs and timing. The `set` Action assertion has a two-attempt `retryOn: [ASSERTION]` policy, but it passes on the first attempt; the existing `FlowRuntimeTest` covers an actual retry. Enabled rows create and then remove a receipt under that Case's output directory; disabled rows skip both Tool actions. This demonstrates compensating cleanup for the controlled local effect, not a DB transaction rollback or compensation for an external service. Confirm receipt cleanup and the per-Case Action result in the emitted artifacts. If an execution fails before cleanup, remove only the fixture receipt from that disposable test output, then investigate.

For Server/Worker, register the copied Package under a test Package ID and run the same Native validation and selected/suite RUN through the packaged Server URL:

```sh
"$ATT_HOME/att.sh" validate suite testcase/hk/testcase.yaml \
  --server <test-server-profile> --package migration --env SIT \
  --case migration.hk.HK01 --format json
"$ATT_HOME/att.sh" run suite testcase/hk/testcase.yaml \
  --server <test-server-profile> --package migration --env SIT \
  --case migration.hk.HK02 --case migration.hk.HK01 --format json
```

Validate each sheet group separately. Compare Server Job artifacts with Local per-Case results; use only the controlled Tool and file fixtures. Do not point the fixture at a live service. The config file is external to the Package and was loaded by Local and Server. This fixture does not contain a DB/MQ/HTTP/SSH Helper descriptor relative to the shared config root; descriptor-path resolution for such external helpers remains untested and must be checked against the active helper contract before migration.

## Negative checks and rollback

- Validate the separate conflict fixture Package. Validation must identify the duplicate selector-map/Stage-column key and must not invoke either fixture Tool.
- Validate the Native empty-source fixture and select an unknown Case ID. Both must fail before any Case Action or Tool effect.
- The [deliberately invalid multi-Stage/mixed-Flow fixture](../../examples/migrations/v4.8.0/native-package/testcase/invalid-multi-stage/testcase.yaml) puts two Flow IDs and a Stage list in one Definition. Native validation rejects it before Actions. Split the source into separate Definitions only after you can account for every Case; no row may disappear from the mapping table.
- Keep the source Package, workbook, Sidecar and original config unchanged. Roll back by discarding the working copy and returning to that preserved source. For a later deployed change, restore the previous package/config from the deployment's own backup procedure.
- Reconfigure old schedules and LOAD targets manually after review; this guide does not migrate them. Review historic Job evidence separately.

### Server cutover and rollback

Stop new submissions and pause schedules before taking a consistent backup. Drain queued and running Jobs or cancel them and verify Worker cleanup. Save the Server store, artifacts, package, external configuration and matching binaries together. Test restoration on an isolated copy with dispatch disabled.

After restart, check authorized history and artifacts separately from replay. Keep old Template and workbook Jobs read-only. Verify affected schedules remain paused across a second restart. For file-backed LOAD, check every workload and mix member against the original definition, especially when the stored target preview is missing or truncated. Keep uncertain schedules disabled. Recreate reviewed Flow or Tool schedules manually and check their first controlled execution. Native Case supports validation and RUN only. For rollback, stop dispatch again and restore the matching backup set before resuming traffic.

## Evidence and known boundaries

### Pinned artifacts and build

The 4.2.11 baseline is commit `fa0f01dd6e66b6f3b23ba3628ace41fe3da402df`, release CI run [#2299](https://github.com/jxb8901/temp-driven-api-testing-tool/actions/runs/51590351048). Its package provenance and checksums are recorded in the [#524 baseline](../system-design/issue-524-flow-baseline.zh.md). The 4.8.0 development candidate package is from commit `e139abcf0af58c5d42288fdb4ed9b253b6df2d73`. Its source tree hash `830ac758d4646b5112b74c6d0db42bc201bcd5e5` matches the merged `release/v4.8.0` commit `fd68f3dbd052b31da7846565b888b0dd87c77120`.

Candidate CI run [#2310](https://github.com/jxb8901/temp-driven-api-testing-tool/actions/runs/51752268583) completed all eight jobs successfully. The assembled package step ran `ATT_CI_SKIP_COVERED_TESTS=true ATT_UI_SERVER_PLAYWRIGHT=1 ./build.sh`; it uploaded `att-release-packages-51752268583-1` with SHA-256 `33eaddd93d6bfc07b9ca37e6679152120bad01dfc54a66c38896b0302be7eff7`. The packaged runtime still reports version `4.2.11` and commit `e139abc`; it is not the final versioned release archive.

| Artifact | SHA-256 |
| --- | --- |
| 4.2.11 Local JAR | `b5a2838e0db084c4e98839da4b1228bb5bc4354beb19590a10794622a25ac935` |
| 4.2.11 Server WAR | `8ef72c31e67ffe71398e65845d72ea5a3cbdd0f8183a76d7f36977371d234110` |
| Candidate Local JAR | `ebf5f625711b14bb9f198771ce8cb5a334b327f566ba78fd30949379974d0163` |
| Candidate Server WAR | `105cea31b1324a9b779adfa039cefbd7d4acad79195c9d2e638dea4dc43166aa` |
| Shared source workbook copies | `fc41ffb633182207019656c5eafd4a1b35acdeeaffbf1439830cb0b052951760` |

Packaged Local commands used `att.sh validate --config <external-config> --env SIT --package`, then `att.sh run --config <external-config> --env SIT --suite testcase/migration.xlsx --format json`. The Native package used `att.sh validate suite testcase/hk/testcase.yaml` and `att.sh run suite <definition> --case <id> ... --format json`. The external test runtime was OpenJDK `17.0.21.0.3`; Server and Worker used Tomcat `10.1.24` and matching Local archives.

The paired run copied the fixture inputs before execution and compared their SHA-256 and POSIX modes after Local and Server/Worker runs. Each listed file had an unchanged digest and mode in its source and test copy:

| Protected input | SHA-256 | Mode before → after |
|---|---|---|
| `legacy-package/testcase/migration.xlsx` (same bytes in Native copy) | `fc41ffb633182207019656c5eafd4a1b35acdeeaffbf1439830cb0b052951760` | `0644 → 0644` |
| `legacy-package/testcase/migration.yaml` | `3a3491a6fa1eddedf2dbae9f46748df8ca08fefec98555d97b99d5b00d533a2c` | `0644 → 0644` |
| `legacy-package/testcase/migration.xml` | `2df3f67295f5cc6b05470323c65192d727ec8af8784f2b6d802aa90819e9b619` | `0600 → 0600` |
| `legacy-package/templates/LEGACY_HK/template.yaml` | `4edaa0078c0eaa400546f5ac2349f0a1342fc3d7fb0bcc137e14ec5e87bdc78b` | `0644 → 0644` |
| `legacy-package/templates/LEGACY_OVERSEAS/template.yaml` | `d24e7b9547509d94ab11d976a0a61e57ff7d00b3b62a49889163d7d358c95e99` | `0644 → 0644` |
| `legacy-package/tools/record-effect.sh` (same bytes in Native copy) | `05455d918839a58fc31f08bcf21cd81d4746759594dddeba83e0e8cf661a5f37` | `0755 → 0755` |
| `native-package/testcase/hk/testcase.yaml` | `4f304e7814a34988837c7b944113b3a027774200b3073854bedbde56f80a78d3` | `0644 → 0644` |
| `native-package/templates/flows/migration/hk/flow.yaml` | `a72d53bfce74c12dd610e677379ba4ed12d48541b8e8a4c9e1411510ed4af36b` | `0644 → 0644` |
| `runtime/config/config.yaml` (outside both Packages) | `d2c33e9fb144ae213bbce6f57ee75463cfd4de37d8adc2c56a8e73326129330f` | `0644 → 0644` |

### Paired Local and Server/Worker results

The baseline package validation passed after separating the negative fixture. The legacy workbook run returned 4/4 PASS for `migration.hk.HK01`, `migration.hk.HK02`, `migration.overseas.OS01`, and `migration.overseas.OS02`, with physical rows 2, 3, 2, and 3. The separate conflict Package failed validation with `ATT-STG-001` for duplicate `ExpectedResult`; validation did not run fixture Tools.

The Native Local package passed selected validation and RUN for each sheet group (2/2 PASS per group), plus a single `migration.hk.HK01` run (1/1 PASS). Case selectors submitted in reverse order still returned the source row order. Server/Worker used a registered `migration` Package and the packaged WAR API: baseline legacy suite validation and RUN returned the same four IDs and rows (4/4 PASS); candidate Native suite validation and RUN returned each sheet's two IDs and rows (2/2 PASS per group), plus a single HK01 run (1/1 PASS). The Server jobs returned per-Case artifacts with matching IDs and physical rows. Each enabled Case completed both the controlled receipt write and cleanup; no receipt file remained in the artifacts.

The paired output verifies the legal Case-to-Stage override with different values at every layer. The expected Stage values below match the emitted Legacy and Native values. Both Local and Server/Worker artifacts retain the Case source values, show the Stage values as effective, and return PASS. The observed Action order is `readRequest → readSql → nestedInspection → recordEffect → initializeOverlay → verifyOverlay → cleanupEffect → summarize`; for disabled rows, `recordEffect` and `cleanupEffect` are SKIPPED in that position. For every enabled row, the Tool output includes the actual qualified Case ID and effective channel. `verifyOverlay` passed on the first attempt for all four rows.

| Case (physical row) | Case-level source retained | Effective Stage input | Tool and assertion evidence |
|---|---|---|---|
| `migration.hk.HK01` (Hong Kong, 2) | `channel=case/HK01`; `payload={origin: case, amount: 912}` | `channel=local`; `payload={amount: 12, enabled: true, note: null}` | `recorded: migration.hk.HK01\tlocal`; `verifyOverlay` PASS; cleanup `removed: true`; Case PASS |
| `migration.hk.HK02` (Hong Kong, 3) | `channel=case/HK02`; `payload={origin: case, amount: 930}` | `channel=local`; `payload={amount: 30, enabled: false}` | Tool and cleanup SKIPPED by `enabled=false`; `verifyOverlay` PASS; Case PASS |
| `migration.overseas.OS01` (Overseas, 2) | `channel=case/OS01`; `payload={origin: case, amount: 808}` | `channel=remote`; `payload={amount: 8, enabled: true, nested: {flag: false}}` | `recorded: migration.overseas.OS01\tremote`; `verifyOverlay` PASS; cleanup `removed: true`; Case PASS |
| `migration.overseas.OS02` (Overseas, 3) | `channel=case/OS02`; `payload={origin: case, amount: 819}` | `channel=remote`; `payload={amount: 19, enabled: false}` | Tool and cleanup SKIPPED by `enabled=false`; `verifyOverlay` PASS; Case PASS |

For the scalar fixture, the `~` cell was present as String `""` in Legacy and present null in Native; the mapped blank cell was present as String `""` in both. The nested explicit null and absent nested key also matched. The configured external runtime config was loaded from outside each Package root. No Helper descriptor relative to that shared config root was included, so external relative Helper-path resolution remains untested.

Server requests used `http://127.0.0.1:<ephemeral-port>/tools/att/api/v1`. The exact `POST /validation` JSON bodies were:

```jsonl
{"packageId":"migration","environment":"SIT","command":"validate","targetKind":"package"}
{"packageId":"migration","environment":"SIT","command":"validate","targetKind":"suite","target":"testcase/hk/testcase.yaml","caseIds":["migration.hk.HK02","migration.hk.HK01"]}
{"packageId":"migration","environment":"SIT","command":"validate","targetKind":"suite","target":"testcase/overseas/testcase.yaml","caseIds":["migration.overseas.OS02","migration.overseas.OS01"]}
{"packageId":"migration","environment":"SIT","command":"validate","targetKind":"suite","target":"testcase/hk/testcase.yaml","caseIds":["migration.hk.HK01"]}
```

The exact `POST /drafts/run` bodies, in baseline, HK batch, Overseas batch, and HK01 single order, were:

```jsonl
{"schemaVersion":"att-execution/v1","executionType":"run","packageId":"migration","environment":"SIT","selection":{"suites":["testcase/migration.xlsx"],"caseIds":["migration.overseas.OS02","migration.overseas.OS01","migration.hk.HK02","migration.hk.HK01"]},"options":{"debug":false,"failFast":false}}
{"schemaVersion":"att-execution/v1","executionType":"run","packageId":"migration","environment":"SIT","selection":{"suites":["testcase/hk/testcase.yaml"],"caseIds":["migration.hk.HK02","migration.hk.HK01"]},"options":{"debug":false,"failFast":false}}
{"schemaVersion":"att-execution/v1","executionType":"run","packageId":"migration","environment":"SIT","selection":{"suites":["testcase/overseas/testcase.yaml"],"caseIds":["migration.overseas.OS02","migration.overseas.OS01"]},"options":{"debug":false,"failFast":false}}
{"schemaVersion":"att-execution/v1","executionType":"run","packageId":"migration","environment":"SIT","selection":{"suites":["testcase/hk/testcase.yaml"],"caseIds":["migration.hk.HK01"]},"options":{"debug":false,"failFast":false}}
```

Each draft was started with `POST /jobs/run` body `{"packageId":"migration","draftId":"<Draft ID in the table>"}`.

| Packaged Server/Worker run | Draft ID | Job ID | Returned Cases / rows | Artifact archive |
|---|---|---|---|---|
| 4.2.11 Legacy all | `R6713A9517EF54EA59D25EC1633E3F23B` | `J43D913F00B174ED4` | HK01/2, HK02/3, OS01/2, OS02/3 — 4/4 PASS | `/private/tmp/att-526-536-pair-review-20261226/baseline-legacy-all-artifacts.zip` |
| Candidate Native HK | `R50982FFE353C41DBAEED031D0FDEBBE5` | `J2EE6F58854CC43FF` | HK01/2, HK02/3 — 2/2 PASS | `/private/tmp/att-526-536-pair-review-20261226/candidate-native-hk-artifacts.zip` |
| Candidate Native Overseas | `R9A5210B0306B4A3498E1B82BB02B9025` | `J71A112125CB94732` | OS01/2, OS02/3 — 2/2 PASS | `/private/tmp/att-526-536-pair-review-20261226/candidate-native-overseas-artifacts.zip` |
| Candidate Native HK01 single | `R22EC856F4A274869B1D4EDB6D385187A` | `J05672F2458DF4C38` | HK01/2 — 1/1 PASS | `/private/tmp/att-526-536-pair-review-20261226/candidate-native-single-hk-artifacts.zip` |

The workbook SHA-256 is identical in the baseline and Native Packages. `ExpectedCtStus`, `cinNo`, `ExpectedResult`, typed nested values, tags and sheet/row provenance were compared. HK01 retained an explicit nested `note: null`; Overseas OS01 retained the absent `note` key. Empty Native input, unknown Case selection, and the invalid multi-Stage/mixed-Flow Definition failed before RUN dispatch. Server validation rejected these inputs without starting an execution Worker.

### Intentional evidence changes and limits

The paired output shows real metadata differences that a manual migration must handle. Legacy `${META.TEMPLATE.id}` prints the Template display name `香港付款樣本`; Native `${META.TARGET.id}` prints `migration.hk.v1`. In the nested Flow, `META.FLOW.id` remains `migration.inspect.v1`, while `META.FLOW.depth` changes from 1 to 2 and `META.TARGET.id` changes from the Case ID to the fixed Flow ID. Do not substitute `META.TARGET.id` when the old Template name is required. Legacy `workbookId` is `migration` and group `hk`; Native provenance keeps the qualified ID and physical row but reports the Definition ID as the group and has no workbook ID. These are explicit mapping differences, not a claim of byte-for-byte result parity.

The initial paired migration gate required before #527 is complete on the pinned 4.2.11 baseline and packaged `e139abc` candidate recorded above; direct Flow validation, RUN, DEBUG and bounded LOAD are also run from this guide's Native Package. The separate #528/#529 work must rebuild the final release candidate and rerun the paired comparison; that future release check is not a blocker to #527. The retained packaged #535 smoke on the same candidate source tree also passed direct Flow and Tool DEBUG/RUN/LOAD. Its LOAD result and report passed, while the archive summary recorded one omitted unsupported-type artifact; it does not prove complete artifact equivalence. This guide does not claim full package equivalence, a build from the documentation branch, final #528/#529 candidate verification, or checks against real DB/MQ/HTTP/SSH services.
