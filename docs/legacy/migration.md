# Legacy Package migration

The Native Case model and existing Package execution can coexist while a Package is migrated.

## Offline migrate CLI (MVP)

Issue [#511](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/511) ships a Package-scoped offline converter for **single-stage** Legacy Excel Testcases:

```sh
./att.sh migrate --package <id> --dry-run
./att.sh migrate --package <id> --output /tmp/<id>-migrated
```

Optional flags: `--format human|json`, `--config`, `--quiet`, `--verbose`.

`--package <id>` resolves `ATT_HOME/packages/<id>`. Dry-run is read-only and still blocks on statically detectable Native Excel / sourceWorkbook incompatibilities (for example numeric Case ID cells or formula-bearing result columns). Writes go only to a nonexistent `--output` directory via a same-parent staged directory move (must not overlap the source). Eligible suites become `att-flow/v3.6` Flows plus `att-testcase/v1` Definitions that keep the original workbook as the Excel Data Source and set:

```yaml
report:
  format: xlsx
  template: sourceWorkbook
```

### MVP restrictions

- Exactly one Stage; every Case must resolve to the same Template (name/path aliases OK).
- Exactly one Excel sheet group; multi-sheet sidecars are blocked so Cases cannot be silently dropped by selecting only the first sheet.
- No LOAD migration, Template Debug migration, multi-stage suites, or mixed per-row Template selection.
- Stage selector YAML overlays beyond `name`, incompatible Native Case IDs, and Flow ID collisions are blocked with diagnostics (no silent rename/overwrite).
- Destination collisions (testdata workbook basenames, existing Flow/Definition paths, duplicate IDs, case-insensitive path aliases) are rejected before any write.
- Converted Templates are retained conservatively; LOAD/Template Debug consumers are reported as out of scope rather than deleted.
- Supported Legacy report column keys are preserved into `package.yaml` `defaults.report.columns` where Native source-workbook reporting allows them; unsupported keys are flagged.
- Overall migrate success requires eligible conversions with no blocked attempted resources; blocked suites are reported separately and left as Legacy in the output copy when a write proceeds for other eligible suites.

## Use the isolated Package

The former payment, FPP, and `V3_FLOW_EXAMPLE` assets are grouped in `packages/legacy`. Their descriptors, workbook Case IDs, Tools, and local dependencies remain together. Select the Package explicitly for Local CLI work:

```sh
ATT_PACKAGE_ROOT="$PWD/packages/legacy" ./att.sh validate --package
ATT_PACKAGE_ROOT="$PWD/packages/legacy" ./att.sh run --suite testcase/payment_regression.xlsx --dry-run
ATT_PACKAGE_ROOT="$PWD/packages/legacy" ./att.sh debug template PAYMENT_INVOKE
ATT_PACKAGE_ROOT="$PWD/packages/legacy" ./att.sh load ../../examples/legacy/load/closed-minimal.yaml --users 1 --duration 100ms
```

The LOAD examples that select `V3_FLOW_EXAMPLE` continue to use that identifier. A Package move does not translate those files or change their Case IDs. Prefer `./att.sh migrate --package legacy --dry-run` to inventory what the MVP can convert before writing an output Package.

## Choose a conversion boundary

Do not translate a Stage or Template automatically when the conversion would change selected work, Action ordering, Case IDs, or report layout. The equivalence analysis remains tracked by [#398](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/398). Native LOAD Case targets remain tracked by [#418](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/418). Keep the existing runtime contract available until each consumer has a verified replacement.

The [migration matrix](../maintenance/example-migration-matrix.md) records migration status, runtime support, offline-CI coverage, and each file's known consumers. `legacy` describes ownership and support; it does not mean a resource cannot run.

## Start new work with Native Cases

New work can use a Test Case Definition, a Flow, and an inline or Excel Data Source. The [Native Quick Start](../quick-start.md) runs offline and does not require converting an existing Package first.
