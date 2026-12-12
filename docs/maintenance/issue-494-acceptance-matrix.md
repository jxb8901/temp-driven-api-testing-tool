<!-- att-doc-status: planned release=4.7.0 issue=494 candidate-acceptance-pending -->

# Phase 5B: Release-candidate regression matrix

This is a traceable test plan for [#494](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/494), under [#463](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/463). It is not release acceptance. Final results must identify the exact candidate commit and artifact checksums, environment, fixture, expected and actual result, evidence, linked defect and retest. A test on this documentation branch is not automatically a final-candidate pass.

## Status rules

- **PASS** only when the named check ran against the identified candidate and retained evidence supports the expected result.
- **FAIL** records an observed mismatch or unsafe behavior and links the owning issue.
- **BLOCKED** means a prerequisite prevents a meaningful run; name the missing evidence.
- **NOT RUN** means no result exists. It is not a waiver.
- **NOT APPLICABLE** is reserved for an explicitly removed feature and must link the approved removal decision. Retired online editing is intentional removal, not a bug marked fixed.

## Candidate identity required for every final run

Record candidate commit, branch, module versions, WAR/runtime/CLI/Client SHA-256, Java, Tomcat, OS/filesystem, security configuration, dependency versions, clean build/CI run, test-data fixture and roles, and baseline #466 evidence. Use both a fresh install and the representative migrated 4.6.2 fixture from #493. Repeat affected rows after any material candidate change. Keep secrets out of reports.

## Traceable matrix

| ID | Requirement and control | Existing or added local entry point | Current state on final candidate |
| --- | --- | --- | --- |
| RC-00 | Pin candidate, packages, environment and clean full build/CI. | Maven distribution build; checksum manifest; actual WAR/CLI/Client deployment. | **BLOCKED** — no integrated Phase 3/4 release candidate or final packages identified. |
| DATA-01 | Upgrade a populated 4.6.2 fixture, preserve users, roles, Jobs, artifacts, schedules, source provenance and executable metadata; prove restore and rollback. | [#493 runbook](issue-493-migration-runbook.md), issue-466 disposable application fixture. | **NOT RUN** — synthetic filesystem fixture is not an H2 database or migration result. |
| READ-01 | Read-only Explorer/Shared Config supports all retained Package, Tool, Manifest, LOAD, Testdata, File-expression, Environment, Helper and SUT Metrics views with correct context, redaction and ADMIN/USER access. | `tools/ui-acceptance/issue-466/`; packaged Studio role/context checks. | **NOT RUN** on final candidate; carry the exact #466 baseline and repeat on the integrated candidate. |
| RET-01 | Retired source-writing API remains 410 and does not mutate history; editing capability remains disabled. | `ApiServletIntegratedLimitsTest#centralExternalConfigEditsStayUnreviewedAcrossRestartAndPauseNewJobs`; retired SUT Metrics routes are also asserted at the real servlet. | **NOT RUN** on final candidate; run the named test and packaged API checks. |
| CFG-01 | Parse legacy editing flags and preserve environment allow/explicit-selection policy. | `ServerConfigTest#legacySourceEditingFlagsAndEnvironmentPolicyRemainParsedAndEnforced`; `ApiServletIntegratedLimitsTest#nativeSourceWorkbookArchiveIsOmittedWhenLegacyFlagIsFalse`. | **NOT RUN** on final candidate; run parser, enforcement and private-artifact controls. |
| SRC-01 | Normal startup recovery/read-only source observation preserves live bytes, executable mode/mtime and legacy pointer while reporting divergence. | `SourceFileTransactionTest#startupRecoveryCanPreservePackagePointerForLiveSourceReads` (defensive control added in this branch). | **NOT RUN** until the targeted Maven test passes; does not establish Phase 3 architecture acceptance. |
| SRC-02 | External Package/Global Config edits become visible predictably; missing or invalid sources and stale approvals fail explicitly, without hidden old-source fallback. | `ApiServletIntegratedLimitsTest#liveReadApisObserveExternalPackageAndGlobalConfigEditsWithoutMovingRevisionPointers`; repeat through packaged Refresh/Validate/Run. | **NOT RUN** on final candidate; API unit coverage is not the required packaged restart/cache rehearsal. |
| EXEC-01 | RUN, DEBUG, LOAD and Quick LOAD, validation, inputs, artifacts/reports, CLI/Client and supported Worker/transport combinations retain correct normal behavior. | Existing Server/Worker/CLI/Studio suites plus real distribution entry points. | **BLOCKED** pending #474 integration and final distribution. |
| ISO-01 | Accepted Job inputs remain stable through capture/queue/run; Worker and descendants cannot mutate source; outputs remain independently writable; no persistent new source archive/AST authority. | Phase 3 capture, Worker isolation, crash/cancel/descendant and disk-quota fixtures; repeat on candidate. | **BLOCKED** pending real #474 evidence. Mocks alone do not pass this row. |
| SCHED-01 | Strict/current replay, schedule edits, pause/resume, restart, duplicate occurrence and legacy archive compatibility follow the approved policy. | Phase 3/#452 schedule and replay suites plus populated migrated fixture. | **BLOCKED** pending #474 and #493. |
| SEC-01 | Authentication, role boundaries, CSRF, redaction, path/link safety, symlink/hardlink/traversal, secret protection and failure handling remain safe. | Integrated API/security tests and real packaged role checks; Phase 3 fault fixtures. | **BLOCKED** pending integrated candidate evidence. |
| OPS-01 | Runtime settings, monitoring/SUT metrics, reports, schedules and ordinary artifacts remain usable; storage failures and cleanup are diagnosed safely. | Relevant Server/Worker tests plus packaged non-root Tomcat and supported CLI/Client checks. | **NOT RUN** on final candidate. |
| REG-01 | Revisit #462/#443/#445 and every deferred #466/#468/#474/#453 defect; record fix/retest or an explicit owner-approved non-blocking disposition. | Linked issue reproducer and candidate test evidence for each finding. | **BLOCKED** — no final integrated regression review. |
| LOAD-01 | Comparable benchmark and uninterrupted 24-hour LOAD, with source edits during controlled Jobs and resource/output growth evidence. | [#495 harness/procedure](issue-495-load-evidence.md). | **NOT RUN** — short local smoke is harness-only, not a baseline or soak pass. |
| REL-01 | Artifact checksums, release docs, legacy-data retention, limitations and explicit go/no-go match the tested candidate. | [#496 checklist](issue-496-release-gate.md). | **BLOCKED** — final candidate artifacts and mandatory evidence are unavailable. |

## Evidence handoff

For each row attach the command or workflow, exact candidate SHA and artifact checksum, fixture identity, expected/actual result, timestamp, redacted output/report, and retest/defect link. Do not infer PASS from a green unrelated CI job, a mock, a doc-only PR, or issue closure. The current matrix deliberately leaves final-candidate acceptance **BLOCKED / NOT RUN** until #453 and #474 are integrated and their real runtime evidence is available.

Refs #494, #493, #495, #496, #453, #474, #463.

## Local control evidence on this branch

The focused local contract selection passed four tests on the Phase 5 source tree: `ServerConfigTest#legacySourceEditingFlagsAndEnvironmentPolicyRemainParsedAndEnforced`, `ApiServletIntegratedLimitsTest#centralExternalConfigEditsStayUnreviewedAcrossRestartAndPauseNewJobs`, `ApiServletIntegratedLimitsTest#nativeSourceWorkbookArchiveIsOmittedWhenLegacyFlagIsFalse`, and `SourceFileTransactionTest#startupRecoveryCanPreservePackagePointerForLiveSourceReads`. The Maven reactor also ran the existing UI suite (63 files / 602 tests passed). These results verify the named local controls only; they do not change final-candidate rows above from **NOT RUN / BLOCKED**.

The command used was:

```sh
mvn -pl att-worker,att-server -am \
  -Dtest=ServerConfigTest#legacySourceEditingFlagsAndEnvironmentPolicyRemainParsedAndEnforced,ApiServletIntegratedLimitsTest#centralExternalConfigEditsStayUnreviewedAcrossRestartAndPauseNewJobs,ApiServletIntegratedLimitsTest#nativeSourceWorkbookArchiveIsOmittedWhenLegacyFlagIsFalse,SourceFileTransactionTest#startupRecoveryCanPreservePackagePointerForLiveSourceReads \
  -Dsurefire.failIfNoSpecifiedTests=false test
```
