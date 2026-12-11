# Issue #466 packaged WAR comparison

The M0 report and comparison matrix are in [Phase 1C QA](../../../docs/maintenance/phase-1c-qa.md). Run the existing `ServerWarUiIT` and its Playwright scenarios for execution, artifacts, schedules, saved scenarios, CLI diagnostics and history coverage. This supplemental browser check records ordinary role navigation on an external Tomcat serving the packaged WAR under `/tools/att`.

Command examples use caller-supplied `ATT_466_EVIDENCE_ROOT`, `ATT_466_M0_CHECKOUT`, `ATT_466_CANDIDATE_CHECKOUT`, `ATT_466_TOMCAT_HOME`, `JAVA_17_HOME` and `JAVA_26_HOME` variables. Define them to local paths; evidence belongs outside the checkouts.

## Run the stock Tomcat browser check

1. Build the WAR and matching Local archive from the same exact revision. Keep Java, Tomcat, Playwright and the fixture flags the same for M0 and candidate. Use a disposable checkout for each.
2. From the tested checkout, run `npm ci --no-audit --no-fund` in `tools/ui-acceptance`. Install Chromium with `npx playwright install chromium` in that directory, or set `ATT_UI_CHROME_PATH` to a local Chrome binary.
3. Set `JAVA_HOME` to the Java 17 installation and `ATT_466_TOMCAT_HOME` to an unpacked stock Tomcat 10.1.24. Use the same Tomcat version as the project's default Maven integration profile. Verify the upstream archive checksum when installing the test dependency.
4. Create separate existing private parent directories for fixture state and evidence. For every invocation, set `ATT_466_STATE_DIR` and `ATT_466_EVIDENCE_DIR` to fresh nonexistent child directories under those parents. Keep state, evidence, checkouts and Tomcat installation disjoint. The launcher validates this before creating fixture data. Pass `$ATT_TEST_CHECKOUT` (the absolute path of the revision's packaged checkout) as the first argument and choose a free loopback port.

```sh
run_stock_fixture() {
  fixture_id=$1; mode=$2; port=$3; legacy_flags=$4
  ATT_466_STATE_DIR="$ATT_466_STATE_ROOT/$fixture_id" \
  ATT_466_EVIDENCE_DIR="$ATT_466_EVIDENCE_ROOT/$fixture_id" \
    tools/ui-acceptance/issue-466/run-stock.sh "$ATT_TEST_CHECKOUT" "$mode" "$port" "$legacy_flags"
}
run_stock_fixture container-false container 24660 false
run_stock_fixture container-central container 24661 central-only
run_stock_fixture container-package container 24662 package-only
run_stock_fixture container-both container 24663 true
run_stock_fixture local-false local 24664 false
run_stock_fixture local-central local 24665 central-only
run_stock_fixture local-package local 24666 package-only
run_stock_fixture local-both local 24667 true
```

The auth mode and legacy flags are part of the test inputs. `false` and `true` set both flags; `central-only` and `package-only` set one at a time. For full coverage run all four values in both auth modes. The launcher refuses to reuse a mode/flag state directory. Use a new evidence directory for each rerun or comparison. The fixture provisions disposable accounts and Packages and starts Tomcat on loopback. It stops Tomcat when the check exits. Keep generated fixture state out of version control.

The launcher records health and version JSON, Tomcat output, and `studio.jsonl` containing observed routes, view state, HTTP statuses and available correlation IDs. Baseline mode records the existing UI behavior. Set `ATT_466_ASSERT_CANDIDATE=1` for the integrated candidate to require ADMIN-only Configuration access, ongoing Jobs separation, safe Tool context, absence of source authoring UI and requests, and absence of uncaught page errors on the observed paths. Set `ATT_466_OPERATIONAL_SMOKE=1` to run Config, Package and Template Validate, ordinary RUN and DEBUG validate-to-admission, short LOAD, safe monitoring/history reads, and a Schedule occurrence.

The candidate run uses a dark browser theme for every role. It deep-links the ADMIN-only Shared Configuration YAML source and checks the rendered read-only editor, verifies the source capability is false, and checks ordinary Package Tool reads. It records the safe Config file catalog, activation status, Jobs authorization, monitoring, validation summary, Job results, Schedule records and Schedule occurrence history. Source, Visual and Dependencies views also open synthetic File Expression references read-only. Shared Config includes a synthetic canary marker; the check verifies it is absent from the displayed YAML and redacted helper output, and does not read production secrets. The Workspace check treats the “Workspace is unselected” context notice as a valid route explanation; it checks main content for missing source and the full visible page for the route/workspace notice. A Workspace change must preserve the deep-linked Package Tool source.

The operational smoke includes Quick LOAD through the supported UI and `/jobs/load` admission, PASS result, short LOAD archive and primary report, artifact status, and a Schedule description edit through the UI. It does not assert a V2 report when the disposable fixture has `loadReportV2` disabled.

The candidate launcher requires a non-root Tomcat process and verifies both legacy authoring flags emit the documented deprecation warning. Run all four flag values in both auth modes to show neither flag can enable authoring alone or together.

## Registry removal on disposable fixture

This supplemental paired check removes the synthetic `payments` entry using the normal server config and Tomcat restart, then opens its stale Package route as an ordinary observer. Use a new evidence directory and port for each run. The M0 replay allows only 20 stale-Package API requests before aborting additional requests, so a repeated-read loop cannot grow into a large local log. This cap is test instrumentation for the M0 comparison; the integrated candidate path has no stale-Package API request.

```sh
ATT_466_EVIDENCE_DIR="$ATT_466_EVIDENCE_ROOT/m0-registry" \
ATT_466_STATE_DIR="$ATT_466_STATE_ROOT/m0-registry" \
ATT_466_ASSERT_CANDIDATE=0 \
  tools/ui-acceptance/issue-466/run-registry-removal.sh "$ATT_M0_CHECKOUT" 24670
ATT_466_EVIDENCE_DIR="$ATT_466_EVIDENCE_ROOT/candidate-registry" \
ATT_466_STATE_DIR="$ATT_466_STATE_ROOT/candidate-registry" \
ATT_466_ASSERT_CANDIDATE=1 \
  tools/ui-acceptance/issue-466/run-registry-removal.sh "$ATT_CANDIDATE_CHECKOUT" 24671
```

The script records `registry-before.json`, `registry-after.json`, and `registry-removal.jsonl` under the fixture directory. It checks the normal read-only package catalog after restart, unavailable-route text, preserved UAT context, no default-Package fallback, no authoring request, and no browser error. Registry and route data are disposable.

## M0-only pending-draft restart control

This control establishes whether the M0 draft loss is already caused by an ordinary Server restart. Use a fresh marked M0 fixture and evidence directory; do not reuse the candidate-upgrade fixture. The stock fixture first performs the safe role/browser probe and seeds one synthetic published history record plus one unpublished ChangeSet through the supported package-only M0 path as the authorized shared-editor. It stops Tomcat before the control step.

Set the caller-supplied path variables as described above and run from the repository root. The fixture state and evidence paths must be fresh, private, outside the checkouts, and disjoint from each other and the Tomcat installation.

    export ATT_466_TOMCAT_HOME
    export JAVA_HOME="$JAVA_17_HOME"
    ATT_466_STATE_DIR="$ATT_466_STATE_ROOT/m0-restart-control" \
    ATT_466_EVIDENCE_DIR="$ATT_466_EVIDENCE_ROOT/m0-restart-seed" \
    ATT_466_SEED_EXISTING_UPGRADE=1 \
      sh tools/ui-acceptance/issue-466/run-stock.sh "$ATT_466_M0_CHECKOUT" container 24802 package-only
    ATT_466_STATE_DIR="$ATT_466_STATE_ROOT/m0-restart-control" \
    ATT_466_EVIDENCE_DIR="$ATT_466_EVIDENCE_ROOT/m0-restart-control" \
    ATT_466_TOMCAT_HOME="$ATT_466_TOMCAT_HOME" JAVA_HOME="$JAVA_17_HOME" \
      sh tools/ui-acceptance/issue-466/run-m0-restart-control.sh "$ATT_466_M0_CHECKOUT" 24803

The restart harness requires a non-root user, the exact M0 commit and deployed WAR, a stopped disposable marker with container auth and package-only flag, separate fixture/evidence/checkouts/Tomcat paths, and an unused loopback port before it starts. It restarts the same WAR and data. The authorized editor reads source history, then the harness uses the supported Validate action to look up the pending ChangeSet ID. Validate cannot publish or discard; if the draft unexpectedly remains available, the probe records that fact and leaves it pending. The harness records before/after publication bytes, source-store active and identity hashes, H2 file hashes, route results and clean Tomcat shutdown in its evidence directory.

The M0 control confirmed that the pending source ChangeSet is already lost on ordinary restart. The retained publication record, published bytes and active revision pointers remained stable. The entire H2 file hash may change when Tomcat reopens and closes it; compare the source publication audit row and source identities separately rather than treating the whole database file as a byte-stable artifact. No persisted pending source ChangeSet, Package Manifest or Package SUT Metrics draft store was found in the M0 publishers; durable publication history is separate. The sanitized result is in the QA report's phase-1c-m0-restart-control.json artifact.

## Upgrade disposable M0 data

Use a dedicated M0 stock fixture that completed the operational smoke. Keep its package and data paths in place while replacing the WAR and matching Local runtime jar, so its on-disk Package and Central Runtime Config SourceRevisionStore identities remain valid. Before swapping artifacts, the script snapshots the complete fixture under `m0-before-upgrade/`, records the H2 checksum, and verifies both revision-store identities against their original paths. It changes only this disposable fixture, never the separate M0 comparison evidence or either checkout.

Set the path variables to the local disposable checkouts and test installations. Evidence must be outside the checkouts. Then run from the repository root:

```sh
export ATT_466_TOMCAT_HOME
export JAVA_HOME="$JAVA_17_HOME"
export ATT_M0_CHECKOUT="$ATT_466_M0_CHECKOUT"
ATT_466_EVIDENCE_DIR="$ATT_466_EVIDENCE_ROOT/upgrade-m0" \
ATT_466_STATE_DIR="$ATT_466_STATE_ROOT/upgrade-m0" \
ATT_466_OPERATIONAL_SMOKE=1 ATT_466_SEED_EXISTING_UPGRADE=1 \
  tools/ui-acceptance/issue-466/run-stock.sh "$ATT_466_M0_CHECKOUT" container 24800 package-only
ATT_466_EVIDENCE_DIR="$ATT_466_EVIDENCE_ROOT/upgrade-candidate" \
  tools/ui-acceptance/issue-466/run-existing-upgrade.sh \
    "$ATT_466_CANDIDATE_CHECKOUT" "$ATT_466_M0_CHECKOUT" \
    "$ATT_466_STATE_ROOT/upgrade-m0" 24801
```

The M0 seed uses the documented `package-only` legacy flag so the fixture's legitimate `shared-editor` can create one synthetic unpublished ChangeSet and one retained historical publication through supported M0 operations. The in-place upgrade fixture has a representative M0 4.6.2 H2 store with successful RUN, DEBUG, LOAD, Schedule occurrence, user records and Packages. Candidate smoke requires prior Jobs and Schedules to remain visible alongside new operations after restart. M0 pending ChangeSets are process-local and are lost on Server restart; the candidate does not retain an unpublished draft, publish its target, or delete a durable Package file. The test verifies the historical H2 record and active source-revision pointers remain unchanged. This is a same-product-version code upgrade test and does not establish cross-version schema migration coverage. It exercises the existing data through the candidate's real non-root Tomcat and Studio entry point; it does not rewrite migrations or production source data.
