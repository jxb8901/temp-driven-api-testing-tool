# Issue #466 packaged WAR comparison

The M0 report and comparison matrix are in [Phase 1C QA](../../../docs/maintenance/phase-1c-qa.md). Run the existing `ServerWarUiIT` and its Playwright scenarios for execution, artifact and schedule coverage. This supplemental browser check records ordinary role navigation on an external Tomcat serving the packaged WAR under `/tools/att`.

## Run the stock Tomcat browser check

1. Build the WAR and matching Local archive from the same exact revision. Keep Java, Tomcat, Playwright and the fixture flags the same for M0 and candidate. Use a disposable checkout for each.
2. From the tested checkout, run `npm ci --no-audit --no-fund` in `tools/ui-acceptance`. Install Chromium with `npx playwright install chromium` in that directory, or set `ATT_UI_CHROME_PATH` to a local Chrome binary.
3. Set `JAVA_HOME` to the Java 17 installation, `ATT_466_TOMCAT_HOME` to an unpacked stock Tomcat 10.1.24, and `ATT_466_EVIDENCE_DIR` to a fresh private directory outside the checkout. Use the same Tomcat version as the project's default Maven integration profile. Verify the upstream archive checksum when installing the test dependency.
4. Run each line from the checkout containing this harness. Pass the absolute path of the revision's packaged checkout as the first argument. Choose free loopback ports.

```sh
tools/ui-acceptance/issue-466/run-stock.sh "$ATT_TEST_CHECKOUT" container 24660 false
tools/ui-acceptance/issue-466/run-stock.sh "$ATT_TEST_CHECKOUT" local 24661 true
```

The mode and flag settings are part of the test inputs. For full coverage run both flag settings in both auth modes. The launcher refuses to reuse a mode/flag state directory. Use a new evidence directory for each rerun or comparison. The fixture provisions disposable accounts and Packages and starts Tomcat on loopback. It stops Tomcat when the check exits. Keep generated fixture state out of version control.

The launcher records health and version JSON, Tomcat output, and `studio.jsonl` containing observed routes, view state, HTTP statuses and available correlation IDs. Baseline mode records the existing UI behavior. Set `ATT_466_ASSERT_CANDIDATE=1` for the integrated candidate to require ADMIN-only Configuration access, ongoing Jobs separation, safe Tool context, absence of source authoring UI and requests, and absence of uncaught page errors on the observed paths. Set `ATT_466_OPERATIONAL_SMOKE=1` to also run standalone Validate, ordinary RUN and DEBUG validate-to-admission, LOAD, and a Schedule occurrence. The matrix lists separate owner checks for legacy mutation retirement, additional resource types, registry removal, and populated upgrades.
