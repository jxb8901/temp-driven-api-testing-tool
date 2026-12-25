# Manual migration guide for the 4.8.0 candidate

[繁體中文](migration-4.8.0.zh.md) · [4.8.0 development plan](../system-design/4.8.0-development-plan.md)

**Status:** this guide and its fixtures target the unreleased 4.8.0 candidate. The original Package and workbook stay intact. Work on a separate copy and use a non-production environment.

This guide covers two manual steps:

1. Convert an `att-template/v3.6` definition to an `att-flow/v3.6` definition.
2. Convert an eligible one-Stage Excel/Sidecar group to an `att-testcase/v1` Definition with one fixed Flow.

It documents actual supported behavior; it does not generate a migration or promise an automatic, lossless conversion. The sample Package is sanitized and uses only local file reads and a local per-Case receipt Tool. It makes no real business calls.

## Files in the worked example

The [legacy Package](../../examples/migrations/v4.8.0/legacy-package/) and [Native Package](../../examples/migrations/v4.8.0/native-package/) share the same two-sheet [workbook](../../examples/migrations/v4.8.0/legacy-package/testcase/migration.xlsx), payload, SQL text, Tool scripts and nested Flow. The copies of the workbook are byte-identical. [Runtime config](../../examples/migrations/v4.8.0/runtime/config.yaml) is outside both Package roots.

The legacy Sidecar maps the Hong Kong and Overseas sheets to separate groups. Each group has one required Stage. The Template selector cell is a YAML map with the observed keys `ExpectedCtStus`, `cinNo`, and `ExpectedResult`. The two Native Definitions bind those groups to separate canonical Flow IDs and retain the same Case IDs, order, tags and physical workbook rows.

## Before changing a Package

1. Copy the Package, workbook, Sidecar and runtime config to a separate working area. Keep the original workbook and sidecar byte-for-byte unchanged.
2. Record the original file hashes and modes. Preserve payloads, SQL, Tools, Helper descriptors, Testdata, environment overrides, historical Jobs and external config roots.
3. Keep Package root and runtime-config root distinct. The package-relative resource directories in the config still resolve under the selected Package.
4. Validate the copy using the actual 4.2.11 package before editing. Do not run the fixture against business endpoints.
5. Keep a mapping table from each old Template name/path and workbook group/row to the new Flow ID and qualified Native Case ID.

For the fixture, old Case IDs are `migration.hk.HK01`, `migration.hk.HK02`, `migration.overseas.OS01`, and `migration.overseas.OS02`. The Native Definitions use IDs `migration.hk` and `migration.overseas`; their suffixes produce those same qualified IDs.

## Template to Flow

The fixture maps `templates/LEGACY_HK/template.yaml` to `migration.hk.v1` and `templates/LEGACY_OVERSEAS/template.yaml` to `migration.overseas.v1`. Their Unicode display names are preserved. Each Flow keeps the ordered file reads, nested Flow and conditional local Tool effect. An `assign` Action initializes `EXEC.VARS.overlayValid`; the following `set` Action checks and asserts the typed status mapping with a two-attempt retry policy, then cleanup and the final log run. Read-only payload and SQL paths are still package-contained.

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

Use `(yaml)` on Excel columns that carry maps, lists, booleans, numbers or explicit nulls. Compare both value and presence. The fixture includes a nested explicit null and another row where the optional key is absent. If the legacy loader normalizes a value differently, stop and record the difference for a manual decision; do not claim parity from matching display text.

Keep one Native Definition per eligible sheet/group and one Flow per Definition. If rows within one group select different Templates, split them into separate reviewed Definitions only when their identities, tags, order and provenance can be mapped without loss. If that cannot be shown, mark the group unsupported. Multi-Stage execution and mixed-Flow execution inside one Definition are not represented by this contract.

The Native definition keeps the workbook as a read-only Excel Data Source and records the worksheet and one-based physical source row in Case provenance. Original-workbook result writing, layout/formula preservation and report equivalence are deferred to 4.8.2. Do not add `report.template: sourceWorkbook` or write into the source workbook as part of this migration.

## Validate and run the copies

The runtime config path below is absolute and remains outside the Package root. Set `ATT_HOME` to the extracted package being tested and `ATT_PACKAGE_ROOT` to the corresponding Package copy.

For the fixed 4.2.11 baseline:

```sh
export ATT_HOME=/path/to/att-4.2.11-local
export ATT_PACKAGE_ROOT=/path/to/legacy-package-copy
"$ATT_HOME/att.sh" validate --config /path/to/runtime/config.yaml --env SIT --package
"$ATT_HOME/att.sh" run --config /path/to/runtime/config.yaml --env SIT \
  --suite testcase/migration.xlsx --format json
```

For a packaged 4.8.0 candidate, use the same external config path and the Native Package copy. The current development build still carries its 4.2.11 package label; use the exact candidate package produced from the release branch:

```sh
export ATT_HOME=/path/to/candidate-local-package
export ATT_PACKAGE_ROOT=/path/to/native-package-copy
"$ATT_HOME/att.sh" validate suite testcase/hk/testcase.yaml \
  --config /path/to/runtime/config.yaml --env SIT --case migration.hk.HK01 --format json
"$ATT_HOME/att.sh" run suite testcase/hk/testcase.yaml \
  --config /path/to/runtime/config.yaml --env SIT \
  --case migration.hk.HK02 --case migration.hk.HK01 --format json
"$ATT_HOME/att.sh" run suite testcase/overseas/testcase.yaml \
  --config /path/to/runtime/config.yaml --env SIT --format json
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

Validate each sheet group separately. Compare Server Job artifacts with Local per-Case results; use only the controlled Tool and file fixtures. Do not point the fixture at a live service.

## Negative checks and rollback

- Validate the separate conflict fixture Package. Validation must identify the duplicate selector-map/Stage-column key and must not invoke either fixture Tool.
- Validate the Native empty-source fixture and select an unknown Case ID. Both must fail before any Case Action or Tool effect.
- The [deliberately invalid multi-Stage/mixed-Flow fixture](../../examples/migrations/v4.8.0/native-package/testcase/invalid-multi-stage/testcase.yaml) puts two Flow IDs and a Stage list in one Definition. Native validation rejects it before Actions. Split the source into separate Definitions only after you can account for every Case; no row may disappear from the mapping table.
- Keep the source Package, workbook, Sidecar and original config unchanged. Roll back by discarding the working copy and returning to that preserved source. For a later deployed change, restore the previous package/config from the deployment's own backup procedure.
- Reconfigure old schedules and LOAD targets manually after review; this guide does not migrate them. Review historic Job evidence separately.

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
| Shared source workbook copies | `f000c04a6ca98105cffbc1b3477941a6254df82c6371761d2d0c4939fcf10090` |

Packaged Local commands used `att.sh validate --config <external-config> --env SIT --package`, then `att.sh run --config <external-config> --env SIT --suite testcase/migration.xlsx --format json`. The Native package used `att.sh validate suite testcase/hk/testcase.yaml` and `att.sh run suite <definition> --case <id> ... --format json`. The external test runtime was OpenJDK `17.0.21.0.3`; Server and Worker used Tomcat `10.1.24` and matching Local archives.

### Paired Local and Server/Worker results

The baseline package validation passed after separating the negative fixture. The legacy workbook run returned 4/4 PASS for `migration.hk.HK01`, `migration.hk.HK02`, `migration.overseas.OS01`, and `migration.overseas.OS02`, with physical rows 2, 3, 2, and 3. The separate conflict Package failed validation with `ATT-STG-001` for duplicate `ExpectedResult`; validation did not run fixture Tools.

The Native Local package passed selected validation and RUN for each sheet group (2/2 PASS per group), plus a single `migration.hk.HK01` run (1/1 PASS). Case selectors submitted in reverse order still returned the source row order. Server/Worker used a registered `migration` Package and the packaged WAR API: baseline legacy suite validation and RUN returned the same four IDs and rows (4/4 PASS); candidate Native suite validation and RUN returned each sheet's two IDs and rows (2/2 PASS per group), plus a single HK01 run (1/1 PASS). The Server jobs returned per-Case artifacts with matching IDs and physical rows. Each enabled Case completed both the controlled receipt write and cleanup; no receipt file remained in the artifacts.

The workbook SHA-256 is identical in the baseline and Native Packages. `ExpectedCtStus`, `cinNo`, `ExpectedResult`, typed nested values, tags and sheet/row provenance were compared. HK01 retained an explicit nested `note: null`; Overseas OS01 retained the absent `note` key. Empty Native input, unknown Case selection, and the invalid multi-Stage/mixed-Flow Definition failed before RUN dispatch. Server validation rejected these inputs without starting an execution Worker.

### Intentional evidence changes and limits

The paired output shows real metadata differences that a manual migration must handle. Legacy `${META.TEMPLATE.id}` prints the Template display name `香港付款樣本`; Native `${META.TARGET.id}` prints `migration.hk.v1`. In the nested Flow, `META.FLOW.id` remains `migration.inspect.v1`, while `META.FLOW.depth` changes from 1 to 2 and `META.TARGET.id` changes from the Case ID to the fixed Flow ID. Do not substitute `META.TARGET.id` when the old Template name is required. Legacy `workbookId` is `migration` and group `hk`; Native provenance keeps the qualified ID and physical row but reports the Definition ID as the group and has no workbook ID. These are explicit mapping differences, not a claim of byte-for-byte result parity.

The retained packaged #535 smoke on this same candidate source tree also passed direct Flow and Tool DEBUG/RUN/LOAD. Its LOAD result and report passed, while the archive summary recorded one omitted unsupported-type artifact; it does not prove complete artifact equivalence. This guide does not claim full package equivalence, a build from the documentation branch, final #528/#529 candidate verification, or checks against real DB/MQ/HTTP/SSH services. Rebuild the final candidate and rerun the paired comparison for #528/#529.
