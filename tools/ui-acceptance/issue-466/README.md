# Issue #466 packaged WAR comparison

The M0 report and comparison matrix are in [Phase 1C QA](../../../docs/maintenance/phase-1c-qa.md). Run the existing `ServerWarUiIT` and its Playwright scenarios for execution, artifact and schedule coverage. This supplemental browser check records ordinary role navigation on an external Tomcat serving the packaged WAR under `/tools/att`.

## Run the stock Tomcat browser check

1. Build the WAR and matching Local archive from the same exact revision. Keep Java, Tomcat, Playwright and the fixture flags the same for M0 and candidate. Use a disposable checkout for each.
2. From the tested checkout, run `npm ci --no-audit --no-fund` in `tools/ui-acceptance`. Install Chromium with `npx playwright install chromium` in that directory, or set `ATT_UI_CHROME_PATH` to a local Chrome binary.
3. Set `JAVA_HOME` to the Java 17 installation, `ATT_466_TOMCAT_HOME` to an unpacked stock Tomcat 10.1.24, and `ATT_466_EVIDENCE_DIR` to a fresh private directory outside the checkout. Use the same Tomcat version as the project's default Maven integration profile. Verify the upstream archive checksum when installing the test dependency.
4. Run each line from the checkout containing this harness. Pass the absolute path of the revision's packaged checkout as the first argument. Choose free loopback ports.

```sh
tools/ui-acceptance/issue-466/run-stock.sh "$ATT_TEST_CHECKOUT" container 24660 false
tools/ui-acceptance/issue-466/run-stock.sh "$ATT_TEST_CHECKOUT" container 24661 central-only
tools/ui-acceptance/issue-466/run-stock.sh "$ATT_TEST_CHECKOUT" container 24662 package-only
tools/ui-acceptance/issue-466/run-stock.sh "$ATT_TEST_CHECKOUT" container 24663 true
tools/ui-acceptance/issue-466/run-stock.sh "$ATT_TEST_CHECKOUT" local 24664 false
tools/ui-acceptance/issue-466/run-stock.sh "$ATT_TEST_CHECKOUT" local 24665 central-only
tools/ui-acceptance/issue-466/run-stock.sh "$ATT_TEST_CHECKOUT" local 24666 package-only
tools/ui-acceptance/issue-466/run-stock.sh "$ATT_TEST_CHECKOUT" local 24667 true
```

The auth mode and legacy flags are part of the test inputs. `false` and `true` set both flags; `central-only` and `package-only` set one at a time. For full coverage run all four values in both auth modes. The launcher refuses to reuse a mode/flag state directory. Use a new evidence directory for each rerun or comparison. The fixture provisions disposable accounts and Packages and starts Tomcat on loopback. It stops Tomcat when the check exits. Keep generated fixture state out of version control.

The launcher records health and version JSON, Tomcat output, and `studio.jsonl` containing observed routes, view state, HTTP statuses and available correlation IDs. Baseline mode records the existing UI behavior. Set `ATT_466_ASSERT_CANDIDATE=1` for the integrated candidate to require ADMIN-only Configuration access, ongoing Jobs separation, safe Tool context, absence of source authoring UI and requests, and absence of uncaught page errors on the observed paths. Set `ATT_466_OPERATIONAL_SMOKE=1` to run Config, Package and Template Validate, ordinary RUN and DEBUG validate-to-admission, short LOAD, safe monitoring/history reads, and a Schedule occurrence. The matrix lists separate owner checks for legacy mutation retirement, additional resource types, registry removal, and populated upgrades.

The candidate run uses a dark browser theme for every role. It deep-links the ADMIN-only Shared Configuration YAML source and checks the rendered read-only editor, verifies the source capability is false, and checks ordinary Package Tool reads. It records the safe Config file catalog, activation status, Jobs authorization, monitoring, validation summary, Job results, Schedule records and Schedule occurrence history. The Workspace check treats the “Workspace is unselected” context notice as a valid route explanation; it checks main content for missing source and the full visible page for the route/workspace notice. A Workspace change must preserve the deep-linked Package Tool source.

The candidate launcher requires a non-root Tomcat process and verifies both legacy authoring flags emit the documented deprecation warning. Run all four flag values in both auth modes to show neither flag can enable authoring alone or together.

## Upgrade disposable M0 data

Use a dedicated M0 stock fixture that completed the operational smoke. Keep its package and data paths in place while replacing the WAR and matching Local runtime jar, so its on-disk Package and Central Runtime Config SourceRevisionStore identities remain valid. Before swapping artifacts, the script snapshots the complete fixture under `m0-before-upgrade/`, records the H2 checksum, and verifies both revision-store identities against their original absolute paths. It changes only this disposable fixture, never the separate M0 comparison evidence or either checkout.

```sh
export ATT_466_EVIDENCE_DIR=/absolute/path/to/fresh-candidate-upgrade-evidence
export ATT_466_TOMCAT_HOME=/absolute/path/to/apache-tomcat-10.1.24
export JAVA_HOME=/path/to/java-17
export ATT_M0_CHECKOUT=/absolute/path/to/att-466-m0
ATT_466_OPERATIONAL_SMOKE=1 tools/ui-acceptance/issue-466/run-stock.sh "$ATT_M0_CHECKOUT" container 24800 false
tools/ui-acceptance/issue-466/run-existing-upgrade.sh \
  /absolute/path/to/att-466-integrated \
  "$ATT_466_EVIDENCE_DIR/stock-container-false" \
  24801
```

The in-place upgrade fixture has a representative M0 4.6.2 H2 store with successful RUN, DEBUG, LOAD, Schedule occurrence, user records and Packages. Candidate smoke requires prior Jobs and Schedules to remain visible alongside new operations after restart. It is a same-product-version code upgrade test and does not establish cross-version schema migration coverage. It exercises the existing data through the candidate's real non-root Tomcat and Studio entry point; it does not rewrite migrations or production source data.
