# Run functional tests

This guide uses the current ATT 4.2.11 Local CLI. It keeps Snapshot creation explicit and runs the checked-in offline Case.

## Build the source checkout

~~~sh
mvn -DskipTests -pl att-cli -am compile
~~~

Packaged installations already contain application JARs.

## Generate and validate authored inputs

From the repository root, the launcher selects the default Package.

~~~sh
./att.sh snapshot --suite testcase/quick_start.xlsx
./att.sh validate --package
~~~

Snapshot generation writes the canonical workbook representation. Validation checks current configuration and Package inputs without invoking business Tools or creating Snapshots.

## Run a Case

~~~sh
./att.sh run --suite testcase/quick_start.xlsx --case quickStart.default.QS001
~~~

Use the Local Run ID and output directory in the result summary to find the execution evidence. For template, flow or tool diagnostics, the current compatibility command is standalone Debug:

~~~sh
./att.sh debug template PAYMENT_INVOKE
~~~

For target and selection semantics, see [Unified RUN](../reference/execution-modes/unified-run.md). Local CLI vNext syntax is [proposed for a later release](../interfaces/cli/vnext-proposed.md).

## Native Case preview for release/v4.8.0 (#535)

Use a package-relative file named `testcase.yaml` under `resources.testcaseRoot` (default `testcase`). Supply an existing canonical Flow ID in the same package. Example for a demo package containing payment.verify.v1

~~~yaml
schemaVersion: att-testcase/v1
id: payment.check
flow: payment.verify.v1
dataSource:
  type: inline
  records:
    - {recordId: first, data: {order: {amount: 12, paid: true}}}
    - {recordId: next, data: {order: {amount: 30, paid: false}}}
inputs:
  order: {from: DATA.order}
  note: {value: null}
~~~

~~~sh
./att.sh validate suite testcase/check/testcase.yaml -p demo --case payment.check.first --format json
./att.sh run suite testcase/check/testcase.yaml -p demo --case payment.check.next --case payment.check.first --format json
~~~

Replace only the dataSource block to read an XLSX file. Use literal text IDs. The adapter reads formatted text by default and parses columns marked (yaml) as typed values. It records the sheet and one-based physical row and never writes to the workbook.

~~~yaml
dataSource:
  type: excel
  path: testdata/orders.xlsx
  sheet: Orders
  headerRows: 1
  caseId: Case ID
  dataColumns: 'order=Order(yaml)'
~~~

The definition ID is unique within the configured root. Each qualified ID joins that ID and the record ID with a dot. An optional `caseIdExpression: '${DATA.key}'` uses a literal string field instead. A definition with only direct inputs and no dataSource has suffix `.default`. For rows, omit inputs to pass all fields or bind each input with exactly one of `from: DATA.key` and `value`. Nested values and explicit null survive. An omitted field remains absent. A missing explicit lookup fails.

Omit --case to select all rows. Repeated selectors filter in source order, so the example runs first then next. Limits are 1 MiB per definition, 1,000 rows and 10 preview entries. The complete selectedCaseIds list is independent of preview. Duplicate IDs (including case variants), unknown IDs, empty sources, invalid mappings and unresolved Flows fail before actions. Validation is read-only. Runtime assertions may fail after earlier actions have executed.

Remote CLI uses the same arguments with --server. POST /validation uses targetKind suite, target path and optional caseIds. POST /drafts/run uses att-execution/v1 with selection.suites containing that one path and optional selection.caseIds. Explicit empty arrays are invalid. Submit the draft to /jobs/run. The Worker and Local CLI share DefaultAttService, TestCaseDefinitionResolver and the existing direct Flow runner in DebugEngine. The run summary lists caseResults with qualified ID, provenance, execution ID, status and relative case.log and result.yaml paths under the run directory. Exit codes are 0 success, 1 assertion failure, 2 invalid and 3 execution error.

This port retains typed data, Flow actions and lifecycle, adapts the historical resolver to explicit suite selection, and leaves out the old revision, replay and scheduling stack. Report metadata is inert. Native LOAD, tag filtering, generated sources, workbook output and migration are outside this preview.
