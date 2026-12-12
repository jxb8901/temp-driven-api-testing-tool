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
| Worker/Engine raw source reads | `WorkerMain.java:534–570` retains `authoring-source` dispatch into `PackageResourceInspector.inspectAuthoring*` and `PackageConfigurationInspector` authoring methods. Other source operations include execution resolution and testcase snapshots. `AuthoringSourceSupport` also supplies native Excel source masking used by safe inspection. | The raw authoring dispatch is a stale-path candidate after producer search and #474. Preserve execution operations, safe inspection, redaction, `PackageResourceResolver`, and required testcase snapshot behavior. Do not delete whole inspectors or `SourceCandidateValidator`. |
| Studio/client | Current frontend has no `SourceAuthoringWorkspace` or authoring client methods; `ReadOnlyStudio.test.tsx` asserts old authoring paths are not requested. `source-authoring.cjs` covers read-only YAML, no authoring controls/requests and ordinary Run. `package-manifest.cjs` covers safe redacted source and comparison. Shared `CodeEditor` also powers execution parameter forms. | Main editing workspaces and client mutations are already retired. Keep Explorer, Source/Visual/Dependencies, Shared Config/Manifest, Testdata, Tool/Group, SUT Metrics, Validate, Run/Debug/Load, Saved LOAD, Schedules and Job operations. Remove only the legacy activation-status panel/API when #487 owns that contract. |

## Safe order for #485

1. Keep #474 as the destructive-removal gate. Inventory and pure policy extraction can proceed on the exact pinned base.
2. Extract shared central source limits and path predicates into one helper owned by #485. Keep `ChangeSetPublisher` compatibility names until #486 migrates its runtime consumers. Do not edit the `JobSourceClosureStore` version changed in the post-base Phase 3A commit.
3. With #474 evidence, remove the `authoring-source` Worker dispatch and authoring-only inspector methods only after proving no remaining producer; retain authenticated retired-route handling, safe inspection, masking, validation and execution flows.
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
