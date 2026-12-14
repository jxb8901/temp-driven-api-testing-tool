# Phase 4A retired source authoring inventory

## Scope and pinned baseline

- Issue: [#485 — Delete retired source authoring and publication implementation](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/485), under #463 Option B.
- Initial isolated inventory branch: `codex/issue-485-retired-authoring-inventory`.
- Initial reviewed base: [`a040a83837ed7adac4aacfa04442acfa5d907330`](https://github.com/jxb8901/temp-driven-api-testing-tool/commit/a040a83837ed7adac4aacfa04442acfa5d907330); the original checkout started clean at that SHA.
- Current isolated branch: `codex/issue-485-retired-authoring-current`. The policy extraction is commit `99d36692a310bba11aea4e4eb3772de41e924581`, originally cherry-picked onto `c46cd6fc98f45e5183365d7c57ba9e31ef42da11`.
- The branch now includes an ordinary merge of the latest verified `4.7.0` tip [`93ce6aac95959b4f05c4742a551320da5b7d3379`](https://github.com/jxb8901/temp-driven-api-testing-tool/commit/93ce6aac95959b4f05c4742a551320da5b7d3379) (#488). Merge commit: `183008745c2c09005333002a39f760eaa6bd9629`; first parent `d9bd431239ffa5c134eee2b50f39d057d08ac59d`, second parent `93ce6aac95959b4f05c4742a551320da5b7d3379`. The Phase 3D replay-provenance changes in that base touch `ServerRuntime`, `JobExecutionSpec`, `LoadSchedule`, and related tests/docs. The merge retained those exact current-base files; #485 changes no `ServerRuntime`, `JobSource*`, or Phase 3 paths. Against `93ce`, the candidate diff contains only the four #485 files listed in the [Current-base review and validation](#current-base-review-and-validation) section. Compatibility wrappers remain in `ChangeSetPublisher` for `SourceRevisionStore` and other shared consumers.
- [#474 Phase 3E](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/474) remains open. Destructive removal of shared runtime and recovery paths is blocked until its integrated replacement evidence is available.

The call graph below was first recorded against `a040`; current-base changes and validation are recorded after the table.

## Call graph and disposition

| Area | Live calls on `a040` | Classification and disposition |
| --- | --- | --- |
| `ChangeSetPublisher` source publication | `ServerRuntime` constructs the publisher and candidate validator; its package/config impact and publish wrappers remain at `ServerRuntime.java:3307–3386`. The retired API patterns in `ApiServlet.java:39–101` intercept old authoring URLs and return the authenticated retirement response. | Stage/review/publish implementation is an authoring-only removal candidate after #474. Do not delete the class wholesale yet: shared snapshot constants and central Config path predicates are used by runtime capture and validation. This branch extracts only that policy and keeps compatibility wrappers. |
| `PackageManifestPublisher` | Constructed at `ServerRuntime.java:313`; direct stage/validate/review/publish tests remain. `ServerRuntimePackageManifestTest` also covers resolved origin through Jobs, Schedules, replay and restart. | The online writer is a removal candidate after replacement evidence. Split authoring tests from retained operational-origin tests; preserve the latter. |
| Config impact and activation | `ServerRuntime.java:345–512` creates `ConfigActivationCoordinator` and `ConfigImpactAnalyzer`; `ConfigImpactPublicationFence` wraps the impact and publication methods; rollback state is persisted. `ApiServlet.java:182–185` serves `/configuration/activation-status`; Studio reads it for system-settings writers through `ConfigurationWorkspace.tsx:80–87,283–291` and `api.ts:577–579`. | Publication review/activation is authoring-only, but the status endpoint and DTO are still live. Coordinate contract removal with #487 before deleting those symbols. Keep ordinary Shared Config, safe source views and Validate. |
| Candidate validators | Server `ChangeSetCandidateValidator` is wired into the retired publication flow. Engine `SourceCandidateValidator` is also used by `ExecutionSourceClosureResolver` and Worker execution source operations. | Remove the server publication validator with its authoring owner after handoff. Keep Engine execution resolution, closure generation and validation/security checks. |
| Central snapshot policy | `SourceRevisionStore.java:699–770` calls the central snapshot directory/file/reference predicates and revision file limit. Further capture and verification paths use the same predicates and byte/file limits. `SourceFileTransaction` and `ServerRuntime` still use the domain and scope constants for recovery, pinning, identity and admitted source. | Shared runtime behavior. This branch moves only the pure central Config limits/path selection into `CentralSourceSnapshotPolicy`; `ChangeSetPublisher` keeps its old constants/methods as compatibility delegates. `SourceRevisionStore` and `JobSourceClosureStore` stay untouched for #486 ownership. |
| `SourceFileTransaction` and stores | `ServerRuntime.java:271–306` registers Package/central roots, recovers journals, and reads active revisions. `SourceFileTransaction` supplies pin, execution pin, recovery, rollback and revision ownership to server admission, Jobs and Schedules. `JobSourceClosureStore` owns per-Job snapshot references. | Shared runtime and legacy recovery/read behavior. #486 owns store/lifecycle removal; no class or legacy data is deleted by #485. |
| Publication gates and lifecycle | `SourcePublicationBarrier` guards runtime source access; `SourcePublicationLifecycle` feeds invalidation/generation state into inspection caching and status. `ServerRuntime` uses these around read, admission and publication code. | Preserve runtime synchronization and cache invalidation. Remove only publication-specific hooks after the runtime/cache consumer is explicitly split and tested. |
| Authorization | `SourceAuthorizationPolicy` has package-editor checks, canonical owner identity and system-settings write checks. Retired API handling still authenticates, applies former editor/admin requirements and returns 401/403/410; workbook artifact authorization remains live. | Preserve auth, ACLs and safe error behavior. Remove only authoring-specific policy after all consumers are proven absent. Keep `SourceAuthorizationPolicyTest` and `ServerRuntimeSourceWorkbookAuthorizationTest` coverage. |
| Worker/Engine raw source reads | On the original inventory base, `WorkerMain` dispatched `authoring-source` into raw Engine readers. In 4D, `ed9df900` removed that Worker handler and `73434cff` removed the unused `PackageResourceInspector.inspectAuthoring*` and `PackageConfigurationInspector.inspectAuthoring*` readers plus `AuthoringSourceSupport`. Safe source projection and execution resolution remain; Native Excel mapping masking moved to `NativeExcelDataColumnsSupport`. | Partial raw-reader retirement is implemented and regression-tested. Preserve safe GET views, redaction, `PackageResourceResolver`, execution operations and testcase snapshots. The broader #474/#485 handoff and remaining writers are still open; do not remove whole inspectors or `SourceCandidateValidator`. |
| Studio/client | Current frontend has no `SourceAuthoringWorkspace` or authoring client methods; `ReadOnlyStudio.test.tsx` asserts old authoring paths are not requested. `source-authoring.cjs` covers read-only YAML, no authoring controls/requests and ordinary Run. `package-manifest.cjs` covers safe redacted source and comparison. Shared `CodeEditor` also powers execution parameter forms. | Main editing workspaces and client mutations are already retired. Keep Explorer, Source/Visual/Dependencies, Shared Config/Manifest, Testdata, Tool/Group, SUT Metrics, Validate, Run/Debug/Load, Saved LOAD, Schedules and Job operations. Remove only the legacy activation-status panel/API when #487 owns that contract. |

## Safe order for #485

1. Keep #474 as the destructive-removal gate. Inventory and pure policy extraction can proceed on the exact pinned base.
2. Extract shared central source limits and path predicates into one helper owned by #485. Keep `ChangeSetPublisher` compatibility names until #486 migrates its runtime consumers. Do not edit the `JobSourceClosureStore` version changed in the post-base Phase 3A commit.
3. The 4D current head removes the `authoring-source` Worker dispatch and unused raw Engine readers after a full producer search. The authenticated retired routes, safe inspection projections, Native Excel masking, validation and execution flows remain. Complete the broader replacement evidence before removing other shared authoring/runtime services.
4. Remove `PackageManifestPublisher`, `ChangeSetPublisher` writer paths, server candidate validator and config impact/activation writer as a coordinated authoring slice. Keep `SourceFileTransaction` and source stores with #486. Coordinate `/configuration/activation-status`, DTOs, capabilities and contract cleanup with #487.
5. Keep #453 as post-integration QA of #485/#486/#487. It owns regression evidence and migration handoff; it does not physically delete legacy files, rows, archives or directories.

## Tests to preserve and run

- `CentralSourceSnapshotPolicyTest` (new): limit values, boundary paths, explicit pre-extraction outcomes for nested exclusions, workbook extensions and normalization, plus compatibility-delegate equivalence.
- `SourceFileTransactionTest`: bounded central snapshot, included reference metadata/helper files, excluded output/schema trees and recovery behavior.
- `AuthenticationIntegrationTest` and `ApiServletIntegratedLimitsTest`: retired route 401/403/410, CSRF/origin checks and allowed safe reads.
- `ServerRuntimeInspectionTest`, `ServerRuntimeValidationAggregationTest`, `SourceCandidateValidatorTest`: safe inspection and execution validation.
- `ReadOnlyStudio.test.tsx`, `ConfigurationWorkspace.test.tsx`, `PackageManifestWorkspace.test.tsx`, `ExplorerPage.test.tsx`, plus `tools/ui-acceptance/source-authoring.cjs` and `package-manifest.cjs`.
- Preserve `ServerRuntimePackageManifestTest` operational-origin cases, `SourceAuthorizationPolicyTest`, `ServerRuntimeSourceWorkbookAuthorizationTest` and Job/Schedule/replay regression coverage.

## Current-base review and validation

The `99d3669` policy extraction adds `CentralSourceSnapshotPolicy.java` and its focused test, and changes `ChangeSetPublisher` to delegate the shared constants and path predicates. `SourceRevisionStore.java:699–770` still calls the compatibility methods; this branch leaves `JobSourceClosureStore` and the current-base managed-source ownership/handoff files untouched.

The merged current base is [`93ce6aac95959b4f05c4742a551320da5b7d3379`](https://github.com/jxb8901/temp-driven-api-testing-tool/commit/93ce6aac95959b4f05c4742a551320da5b7d3379). `origin/4.7.0` is an ancestor of the branch. The diff against it contains exactly: `att-server/src/main/java/att/server/CentralSourceSnapshotPolicy.java` (new), `att-server/src/main/java/att/server/ChangeSetPublisher.java`, `att-server/src/test/java/att/server/CentralSourceSnapshotPolicyTest.java` (new), and this inventory. `git diff --check` passes.

### Historical validation on `c46cd6f`

These results were obtained before the current-base merge and are kept separate from the `93ce` results:

- `mvn -pl att-worker,att-server -am -Dtest=CentralSourceSnapshotPolicyTest,SourceFileTransactionTest,ServerRuntimeInspectionTest,ServerRuntimeValidationAggregationTest,SourceCandidateValidatorTest -Dsurefire.failIfNoSpecifiedTests=false test` — **PASS**. Engine/server: 65 tests; frontend typecheck/build and Vitest: 63 files, 602 tests.
- `mvn -pl att-worker,att-server -am -Dtest=ChangeSetPublisherTest,ConfigImpactAnalyzerTest -Datt.skipFrontendUnitTests=true -Dsurefire.failIfNoSpecifiedTests=false test` — **PASS**, 35 tests.

### Revalidation on merged base `93ce6aa`

Run on branch `codex/issue-485-retired-authoring-current`, whose merge commit is `183008745c2c09005333002a39f760eaa6bd9629`:

- `mvn -pl att-worker,att-server -am -Dtest=CentralSourceSnapshotPolicyTest,SourceFileTransactionTest,ChangeSetPublisherTest,ConfigImpactAnalyzerTest,ServerRuntimeInspectionTest,ServerRuntimeValidationAggregationTest,SourceCandidateValidatorTest -Datt.skipFrontendUnitTests=true -Dsurefire.failIfNoSpecifiedTests=false test` — **PASS**, 100 focused server/engine tests across the seven selected suites. Frontend typecheck/build passed; Vitest was skipped by the explicit flag.
- `mvn -pl att-server -am -Dtest=CentralSourceSnapshotPolicyTest -Datt.skipFrontendUnitTests=true -Dsurefire.failIfNoSpecifiedTests=false test` — **PASS**, 4 policy tests, including the review-requested explicit old-behavior outcomes.
- `mvn -pl att-worker,att-server -am -Dtest=AuthenticationIntegrationTest#retiredSourceAuthoringPreservesAuthenticationCsrfAndReadContracts -Datt.skipFrontendUnitTests=true -Dsurefire.failIfNoSpecifiedTests=false test` — the ordinary sandbox attempt could not bind the local embedded Tomcat port (`SocketException: Operation not permitted`) and failed before the first HTTP request with `localhost:-1`. After approved escalation scoped to this test's localhost ephemeral Tomcat server, the same command **PASSed**: 1 test, 0 failures/errors; Tomcat bound `http-nio-auto-1-61525` and the authenticated retirement/read-contract requests completed.
- The run generated the untracked snapshot store `packages/.default.att-source-revisions-66f488d548bbab7948a3`. It was verified to contain only the test-generated store, with no symlinks or filesystem flags, then removed after restoring owner write permissions. The final worktree is clean; no tracked source or legacy data was deleted.

No legacy data cleanup, feature reactivation, production deployment, Phase 3 implementation, merge or formal acceptance is part of this inventory.

## 4D follow-up on the current PR candidate

At PR #489 head `73434cffd18bbce0cbd41fa9869d5acfd26a0d9a`, commit `ed9df9003cba0d8ba31ccdbeec0c7a1153473bb2` removes the Worker `authoring-source` dispatch and special raw-native-Testcase serializer. The three old private Worker request fields remain deprecated only to decode older private requests; there is no Worker handler for that action. Authenticated public retirement routes in `ApiServlet` remain, including their 410 behavior.

Commit `73434cffd18bbce0cbd41fa9869d5acfd26a0d9a` removes all unused `inspectAuthoring*` methods from the two Engine inspectors and deletes `AuthoringSourceSupport`, the package-private raw source reader. The safe `source`/`source-file` projection remains; only Native Excel `dataColumns` recognition/masking was extracted to `NativeExcelDataColumnsSupport`. `RetiredAuthoringInspectorApiTest` asserts the reader methods remain absent. The local focused Engine selection passed 87 tests with 0 failures/errors/skips. A full Engine run reported 1,345 tests, 0 assertion failures, 15 sandbox-denied local socket errors and 5 skips; the HTTP/SSH classes responsible for those socket errors passed 37/37 when rerun with only disposable localhost fixtures permitted. At this exact head, packaged Linux managed RUN passed CI `49112355267` job `151074927655` (1/1, zero skips); other Server/full distribution and Java 8 module jobs were still in progress when this note was updated.

The earlier disposable Worker rejection test `WorkerMainTest#retiredAuthoringSourceWorkerRequestCannotReturnRawPackageBytes` passed locally (1/1) before this commit; CI at predecessor `ec289c7e` also passed its Windows Java 8 job. The authenticated public 410 route remains. This is partial 4A retirement: Package/Config publication writers, activation services, startup revision stores, and legacy-reader boundaries remain for #474/#485/#486/#487 follow-up. It does not claim full Phase 4 acceptance.


## Current 4D integration status on PR #489

This update records the authoring-removal review on the integration branch for verified 4.7.0 base `464204d47e280f434631ac957623be65e0f25e19`. The current follow-up builds on reviewed parent `dfc20564eab14595cb9109644a8916db0ad3f6f0`; its source-transaction deletion and exact-head CI status are recorded below.

### Removed from the live product

- The 4.7.0 integration tree already deletes the online `ChangeSetPublisher`, `ChangeSetCandidateValidator`, `PackageManifestPublisher`, `ConfigImpactAnalyzer`, the package source archive importer, and their writer/review tests. Authenticated retired routes remain as narrow 410 responses.
- The final service-level SUT Metrics writer found by call-graph review had no caller in `ApiServlet` or `ServerRuntime`: `upsertSource`, `upsertMetricSource`, `upsertGroup`, `upsertProfile`, the four deletes, `saveCatalog`, its write guard, and its retired exception are removed. This closes the old catalog file write path rather than relying on its route being unreachable.
- The bounded legacy `sut-metrics-catalog.json` reader remains for existing data. Runtime Config source/profile reads, redacted views, connection Test, LOAD binding preview, Job/Schedule evidence and report reads remain available.

### Shared code retained by dependency

- `SourceFileTransaction`, `SourcePublicationLifecycle`, and `SourcePublicationHistory` still support source revision recovery, admission, Job/Schedule ownership and Phase 4B cleanup. They are not the retired browser authoring workflow.
- `ConfigActivationCoordinator` still supplies the protected read-only activation status for externally managed Runtime Config. `SourceAuthorizationPolicy` remains in the system-settings authorization path.
- RUN/DEBUG/LOAD execution drafts and editors remain operational execution inputs, not Package source drafts.

### Test review

- The former SUT Metrics edit/save/reload test is replaced with a legacy-profile read test that verifies the catalog bytes are unchanged by reading. The assertion that the now-deleted write API throws a read-only exception is removed.
- Runtime collection, threshold, Grafana offline-report and restart tests remain. A test-only fixture seeds bounded synthetic legacy catalog input; production code has no corresponding catalog writer.
- Retired-route tests distinguish missing CSRF, valid CSRF, anonymous, valid USER and wrong-role requests. Settings/browser checks first verify the read-only catalog is present and then verify editor controls and retired requests are absent.

Phase 4A and overall Phase 1–4 acceptance are not marked complete by this inventory update. Exact-head CI and integrated replacement evidence remain the acceptance source; Phase 5 remains separate.

### Source transaction writer and test cleanup on this follow-up

- Removed the unused SourceFileTransaction.withPackageWriterLocks API after retiring the Config publication fence, and removed the now-unreferenced source export wrapper. The old commit/commitWithAudit, candidate mutation and activation-rollback production APIs are removed with their callers. The SourceRevisionStore active-source export remains only because legacy durable transaction recovery uses it to restore an already-recorded revision.
- Kept read-only pin/refresh, retained revision access and retention, trusted recovery locks, legacy v1 transaction recovery, and revision journal v2–v5 recovery/audit replay. Candidate construction, apply/freeze and central snapshot pruning that served the retired publishers are gone.
- Removed tests that only exercised the deleted commit, live-publisher race, stale writer hashes and activation rollback APIs. Replaced them with live-source refresh and process-reader consistency coverage, plus synthetic committed v2/v5 journal recovery and retry coverage. SourceRevisionProbe now only observes read-only refresh behavior.
- The parent exact-head CI 49217437408 passed full distribution, packaged managed-source RUN, Process/Replay, frontend unit/build, Java 8 modules and Windows regressions, and Tomcat redeploy. Browser acceptance failed on the retired .att-sut-metrics-admin selector; the Server unit job was cancelled. Commit 7d6fe63 fixes that selector. Its follow-up CI exposed a broken inventory anchor and three test sources still using the removed writer API; their repair is recorded below.
- These deletions do not complete Phase 4 acceptance: managed DEBUG/LOAD/Schedule/Replay, full integrated lifecycle and legacy-writer retirement evidence remain open. Phase 1–4 acceptance stays NOT_RUN; Phase 5 remains separate.

### Repair after exact-head CI 49223206812

- Restored the original Markdown headings for the current-base review and 4D follow-up sections, preserving their existing fragment anchors.
- Kept the execution semantic-parity, central Config concurrency, and audit replay tests. The Package/Config tests now change only their disposable configured source files and trigger the existing pin/refresh path; the legacy audit test constructs an immutable ROLLED_BACK record directly instead of calling the removed writer-only copy helpers.
- Static review confirms no remaining SourceFileTransaction.Write/commit or AuditRecord.withOutcome/withActivationStatus references in those three test files.
- The current Dot workspace is read-only and the attached Mac is unavailable, so local documentation-gate and Maven testCompile could not be rerun before push. The exact-head CI must verify both after this repair; the earlier CI failure is not counted as a pass.
