<!-- att-doc-status: planned release=4.7.0 issue=493 rehearsal-pending -->

# Phase 5A: 4.6.2 migration preparation and recovery runbook

This is a non-destructive preparation runbook for [#493](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/493), under [#463](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/463). It is not proof that a 4.6.2 installation has been upgraded or that rollback passed. The packaged-WAR rehearsal remains blocked until the integrated Phase 3 and Phase 4 candidate and evidence are available.

## Verified storage facts and boundaries

The current 4.7.0 code records the following formats. They are inventory inputs; do not edit or fabricate them to perform an upgrade.

| Item | Observed location or format | Migration consequence |
| --- | --- | --- |
| Server control database | `<dataDir>/db/att-server.mv.db`, H2 file store | Copy it only as a consistent, stopped backup, or use an explicitly verified H2 backup operation. A live file copy is not a consistent backup. Current `JobStore` opens `jdbc:h2:file:.../db/att-server`. |
| Jobs, accounts, schedules and schedule occurrences | H2 tables include `jobs`, `auth_users`, `load_schedules` and `load_schedule_executions`; source-publication history is recorded separately in `source_publication_audit` | Use the Server's supported seed/API paths for a synthetic rehearsal. Do not generate a “valid” database by inserting hand-written rows or editing H2 files. |
| Job files | `<dataDir>/jobs/<jobId>/`, including `output/`, `events.jsonl`, and when available `artifacts.zip` | Back up with the database and record IDs. Check that every retained database record still resolves to its expected artifacts after restore. |
| Legacy source revisions | Root-specific sibling stores named `.att-source-revisions-<hash>/` (Central Config uses its own sibling store); each contains `identity`, `active`, and revision directories | Compare configured Package/Config roots with the actual revision selected by the `active` pointer. Pointer formats currently include `att-source-revision-pointer-v1` and `-v2`; do not assume a fixed path or rewrite a pointer. |
| Source publication recovery and history | `<dataDir>/source-transactions/`, `<dataDir>/package-source-history/`, and H2 publication-audit rows | Preserve each store together. They are not interchangeable representations of the live source. |
| Accepted Job/Schedule source closures | `<dataDir>/job-source-closures/{leases,snapshots,materialized}/` and its retired/lease metadata | Preserve legacy bytes and ownership metadata needed by supported replay and active work. Do not clean this directory during preflight. |
| Pending online source drafts | Current Change Set/Manifest draft state is process-local; the #466 M0 restart control observed it disappearing on ordinary Server restart | Before stopping the legacy Server, export pending content through an authorized operator workflow to a separately protected review location. Never assume that the H2 backup contains an unsubmitted draft. |
| Executable metadata and secrets | Package/helper/script files and deployment configuration outside the H2 file | Preserve file bytes and supported executable bits, owner and access controls. Do not include secret values in manifests or evidence. |

The checked-in [synthetic filesystem fixture](../../tools/ui-acceptance/issue-493/prepare_synthetic_fixture.py) represents content and mode divergence only. Its `seed-plan.json` is explicitly **not** H2 data. For an application-populated disposable database, reuse the [Phase 1C issue-466 fixture harness](../../tools/ui-acceptance/issue-466/README.md); that harness's current M0 restart/upgrade scenario is same-product-version code-upgrade evidence and does **not** establish a cross-version 4.6.2 migration.

## Safe rehearsal sequence

1. **Pin both builds and the environment.** Record the exact source commit, version output, WAR SHA-256, Local runtime archive/JAR SHA-256, Java, Tomcat, OS/filesystem, non-root context path, `att-server.yaml` checksum, database schema version and deployment paths. “4.6.2” alone is not sufficient build identity. Keep the candidate commit and built artifact linked in the Phase 5 evidence matrix.
2. **Use an isolated copy.** Stop if any input is production data or points at a production package/config root. Use synthetic fixture data and a disposable Tomcat, database, output directory and ports. The fixture generator requires an absolute, new output path outside the checkout; it never overwrites or cleans an existing path.
3. **Quiesce before backup.** Disable schedule dispatch and new admissions using the supported operator procedure, record schedule state, drain queued/running Jobs and verify Worker and descendant processes have exited. If a worker remains or the state is uncertain, do not replace the WAR or database.
4. **Capture pending content and compare source authority.** Export any pending draft content separately under access controls. Inventory every registered Package root, Global Config root, relevant external helper, the configured live tree, and the revision selected by its legacy active pointer. Record normalized relative path, SHA-256, file type, symlink status and executable mode. Divergence is a stop condition: do not guess which bytes to select, copy one tree over another, or publish a pending draft.
5. **Make one coherent backup.** Stop Tomcat cleanly and confirm it is stopped. Back up `att-server.yaml`, `<dataDir>` (including H2, `jobs`, `source-transactions`, `package-source-history`, `job-source-closures` and activation state), every registered Package root, Global Config and required external sources. Preserve owner/mode metadata. Store the backup outside both source and candidate trees, restrict access, and generate a SHA-256 inventory. If an online backup is required, use an H2-supported backup procedure and rehearse its restore; do not copy a changing `.mv.db` file.
6. **Verify restore before upgrade.** Restore the backup into a second, newly created disposable root. Verify each backup hash and the expected database/source path mapping. Start only the exact old build against this restored copy; verify expected users/roles, Packages, Jobs, artifacts, schedules and occurrences. Stop it cleanly. Keep the pristine backup immutable.
7. **Reconcile only through an explicit decision.** For each difference, present both active and configured values with hashes and modes to an authorized owner. Export the chosen source into external version control, review it, and verify the approved result before enabling candidate execution. Missing/corrupt pointers, unknown ownership, path escapes or ambiguous records remain blocked and preserved. No automatic merge, publish, activation or “latest” fallback is part of this runbook.
8. **Upgrade a separate restored copy.** Only after #453 and #474 provide the integrated safety handoff, deploy the exact candidate WAR/runtime into the isolated non-root Tomcat. Preserve the copied data/source paths; never run old and new versions against the same H2 database concurrently. Verify startup, diagnostics, read-only source/Config views, user roles, historical Job metadata/artifacts, supported legacy replay and explicit Schedule policy. Check that no duplicate occurrence was dispatched and no pending draft was silently applied.
9. **Test rollback as a restore.** Stop the candidate and restore the complete pristine pre-upgrade backup to a fresh directory; restore the exact old WAR/runtime and configuration. Verify hashes and old-version health. Do not start an old binary against a candidate-written database unless that downgrade path has separately been proven. Document which post-upgrade work would be lost when returning to the backup and prevent duplicate scheduled execution.
10. **Retain legacy bytes by default.** Produce a dry-run inventory of unreferenced candidates and their references. Do not delete any Package tree, revision directory, Job archive, H2 table or column in this rehearsal. Cleanup is optional, separately approved and only after verified backup plus ownership/reference proof.

## Current preparation evidence

- Synthetic content-divergence/mode fixture: generated and unit-tested by this PR; it does not contain an H2 database or run a Server.
- Application-populated 4.6.2 source/data migration, fresh packaged WAR, backup restore and rollback: **NOT RUN**.
- Active/configured reconciliation and full accepted-Job/Schedule lifecycle: **BLOCKED** pending real Phase 3/4 integrated evidence from #474/#453.
- Production data mutation or deployment: **NOT AUTHORIZED**.

Do not treat this preparation as a migration pass or a release waiver. Refs #493, #453, #474.
