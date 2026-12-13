# Phase 4D test plan and Phase 5 migration handoff

Draft #489 integrates outstanding Phase 1–4 work under #453. Formal acceptance remains NOT_RUN. No migration or release is authorized.

## Latest candidate checkpoint

PR #489 is open as a draft against `4.7.0@464204d47e280f434631ac957623be65e0f25e19`; its checked remote head is `36493b2488613401f15f44003dbbc483f1501cca`. CI `49105732518` finished with 7/9 jobs passing. The Java 17 full-distribution and packaged managed RUN jobs both failed in `ServerWarUiIT#newLocalRunOwnsOneTreeAndCleansTerminalSource` while checking asynchronous terminal cleanup; the other Java 8, Server, frontend, Tomcat, Windows, and browser jobs passed. Commit `4e28b3ab` adds bounded waits for the failure receipt/tree/manifest and deletion reconciliation; the Linux CI retest is pending. Commit `ed9df900` removes the private Worker raw-source dispatch and adds a legacy-request non-disclosure regression. The public managed RUN smoke at prior head `bd106075` remains historical PASS only; current-head P4D-09 is FAIL pending retest. A local packaged non-managed RUN/LOAD archive selector passed under approved loopback access (1/1, zero skips); it does not cover managed ownership. Focused local Server tests passed 35/35 with 12 platform-gated skips; `WorkerMainTest#retiredAuthoringSourceWorkerRequestCannotReturnRawPackageBytes` passed 1/1. The complete `WorkerMainTest` suite on this macOS attachment had one failing subprocess-termination assertion. Treat it as NOT_VERIFIED here; the protected Linux Worker boundary must be verified on Linux CI.

Traceability: [#453](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/453), parent [#463](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/463), runtime workstream [#447](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/447), Phase 3 handoff [#474](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/474) / unmerged [#478](https://github.com/jxb8901/temp-driven-api-testing-tool/pull/478), Phase 4 owners [#485](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/485), [#486](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/486), [#487](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/487), and regression classifications [#466](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/466).

## Review and integration status

Review 6312861760 and follow-up 6313342868 apply to 08484c9d2a7d5d4706990478ff7854e77f433c0e. The following results cover de65df94928763f434449a9892cdc7e6829baa25 against 4.7.0 at 464204d47e280f434631ac957623be65e0f25e19. The later fifth cross-phase review is 6317473161; its retryable cleanup finding is covered by 07d3bea and follow-up 7666601453. CI evidence below is pinned to exact heads. Earlier evidence is historical; PASS applies only to the stated check.

| Issues | Merged PR and commit | Evidence and remaining work |
| --- | --- | --- |
| #464 / #465 / #466 | #469 a8068cb71, #471 7d4e22371, #470 eb52c9fe5 | PASS for earlier Studio GET, authenticated retirement and WAR asset subsets. R06 and the full candidate matrix remain NOT_RUN. |
| #448 / #449 / #467 / #468 | #472 8c9992aa0, #475 82b34d00d, #481 afd317865, #476 a040a8383 | PASS for live reads and Config revalidation in 639133d1. POST /validations returns a new digest after a live edit. GET of the previous record returns STALE. Both IDs and digests survive restart in H2. Selected native Case and browser coverage remain BLOCKED pending #468 retest. |
| #473 / #450 | #484 8eb5c6bc8, #480 d96b98fcf | PARTIAL. The default-off, package-allowlisted manual Case RUN path now reaches durable H2 ownership, protected Linux Worker dispatch, real result verification and terminal cleanup. Exact-head packaged CI `49103867406` at `bd106075` passed the public RUN storage smoke, including the no-new Package execution-copy check. Normal non-allowlisted RUNs retain the existing path. DEBUG, LOAD, Quick LOAD, scheduled RUN, Replay, restart during a live Job, and full #474 acceptance remain NOT_RUN. |
| #451 | #482 c46cd6fc9 | PASS for policy fixtures and the packaged manual Case RUN at `bd106075`: CI `49103867406` verified a protected Linux Worker, durable identity, PASS result, cancellation, assertion FAIL, and cleanup after verified exit. Full confidentiality/descendant matrix, live-process restart recovery, and broader command coverage remain pending; no wider enablement is claimed. |
| #452 | #488 93ce6aac9 | Accepted-byte provenance, restart, strict mismatch, restored-source, and current replay fixtures are in the passing Server replay job at `bd106075` (CI `49103867406`: 83 tests, 0 failures/errors, 3 skipped; `ServerRuntimeJobReplayTest`: 57 tests, 0 failures/errors, 3 skipped). Schedule provenance coverage is still on the existing scheduled-source path; managed Schedule/Replay handoff remains NOT_RUN. |
| #474 / #462 | #478 unmerged | PARTIAL. At exact head `bd106075`, packaged Linux CI `49103867406` passed the manual allowlisted Case RUN through the public API with durable ownership, real Worker, PASS/cancel/FAIL outcomes, terminal cleanup and no duplicate persistent source copy. DEBUG, LOAD, Quick LOAD, scheduled execution, Replay through the new managed owner, live restart, concurrent/edit-during-capture cases, and remaining #462 regressions are NOT_RUN. No Phase 3 acceptance is claimed. The #462 Run Now page now retains the validated review after the known 429 `ATT-SERVER-CAPACITY-EXCEEDED` rejection so the user can retry; stale/auth/other errors still clear the review and require validation. Local frontend regression passed 30/30 and TypeScript typecheck passed. |
| #485 / #486 / #487 | #492 5c592ee5a, #491 56ce258c8, #490 464204d47 | FAIL against the no-store target. Startup creates persistent stores. Replace consumers before removal and preserve historical readers. |
| #453 | #489 draft | Historical CI `48974462960` inventory failure was corrected by `1f52e9c7`; the clean documentation gate passed at `e1522808`. Review `6317473161`'s retryable RELEASED cleanup finding is addressed at the fixture boundary by `07d3bea` and follow-up `7666601453`. The pre-promotion probe failure from CI `49072974672` was fixed in remote head `490b5d3`; CI `49080158623` approval matching was corrected by `0c00e6b0`. Exact-head run `49087903160` for `d9a0242a` completed with 7/8 jobs successful, including the full-distribution job; the Server unit job failed in two tests after the public managed RUN launched the Worker. Result verification treated the in-container source path as a host path, and the queue-cancel counter counted the safe `java -version` isolation probe as a Worker launch. Commit `97393531` routes v3 integrity checks through the exact durable owner and counts only `WorkerMain` launches. Its exact-head CI `49090726669` exposed two fixture issues: the queue-cancel test's legacy flow lacked its `debug.yaml` input, and the legacy-readability assertion expected one Case although this fixture contains two. Its Server unit job failed; the full-distribution job was cancelled after the next head was pushed. Commit `74ad57ec` fixes both fixture assumptions. Exact-head CI `49091970660` then completed **6/8 jobs successfully**. The Server unit job failed one test because the FAIL-path assertion read its release receipt before asynchronous result finalization and cleanup. The full-distribution job errored in `ServerWarUiIT.newLocalRunOwnsOneTreeAndCleansTerminalSource` while writing `config/config.yaml`; its fixture had not created the parent directory. It stopped before making a public API request or starting a Job/Worker. Local follow-ups add a bounded wait for the FAIL receipt/removal and create the disposable config directory. On macOS, the targeted Server unit suite previously passed 7 tests with 4 Linux-only skips; the packaged Failsafe selector rebuilt and selected 1 test, which skipped under the Linux-only guard. These local checks do not validate the public packaged RUN. Exact-head Linux retest is pending; P4D-08 is **FAIL at `74ad57ec` pending retest**, P4D-09 is **BLOCKED / NOT_RUN at `74ad57ec` before any Job/Worker**, and Exact-head CI `49093851089` at `23edbf86` completed 6/8 jobs successfully. The Server unit job errored in `ManagedSourceStartupRecoveryTest.errorAndNeverDispatchedCancelReleaseWithTheirEvidence` because an immediate shell exit left `ProcessHandle.startInstant()` unavailable; the local fixture now delays exit briefly. The packaged public RUN endpoint returned 409 `ATT-SOURCE-IDENTITY-UNAVAILABLE` because `build.sh` embedded a short commit SHA while managed ownership requires 40 hexadecimal characters, so no Job or Worker was started. The follow-up supplies full `git rev-parse HEAD` without relaxing the gate. Local macOS recovery tests passed 11 and skipped 8 Linux-only checks. P4D-08 is **FAIL at `23edbf86` pending Linux retest**; P4D-09 is **BLOCKED / NOT_RUN at `23edbf86` before Job/Worker**; formal acceptance remains NOT_RUN. Latest exact-head CI `49095678204` at `325ca9df` passed 7/8 jobs; the full-distribution Failsafe run executed `ServerWarUiIT` (10 tests, 0 skips), and the new public RUN returned HTTP 202, but the test's external H2 observer failed with `No suitable driver found for jdbc:h2:file:...` before verifying the active owner, result, terminal cleanup, or restart. The follow-up explicitly loads H2 in the Failsafe caller; the exact-head Linux rerun must verify whether this addresses the observer failure. P4D-08 recovery/unit subset is PASS on `325ca9df`; P4D-09 remains **BLOCKED / NOT_RUN**; formal acceptance remains NOT_RUN. Latest CI `49102762721` at `b26113a7` gave the first packaged vertical-slice evidence: public `/jobs/run` returned 202, the test observed one H2 OWNED tree and a real Worker PID/start time, verified PASS output, then confirmed `WORKER_RESULT` receipt and tree/manifest cleanup. It then failed the no-new-legacy-store assertion: managed admission had created 136 files under the persistent Package `executions/<revision>` copy. The local follow-up uses the existing immutable Package revision pin for this managed Case RUN and adds a Linux Server assertion on the `executions/` count. Focused local regression: 1 passed, 2 Linux-only managed tests skipped; exact-head Linux retest is pending. Active cancellation, assertion FAIL, and restart checks did not run past the first source-state failure in that job. DEBUG/LOAD/Schedule/Replay, Phase 4 acceptance, and formal acceptance remain NOT_RUN. | At exact head `bd106075`, packaged managed Case RUN job `151047985343` passed 1/1 with 0 skips; process/replay job passed 83 tests with 0 failures/errors and 3 skips, Server unit/auth passed 796 tests with 0 failures/errors and 3 skips, and Java 8/Windows, Java 8/CLI-Engine-Worker, Tomcat, Frontend, and browser jobs had passed. Full distribution was still in `Verify assembled release` when this checkpoint was recorded. Working-tree follow-up: the unsupported-platform admission regression passed locally 1/1; `RunPage.test.tsx` passed 30/30 and frontend TypeScript typecheck passed.

P4D-03 follow-up owned by #467/#468 remains NOT_RUN for failed refresh after authorization, Current expiry, throttling, sensitive draft and definitionDigest exposure, and mixed-time SUT reads. #449/#474 own RUN versus LOAD source divergence. Repeat on one integrated build.

The managed command plan clears inherited environment variables and separates IPC and UTS. It still shares networking for SUT connections and starts with an empty tmpfs root and explicit system and runtime mounts. Dispatch is default-off and requires an explicit Package allowlist; the current manual Case RUN path also requires Linux, durable ownership, and a successful isolation probe. The exact Linux integration run and complete confidentiality/output contract still need hosted evidence before broader enablement. Plan assertions alone cannot establish isolation. The Worker checks 20,000 files, 64 MiB per file and 512 MiB combined before hashing and caps the separate plans payload at 128 MiB. End-to-end cost remains unmeasured.

### Packaged Worker fixture

CI 49051141347 passed all eight jobs at d6bca241 before this fixture was added. The Java 8 CI job packages the modules before verify. Use the same checkout for both commands on a Linux runner configured for bubblewrap.

~~~sh
mvn -B -pl att-worker -am package -DskipTests
ATT_TEST_MANAGED_MOUNT=1 mvn -B -pl att-worker -am -Dtest=WorkerManagedSourceHandoffGapTest -Dsurefire.failIfNoSpecifiedTests=false test
~~~

Require zero skips and a passing packagedManagedWorkerRunsSelectedWorkbookAndExits. It checks one log-only workbook Case, one matching RESULT with PASS, latest-run.yaml, a zero exit and an unchanged source digest. JUnit owns the disposable directory. The fixture supplies the v3 envelope directly. The Server queue, H2 owner release and restart remain outside this check. P4D-09 remains NOT_RUN.

### Historical fourth cross-phase review follow-up at `8be59fb4`

The review's three P1 findings have branch-local corrections. `d162bf34` keeps the new ownership capture behind the internal test probe so ordinary manual Case RUN continues on the supported legacy path when managed storage is unavailable; the ordinary path no longer creates a second managed staging copy. Its regression uses normal `submitRunDraft` with managed storage disabled and retains source validation. `f0ecb367` preflights every system mount source and destination against protected Package, Config and data roots, resolving aliases such as `/bin` before building the command. Fixtures reject both a protected descendant under `/usr` and a path reached through the `/bin` symlink. The Worker revision correction in this candidate sets the v3 execution identity to the durable approved mounted-closure digest. The managed Worker verifies that digest after verifying the mounted tree; legacy archive revision checks are unchanged. A fixture includes an unrelated resource omitted from the accepted closure, proves that the full Package index revision cannot validate that closure, accepts the approved digest and rejects stale or mismatched digests.

Focused local evidence on disposable macOS fixtures at that historical checkpoint: `ManagedSourceFilePlansOwnershipTest` 8/8, two selected `ServerRuntimeUnifiedRunTest` methods 2/2, `SourceSnapshotIsolationTest` 6 passed / 1 Linux-only test skipped, and `WorkerManagedSourceHandoffGapTest` 6/6. In CI run 49049872091 at `f0ecb367`, the full Server unit job reported 779 tests with 0 failures, 0 errors and 3 skips; `ServerRuntimeUnifiedRunTest` was 5/5 and `ManagedSourceFilePlansOwnershipTest` was 8/8. This hosted evidence covers the fixes at that head only. Public managed dispatch and terminal cleanup were added later; see the [current status table](#review-and-integration-status). P4D-09 and Phase 4 acceptance remain NOT_RUN.

Focused local rerun on disposable macOS fixtures passed 15 Java tests and four Python checks. No execution Job ran.

~~~sh
PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin mvn -B -q -pl att-server -am -Dtest=LiveSourceReplayProvenanceTest,WorkerManagedSourceHandoffGapTest,SourceSnapshotIsolationTest,ApiServletIntegratedLimitsTest#configValidationTracksLiveEditsWithoutPublishingOrReplacingHistory+liveReadApisObserveExternalPackageAndGlobalConfigEditsWithoutMovingRevisionPointers,JobSourceClosureStoreTest#provenanceRestorationReadsCanonicalRevisionsAndLegacyAliases+retainedPackageAndConfigTreesFenceDispatchAndSurviveStoreRestart -Dsurefire.failIfNoSpecifiedTests=false -Datt.skipFrontendUnitTests=true test
python3 -B tools/test_source_state_manifest.py
python3 -B tools/verify_documentation.py
~~~

### Managed source verification follow-up

At 59a3e4b52431909794eed3b46b1d51e1c4d954ae, the shared v2 encoder from 9eb7dec6 compares the managed tree to the requested digest before the Worker opens the verified plan bytes. The #450 scratch fixture reads the durable H2 BOUND handle and digest, verifies the OWNED tree after live edits and rejects the changed live tree. The ownership coordinator still refuses queue exposure. Actual submission must supply the digest and plan identity from trusted durable state. The tests do not establish that production link.

~~~sh
PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin mvn -B -q -pl att-server -am -Dtest=ManagedWorkerSourceResolverTest#realH2OwnedJobResolvesWithoutLiveSourceFallback,ManagedSourceOwnershipHandoffTest#coordinatorAcknowledgesPromotedSourceAndKeepsQueueClosedUntilOwned,LiveSourceIdentityTest,LiveSourceStagingTest#stagesApprovedFileExpressionPlansAsPrivateSiblingMetadata,LiveSourceReplayProvenanceTest,WorkerManagedSourceHandoffGapTest,SourceSnapshotIsolationTest,ApiServletIntegratedLimitsTest#configValidationTracksLiveEditsWithoutPublishingOrReplacingHistory+liveReadApisObserveExternalPackageAndGlobalConfigEditsWithoutMovingRevisionPointers,JobSourceClosureStoreTest#provenanceRestorationReadsCanonicalRevisionsAndLegacyAliases+retainedPackageAndConfigTreesFenceDispatchAndSurviveStoreRestart -Dsurefire.failIfNoSpecifiedTests=false -Datt.skipFrontendUnitTests=true test
~~~

Local result on macOS was 26 passed and one Linux-only skip. The Java 8 CI job sets ATT_TEST_MANAGED_MOUNT=1 for the bubblewrap fixture in ab2dbf76. Check the named test linuxManagedMountProtectsScratchInputsAndAllowsOnlyJobOutput in the Surefire results. It checks a child JVM with disposable inputs and output. The full packaged Job path remains BLOCKED. Run 48995939906 passed the documentation release gate on ab2dbf76.

## Current upstream integration checkpoint

The current official `4.7.0` tip is `464204d47e280f434631ac957623be65e0f25e19`; this branch merged it in `cb801f40`. The original requested baseline remains `c46cd6fc98f45e5183365d7c57ba9e31ef42da11`. The intervening upstream history adds 23 files with 1,161 insertions and 69 deletions, including scoped 4A/4B/4C increments:

- [Phase 4A PR #492](https://github.com/jxb8901/temp-driven-api-testing-tool/pull/492) extracts shared snapshot policy and tests while retaining compatibility helpers; it does not remove the authoring implementation or legacy data.
- [Phase 4B PR #491](https://github.com/jxb8901/temp-driven-api-testing-tool/pull/491) adds a source-store inventory only. Its handoff says `submit` still clears managed-source fields and WorkerMain rejects managed handles, so the replacement runtime admission path is not integrated.
- [Phase 4C PR #490](https://github.com/jxb8901/temp-driven-api-testing-tool/pull/490) records retired-contract compatibility tests and documentation. Its body says no production behavior, ACL, defaults, DTOs, or routes changed.

Those PRs are merged, but [Phase 4A issue #485](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/485), [Phase 4B issue #486](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/486), and [Phase 4C issue #487](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/487) remain open. Treat their evidence as scoped increments, not completion of the phase requirements. The 4D branch now contains a default-off RUN bridge. On `325ca9df`, the packaged public endpoint accepted a local Case RUN, but the test failed before verifying the H2 owner, Worker result, terminal cleanup, or restart because its Failsafe-side H2 observer did not load the JDBC driver. No complete Phase 4 candidate is ready for acceptance.

## Observed 4A–4C runtime dependencies at this branch head

Product-code audit baseline: `1cf25cd0513003c896e3f5a7b6f626ffb293626c`. These source locations are a deletion/handoff inventory, not approval to remove code before its replacement is integrated.

| Workstream | Current call-site evidence | Completion gate |
| --- | --- | --- |
| 4A authoring implementation | `att-server/src/main/java/att/server/ServerRuntime.java:281–309` constructs `SourceFileTransaction`, registers Package/Config roots and runs startup recovery. `ServerRuntime.java:535–563` still constructs `ChangeSetPublisher` with editor authorization, impact gate, history and audit adapters. `ApiServlet.java:101` returns the retired 410 contract, but the service graph remains. `ServerConfig.java:191–205` still parses and warns on the retired flags. | **BLOCKED** for implementation deletion until Phase 3 consumers and read-only/runtime behavior are integrated and tested; this is an explicit #485 prerequisite. Keep the 410 route/auth behavior and backward-compatible inert flags. |
| 4B persistent writers and duplicate execution source | `ServerRuntime` still opens both `JobSourceClosureStore` and `ManagedSourcePromotionStore`. The default-off, allowlisted manual Case RUN now reaches its protected Worker through the public route. CI `49102762721` observed H2 BOUND/OWNED, real Worker identity, PASS output and verified cleanup, but failed the no-new-legacy-store check after creating a full persistent Package `executions/<revision>` copy. A follow-up reuses the existing immutable Package revision pin for this managed path; Linux retest is pending. Other RUN forms and DEBUG/LOAD/Schedule/Replay retain existing paths. `releaseStoppedWorker` routes managed terminal jobs through verified release/recovery when ownership exists. Legacy leases, archives, retention and Schedule leases remain active. | **BLOCKED** for old-writer/lease removal until the exact Linux storage smoke and restart pass, other execution types and #474 evidence are complete, and no-new-legacy-copy behavior is confirmed. No compatibility writer or historical reader is removed based on this one opt-in route. |
| 4C public contracts/config | `ServerConfig.java:191–205` keeps old editing flags inert with warnings; retired routes return 410. The supported DTO/schema/capability/config surface still needs an inventory against actual remaining readers and upgrade requirements. | **BLOCKED** for contract removal until the Phase 2/3 source and execution contracts are integrated; #487 owns EN/ZH schema/default/client/config consistency. Preserve old flags as ignored until that compatibility audit is complete. |

This call graph is why the PRs #490–492 and the branch-local provenance correction are not completion of 4A–4C. No destructive data action, authoring implementation deletion, or legacy reader removal has been performed here.

## Checkpoint and decision

| Item | Evidence |
| --- | --- |
| Repository and worktree | jxb8901/temp-driven-api-testing-tool; /Users/jeffrey/dev/att-issue-453-phase4d-test-plan |
| Requested baseline | 4.7.0 branch at c46cd6fc98f45e5183365d7c57ba9e31ef42da11 |
| Initial worktree state | The original `2fd419c` checkout was preserved on local branch `codex/issue-453-phase4d-sync-490b`; it was clean before the merge resolution. Remote `490b5d3` was merged and its staged/unstaged resolution changes are included in this candidate. |
| Local runtime | macOS 26.1 ARM64, Maven 3.9.16, host Java 26.0.1. Maven's frontend plugin provisioned Node 22.22.2 / npm 10.9.0 for the focused test run. The repository parent POM still reports version 4.6.2 at this checkpoint. |
| Phase 4 status | The scoped PRs #492/#491/#490 are merged on current `4.7.0`; issues #485/#486/#487 remain open. No complete integrated Phase 4 candidate is ready for acceptance. |
| Current branch sync | Official `4.7.0` at `464204d47e280f434631ac957623be65e0f25e19`, merged by `cb801f40`. Earlier baseline results and current follow-up results are recorded separately below. |
| Local distribution build | PASS, packaging only, on product-code commit `ef04b15d` (test diagnostic commit `64e028f4` was also checked out); full 10-module packaging completed successfully in 25.077 seconds on 2026-12-12. Maven still packages version 4.6.2. See the [distribution artifact hashes](#distribution-artifact-hashes). This does not test a Phase 4 deletion candidate or grant acceptance. |
| Phase 3 handoff status | #474 is open. Its draft PR #478 is open and unmerged at head 1ceb5f01393cbb8b9ae5a1d67ea6b9ab2c58d3c1, based on 8c9992aa0a23999325a2cc74d6619a5a5e4d94ce. The PR body reports 9 synthetic harness tests at checkpoint 0a69256d6fc4a86971beb86079b96092e475fbcf. It explicitly leaves RUN, DEBUG, LOAD, Quick LOAD, scheduled occurrences, and strict/latest replay pending integration; it does not exercise H2, ServerRuntime submission, queue/Worker integration, OS sandbox enforcement, or a real WAR. The PR has no submitted reviews. |
| Latest completed remote CI candidate | PR head `23edbf868d530dc0cb7d50140d17a9e0790bb393`, run `49093851089`, completed with 6/8 jobs successful. Server unit failed one process-identity fixture because an immediate shell exit made `ProcessHandle.startInstant()` unavailable. Full distribution reached the packaged public RUN endpoint but returned 409 `ATT-SOURCE-IDENTITY-UNAVAILABLE`: the release build embedded a short Git SHA, while managed ownership requires a verified 40-character commit. No Job or Worker was created. The follow-up holds the synthetic process briefly and changes the release build to embed full `git rev-parse HEAD`; exact-head Linux retest is pending. |
| Local follow-up | `PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin mvn -B -ntp -pl att-server -am -Datt.skipFrontendUnitTests=true -Dtest=ServerRuntimeUnifiedRunTest,ManagedSourceStartupRecoveryTest,JobSourceOwnershipHandoffCoordinatorTest -Dsurefire.failIfNoSpecifiedTests=false test` passed: 37 tests, 0 failures/errors, 12 skipped. The subsequent targeted `ServerRuntimeUnifiedRunTest` passed 7 tests with 4 Linux-only skips after the fixture/polling changes. macOS does not run the Linux managed-dispatch tests; this is compile/focused regression evidence, not verification of the fix. |
| Acceptance decision | NOT_RUN. The candidate is still draft; the allowlisted RUN integration needs a passing exact-head Linux result and packaged/restart checks, and 4A/4B/4C completion and the full #474 handoff are unfinished. Do not infer Phase 3 or Phase 4 acceptance from one runtime fixture. |

### Distribution artifact hashes

The latest command completed with `BUILD SUCCESS` in 25.077 seconds. Tests were skipped for packaging. The artifacts were built from product-code commit `ef04b15d`; sizes and SHA-256:

| Artifact | Size | SHA-256 |
| --- | ---: | --- |
| `att-server/target/att-server-4.6.2.war` | 10,296,291 bytes | `3b701251370dbfb3efeae543935cab87442b3f7bd1f34e3ef8e11b92c2cd5a15` |
| `att-dist/target/att-4.6.2-modules.jar` | 2,269,223 bytes | `770f962a832d7ab1acedce5c544db477f4c0a80d395647d2eae2d1b0234931e6` |
| `att-dist/target/att-4.6.2-local.tar.gz` | 24,760,300 bytes | `081c88a64e63b8ea610a0010c76c113e43c9fa4fd9279ebed580fe4ac462f1bb` |
| `att-dist/target/att-4.6.2-server.tar.gz` | 10,303,017 bytes | `be8daf6643c61f0a0c6d83cb44313d4c510e2f036f7968cbfa928c479565cbcf` |
| `att-dist/target/att-4.6.2-src.tar.gz` | 13,534,804 bytes | `fcb93fcd538f86f1d02d7938400cf11c185d896c4b7db5aedfb96a1fe7e053f8` |

These artifacts are earlier packaging evidence, not a packaged Phase 4 candidate. Later ServerRuntime code adds a default-off managed Case RUN path, but the latest Linux test rejects before durable H2 ownership; these hashes do not cover the current integration candidate.

## Branch-local replay provenance correction

New Job and Schedule replay provenance is now derived from the exact accepted `JobSourceClosureStore.SourceSnapshot`; live Package/Config bytes are not re-read to produce the recorded digest. The accepted package/config path lists must match the requested closure, and the captured tree is reverified before provenance is saved. A disposable divergence unit test passes, including rejection of a requested path outside the accepted closure. The Job/Schedule integration tests are **BLOCKED locally** before admission: macOS `SourceSnapshotIsolation.verifyAvailable` reports that the OS-enforced Worker source boundary is unavailable, so neither test accepted a Job or started a Worker. This correction does not integrate the Phase 3 dispatch/ownership path or satisfy Phase 4 acceptance.

Exact local checks:

~~~sh
export PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin
mvn -pl att-server -am -Dtest=LiveSourceReplayProvenanceTest -Dsurefire.failIfNoSpecifiedTests=false -Datt.gitCommit=0123456789abcdef0123456789abcdef01234567 test
mvn -pl att-server -am -Dtest='ServerRuntimeJobReplayTest#liveSourceProvenanceSurvivesRestartAndRejectsStrictMismatchWithoutFallback+scheduleOccurrenceUsesRecordedLiveSourceAndMetadataEditKeepsIt' -Dsurefire.failIfNoSpecifiedTests=false -Datt.gitCommit=0123456789abcdef0123456789abcdef01234567 test
~~~

The first command passed 1/1 test. The second command executed 2 tests and both stopped at the source-isolation precondition before Job acceptance. `-Datt.gitCommit` supplies a known test-build identity so the existing replay tests do not short-circuit.

Additional safe checks on this branch:

~~~sh
export PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin
mvn -pl att-server,att-worker,att-engine -am -Dtest=ManagedSourceOwnershipHandoffTest,ManagedSourceStartupRecoveryTest,WorkerManagedSourceHandoffGapTest,SourceSnapshotIsolationTest -Dsurefire.failIfNoSpecifiedTests=false -Datt.gitCommit=0123456789abcdef0123456789abcdef01234567 -Datt.skipFrontendUnitTests=true test
mvn -pl att-server -am -Dtest=ApiServletIntegratedLimitsTest#sutMetricsRoutesEnforceAdminWritesBoundBodiesAndFilterSourcesForReaders -Dsurefire.failIfNoSpecifiedTests=false -Datt.skipFrontendUnitTests=true test
~~~

**PASS**: 21 focused ownership, startup-recovery, Worker fail-closed, and isolation-policy fixture tests; **PASS**: the in-process SUT Metrics retired-write/read-redaction servlet test (1/1). These tests use disposable fixtures and do not launch a Worker. They are not P4D-08 ownership/process-cleanup acceptance or P4D-09 new-Job storage-effect evidence.

PR #482's current handoff text also leaves managed-direct Worker dispatch disabled and names #474's OS-enforced isolation, sibling-store visibility, writable-output, and descendant-cleanup proof as outstanding. A read-only audit of local Phase 3 refs found they are based on older merge base `82b34d00`; a dry-run merge into this branch conflicts in the isolation, ownership, JobStore, and Worker contract files. This candidate branch still does not wire the helpers into ServerRuntime admission or dispatch, so the managed path stays fail-closed and Phase 3 is not complete.

## Current branch follow-up checks

Commit `ef04b15d` adds preparatory managed-source handoff primitives: a private sibling `file-plans.bin` snapshot with digest, permission, and cleanup coverage; Worker v3 managed-tree validation and unchanged checks; a Linux bubblewrap command-plan test seam; and Server request sanitization for the new digest field. The Worker gap fixture confirms a managed request without a Server boundary is rejected. **These changes do not connect `ServerRuntime.submit`, Job ownership, the queue, or Worker launch; no managed Job has been accepted or dispatched.** Commit `64e028f4` adds counters to the flaky R06 assertion message; it does not alter load behavior.

Checks run on 2026-12-12 from this branch:

~~~sh
export PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin
mvn -B -pl att-server -am -Dtest=ServerJobStorageTest,LiveSourceStagingTest,ManagedSourceOwnershipHandoffTest,ManagedSourceStartupRecoveryTest,ManagedWorkerSourceResolverTest -Dsurefire.failIfNoSpecifiedTests=false test
mvn -B -pl att-worker -am -Dtest=SourceSnapshotIsolationTest,WorkerMainTest#sourceSnapshotProtocolRequiresSnapshotAndRejectsV1Downgrade,WorkerManagedSourceHandoffGapTest,MultiWorkloadRuntimeTest#coordinatedRunKeepsPerWorkloadSuccessCapsIndependent -Dsurefire.failIfNoSpecifiedTests=false test
mvn -B -pl att-worker -am -Dtest=WorkerMainTest#terminatingWorkerStopsAnActiveCommandBackedTool -Dsurefire.failIfNoSpecifiedTests=false test
mvn -B -DskipTests -Datt.skipFrontendUnitTests=true -Datt.skipJava8ModuleTests=true -Datt.skipServerUnitTests=true -pl att-dist -am package
~~~

| Result | Evidence | Limit |
| --- | --- | --- |
| PASS | Server focused reactor: 70 tests. Maven also built the UI and passed 63 Vitest files / 602 tests; bundle budget was 151172 / 153600 gzip bytes. | Disposable fixtures only; no Worker Job dispatched. |
| PASS | Worker/Engine selectors: 11 tests (5 isolation, 1 R06, 1 Worker protocol, 4 fail-closed handoff). | R06 passed this run; an earlier run had the same counter assertion fail, and product behavior was not changed. The flakiness remains unresolved. |
| FAIL, local sandbox limitation observed | `terminatingWorkerStopsAnActiveCommandBackedTool`: 1 test, assertion failed because the child wrote its completion marker after the Worker was terminated. This attached macOS sandbox denied `ProcessHandle.descendants()` (`sysctl failed: Operation not permitted`) and also denied launching the `ps` fallback (`Exec failed: Operation not permitted`). | This result does not prove descendant cleanup. Recheck on an authorized host that permits process-tree inspection/signalling; do not waive this #474 evidence. |
| PASS, packaging only | Full 10-module `att-dist -am package`, `BUILD SUCCESS` in 25.077 seconds, tests skipped. Current artifact SHA-256 values are above. | Not a packaged-runtime smoke or acceptance candidate. |

At this historical code audit, the production call path still used the legacy lease/archive and refused managed launch. Later commits add an opt-in managed Case RUN branch, but the latest exact-head Linux run shows it failing before durable ownership. 4A/4B/4C deletion and formal Phase 4 acceptance therefore remain **BLOCKED / NOT_RUN**. The direct packaged Job storage smoke, read-only and retired-route runtime matrix, old-archive reader check, and fresh/legacy-copy filesystem/H2 comparisons have not been completed.

## Baseline checks run here

These results characterize the requested baseline only. They do not test the Phase 4 deletion candidate.

| Result | Command / evidence | Meaning |
| --- | --- | --- |
| PASS, baseline only | Run the [focused in-process servlet check](#focused-in-process-servlet-check) | Full Maven reactor test-phase succeeded. The selected in-process servlet test passed 1/1. The Maven lifecycle also built the frontend and passed 63 Vitest files / 602 tests; bundle budget was 151172 / 153600 gzip bytes. The servlet fixture verified retired SUT Metrics POST/DELETE requests return 410 with ATT-SOURCE-AUTHORING-RETIRED, while an authorized reader GET returns 200, private/no-store, and redacts URL/token values. It used disposable test data and ran no Job or external service request. |
| BLOCKED, baseline only | Attempt the [embedded-Tomcat check](#embedded-tomcat-check) | Embedded Tomcat could not bind its ephemeral localhost socket: java.net.SocketException: Operation not permitted. No HTTP request reached the fixture. This is a sandbox limitation, not a product failure. |
| PASS, packaging only | `mvn -B -DskipTests -Datt.skipFrontendUnitTests=true -Datt.skipJava8ModuleTests=true -Datt.skipServerUnitTests=true -pl att-dist -am package` | Full 10-module Maven reactor packaged the WAR, module JAR, and local/server/source distribution archives. No tests ran. Maven reported `BUILD SUCCESS` in 18.007 seconds. Artifacts: `att-server/target/att-server-4.6.2.war` SHA-256 `dddd31cd1f6691bb9398951e84684636047142309ef5bcf4e9a67cd54b268273`; `att-dist/target/att-4.6.2-modules.jar` `355c7e775cff4808b9371ff6a6c3e5a7bf06d632fca66cfb76b40ace67be7008`; `att-dist/target/att-4.6.2-local.tar.gz` `511d1f40121dad47728818f2200025a0dcd2655be5419de007a6e6579b14610a`; `att-dist/target/att-4.6.2-server.tar.gz` `117eecde65b5d0d7da0ef6bdad147580e908f3dd7923553878e3f30c3f297ca4`; `att-dist/target/att-4.6.2-src.tar.gz` `736c9a0279f9a6b940174c67ccd1e9ece0e550326bf34c3b5446ca2a900e77fc`. Packaging evidence only; the current branch is not a completed 4A–4C candidate. |
| NOT_RUN | Packaged-WAR UI/API smoke, fresh/restart filesystem and H2 comparison, old archive read, active-owner cleanup, 4A/4B/4C candidate regression, migration, and formal acceptance | No integrated candidate was available. This task did not run real Jobs, mutate legacy data, reproduce faults/exploits, or run final acceptance. |

### Focused in-process servlet check

~~~sh
export PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin
mvn -B -Dtest=ApiServletIntegratedLimitsTest#sutMetricsRoutesEnforceAdminWritesBoundBodiesAndFilterSourcesForReaders -Dsurefire.failIfNoSpecifiedTests=false test
~~~

### Embedded-Tomcat check

Attempted but blocked by the sandbox:

~~~sh
export PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin
mvn -B -Dtest=AuthenticationIntegrationTest#retiredSourceAuthoringPreservesAuthenticationCsrfAndReadContracts -Dsurefire.failIfNoSpecifiedTests=false test
~~~

The local socket restriction means the embedded-Tomcat test cannot substitute for packaged runtime evidence. Maven test did not run Failsafe's ServerWarUiIT. Save test reports and sanitized output with the candidate SHA when these checks are rerun on an authorized host.

## Test protocol

### Preconditions

1. Pin the exact integrated candidate SHA and record the merge SHAs for #485/#486/#487. Confirm those changes have independent reviews and that no uncommitted source edits are included.
2. Link #474's actual integrated evidence and unresolved findings. Its owner must report the exact tested SHA, environment, packaged artifact, real workflow coverage, isolation/ownership evidence, and explicitly deferred tests. Missing evidence stays BLOCKED.
3. Use a non-root account, a unique temporary ATT home, a temporary H2 data directory, copied/synthetic Package and Global Config fixtures, and non-production credentials. Use local inert fixture URLs only. Keep the original fixture and any legacy copy read-only.
4. Do not run the actual migration, delete historical stores, submit production Jobs, send traffic to an external service, or reproduce a fault/exploit. After the integrated Phase 3 handoff exists, Phase 4 storage verification must include separately controlled inert local Job fixtures on a disposable install. Use only loopback fixture endpoints and copied/synthetic Package/Config trees; shut down the fixture server and remove only its scratch install after saving evidence. If the candidate or runner cannot support that direct check, mark it BLOCKED rather than substituting synthetic ownership metadata.
5. Record candidate SHA, WAR/distribution SHA-256, Java/Maven/Tomcat versions, test command, test IDs, environment, stdout/stderr, counts, and sanitized artifact paths. Do not retain credentials, source bodies, or secret values in evidence.

### Test register

| ID | Check and exact entry point | Prerequisites and expected evidence | Status at this checkpoint |
| --- | --- | --- | --- |
| P4D-00 | Pin and inspect candidate: git status --porcelain=v1; git rev-parse HEAD; git diff --check &lt;BASELINE_SHA&gt;..HEAD | Integrated 4A/4B/4C commits. Save exact SHA, clean status, review links, git diff --name-status, and symbol/call-site inventory. Count before/after classes, routes, writers, config options, DTO fields, dependencies, and modules; state why every remaining adapter/reader stays. Do not set an arbitrary line-count target. | BLOCKED: current 4.7.0 contains scoped #492/#491/#490 increments only; owner issues remain open and no complete candidate is ready |
| P4D-01 | Build distribution: run the [distribution build command](#distribution-build-command) | Save successful Maven summary, WAR at att-server/target/att-server-&lt;version&gt;.war, assembled modules/local/server archives under att-dist/target, and SHA-256 for each. This is a build check, not test or acceptance evidence. | PASS for packaging on branch product-code head `1cf25cd0513003c896e3f5a7b6f626ffb293626c`; no tests ran. NOT evidence for an integrated Phase 4 candidate. See [distribution artifact hashes](#distribution-artifact-hashes). |
| P4D-02 | Retired route/auth boundary: execute the [retired-route/auth command](#retired-route-auth-command) | On a runner permitted to bind localhost, use old editing flags set true in the disposable config. Enumerate old Package and Config authoring/history/change-set URLs and authoring-only POST/DELETE routes; expect authenticated retired operations to return 410 / ATT-SOURCE-AUTHORING-RETIRED, with the existing unauthenticated/unauthorized auth boundary preserved. Capture route, role, method, status, error code, and before/after fixture inventory. | PASS for the authenticated Tomcat selector (1/1) with loopback permitted on 6900b2ce. Full candidate matrix NOT_RUN. Current-branch in-process SUT Metrics subset PASS (1/1); PR #492 reports a separate 1/1 authenticated-route rerun, not the full route matrix. |
| P4D-03 | Safe read-only API behavior: rerun P4D-02 plus the [focused in-process servlet check](#focused-in-process-servlet-check) | Exercise only GET views for registered Package and Shared Config, Manifest, source/visual/dependency, File-expression references, Testdata, Tool/Group, LOAD/SUT Metrics. Expected: successful authorized reads; Studio read-view paths use only GET; Refresh/Validate follow their documented non-publishing contract; no authoring endpoint requests, secret/server-path disclosure, or source publish/history write. Record request list, redaction assertions, and cache/auth headers. | Current-branch PASS for the focused in-process SUT Metrics subset (1/1); full safe-read matrix NOT_RUN |
| P4D-04 | Studio read-only request contract: from att-web/frontend execute the [frontend read-only request command](#frontend-read-only-request-test) | Store Vitest report. Expect all methods GET and no calls to authoring-source, change-sets, source-history, drafts, native-testcase-preview, editors, or retired resource mutation paths. Follow with the packaged UI route on the integrated candidate. | PASS as part of baseline frontend suite; candidate NOT_RUN |
| P4D-05 | Packaged runtime smoke: run the [packaged-WAR UI command](#packaged-war-ui-command) | Run only this packaged, non-root-context static/authenticated UI test on a runner that permits loopback. It must not invoke a Job or Schedule. Save WAR SHA, context path, role, requested URLs/statuses, and Tomcat stop result. Separately run P4D-02 on the same candidate to prove retired routes through the API contract. | PASS on the branch with loopback permitted (1/1). Integrated candidate NOT_RUN |
| P4D-06 | Fresh scratch start/restart + source-store comparison | Use an empty scratch install and a separate sanitized legacy fixture. Get the actual Package and registered Global Config roots and resolved managed source/staging/metadata roots from candidate configuration/runtime; do not infer them from `dataDir`. Run the [manifest fixture test](#manifest-fixture-test), then capture `lstat` manifests and read-only H2 counts before first start, after read-only View/Refresh/Validate, after clean stop, and after restart. The manifest records regular-file hashes/bytes, `lstat` modes/executable bits, and symlink targets without following links; it covers revision/history/archive paths plus `data/source-transactions`. For a fresh install expect no revision/history/archive/journal writes from these read-only operations. For a legacy copy expect every pre-existing legacy path, row, byte, mode, and link target to remain unchanged. Any added journal/tree or changed mode/link target is a diff and fails this row. Save before/after manifests, H2 query output, logs, resolved roots, and candidate SHA. | [Read and refresh subset](#read-and-refresh-subset) PASS. Fresh startup still creates revision stores. Integrated candidate and legacy copy NOT_RUN. |
| P4D-07 | Legacy readable paths | With a sanitized copy only, verify the documented reader can list historical Job/source provenance, permitted old archive-backed Job/Schedule/Replay records, artifacts and testcase XML snapshots. Verify missing/corrupt legacy source has an explicit error and never silently resolves latest source. Preserve live-versus-active divergence unchanged and report it; do not reconcile it. Save record IDs, status/error codes, archive digest, and file hashes. | NOT_RUN; wait for the integrated Phase 3 handoff and the integrated 4B reader boundary |
| P4D-08 | Active Job ownership and cleanup fixture | On the default-off, allowlisted Linux Case RUN route, use a temporary H2/JobStore and real promotion/ownership adapters against disposable source trees. Verify one persisted queued/running owner, trusted v3 request, process identity and descendant quiescence; test PASS/FAIL, prelaunch cancel, restart after durable release and idempotent retry. Record H2 rows, handle/digest, tree count/bytes, result and cleanup outcome. Unknown process or ownership evidence must retain the source. Do not use fake OS PIDs as process-quiescence proof. This fixture supplements, but cannot replace, P4D-09. | Exact-head Server unit CI `49103867406` passed `ManagedSourceStartupRecoveryTest` 19/19 with 0 skips at `bd106075`, including terminal receipt, interrupted cleanup retry, unknown-evidence retention, and restart/readability cases. This does not prove restart while a live Worker is executing or replace the packaged P4D-09 smoke. |
| P4D-09 | New local Job storage-effect smoke | On the exact integrated Phase 3 + Phase 4 candidate in a disposable non-root packaged install, submit synthetic local RUNs through the supported API. Observe DB and filesystem at accepted/queued, running, terminal, and restart checkpoints. The packaged fixture covers a PASS, a RUN cancelled while its Worker is active, and an assertion FAIL; verify exact H2/manifest ownership while active, the result or verified-termination receipt, and removal of only each Job's tree. Expect no old revision/archive/history write or terminal source/owner leak. Repeat representative DEBUG, LOAD, scheduled occurrence, and strict/latest replay only where their Phase 2/3 callers use the changed admission path; record each workflow separately and do not substitute a second soak. Save API responses, Job IDs, H2 before/after rows, manifest diffs, worker-process ownership/cleanup evidence and logs. Production Jobs and external service calls are prohibited. If no packaged candidate, trusted worker isolation, or safe loopback fixture exists, this direct row is BLOCKED and Phase 4 acceptance is blocked. | Historical **PASS at `bd106075`** (CI `49103867406`, job `151047985343`, 1/1, zero skips) covered public `/api/v1/jobs/run`, H2 ownership, PASS/cancel/FAIL, terminal cleanup, restart readability, and no new Package execution copy. The latest checked candidate `36493b24` **FAILed** in CI `49105732518` in two jobs on asynchronous cleanup assertions. This worktree has bounded retry/wait fixes but the candidate retest is pending. DEBUG/LOAD/Quick LOAD/Schedule/Replay and formal Phase 4 acceptance remain NOT_RUN. |
| P4D-10 | Baseline-based regression classification | Compare equivalent #466 baseline and integrated candidate for directly affected read/auth/config, Validate, RUN/DEBUG/LOAD forms, Schedule/Replay readers, Job history/artifacts, CLI, and operational settings. Use PASS/FIXED/KNOWN-FAIL/BLOCKED/REGRESSION/EXPECTED REMOVAL exactly as #466 defines. | NOT_RUN; candidate absent |
| P4D-11 | EN/ZH terminology and config audit | After the [Phase 4C contract/config issue #487](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/487) is complete, inspect API/DTO/schema/config/defaults/examples and English/Traditional Chinese docs. Confirm no supported editing/publication/active-revision knob can restore a writer; keep trusted roots, environment and auth policy, Job provenance, temporary limits, and required legacy-reader compatibility. Save changed-file list and key/field matrix. | BLOCKED: #487 remains open; PR #490 is a scoped compatibility test/documentation increment and changes no production DTO, route, or defaults. |
| P4D-12 | Phase 4D decision | All directly affected contract, security and data-safety checks pass; P4D-09 runs on the integrated candidate; no new/worsened/unclassified regression; any blocked row has a named owner and retest milestone. Phase 5 migration work is still separate and release remains unauthorized. | NOT_RUN |

Exact future commands:

### Distribution build command

~~~sh
export PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin
mvn -B -DskipTests -Datt.skipFrontendUnitTests=true -Datt.skipJava8ModuleTests=true -Datt.skipServerUnitTests=true -pl att-dist -am package
~~~

### Retired route auth command

~~~sh
export PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin
mvn -B -Dtest=AuthenticationIntegrationTest#retiredSourceAuthoringPreservesAuthenticationCsrfAndReadContracts -Dsurefire.failIfNoSpecifiedTests=false test
~~~

### Frontend read-only request test

~~~sh
export PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin
cd att-web/frontend
npm ci
npm test -- src/ReadOnlyStudio.test.tsx
~~~

### Packaged-WAR UI command

~~~sh
export PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin
mvn -B -q -pl att-server -am -Datt.skipServerUnitTests=true -Datt.skipFrontendUnitTests=true -Datt.skipJava8ModuleTests=true -Dit.test=ServerWarUiIT#packagedWarReadOnlyStudioAssets verify
~~~

The earlier selector packagedWarServesAuthenticatedUiAssetsUnderNonRootContext creates a Schedule. Use packagedWarReadOnlyStudioAssets for P4D-05. It returns before Schedule setup and optional Playwright execution. Check the Failsafe XML for this exact method and zero failures, errors and skips.

On 2026-12-12, with application code at 6900b2cebd8b93232b6ba66e3b11873f9490737b and the new test selector, the disposable macOS Tomcat run passed 1/1. WAR att-server-4.6.2.war SHA-256 was b960f2711197b6e62b9a2724c3507d6a78194cc3843af3a2811b67984a4d2fea. Checks covered /tools/att redirects, anonymous UI index 401, ATT_USER deep links and index 200 after redirect, JS and CSS. Tomcat stopped and destroyed the connector. ReadOnlyStudio.test.tsx passed 3/3 and the manifest fixtures passed 4/4. These results cover the branch only. P4D-09 and integrated acceptance remain NOT_RUN.

For temporary ownership-boundary fixtures after the [Phase 3 handoff](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/474), use the focused classes named in the [ownership fixture command](#ownership-fixture-command) only if they remain in the integrated candidate; replace selectors with the retained/replacement tests named by the Phase 4B diff. These fixtures do not by themselves establish real OS process quiescence.

### Ownership fixture command

~~~sh
export PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin
mvn -B -Dtest=JobSourceSnapshotOwnershipTest,JobStoreSourceSnapshotOwnershipTest,ManagedSourceOwnershipHandoffTest,ManagedSourceStartupRecoveryTest -Dsurefire.failIfNoSpecifiedTests=false test
~~~

### New local Job storage smoke command

Run the existing packaged fixture smoke on a supported Linux runner against a disposable install. It submits synthetic PASS and FAIL Case RUNs plus a RUN cancelled while its Worker is active through the public API. Check accepted/running/terminal/restart storage effects and cleanup evidence for all three; save the Failsafe XML plus sanitized API/H2/filesystem/process-identity evidence. The Linux test must execute with zero skips for this row to pass. CI also runs this selector in a dedicated short job so its result arrives independently of full distribution verification.

~~~sh
export PATH=/usr/local/bin:/usr/bin:/bin
mvn -B -pl att-worker,att-server -am -Datt.gitCommit="$(git rev-parse HEAD)" \
  -Datt.skipServerUnitTests=true -Datt.skipFrontendUnitTests=true -Datt.skipJava8ModuleTests=true \
  -Dtest=NoUnitTests -Dsurefire.failIfNoSpecifiedTests=false \
  -Dit.test=ServerWarUiIT#newLocalRunOwnsOneTreeAndCleansTerminalSource verify
~~~

Route families to enumerate in P4D-02 are the retired Package authoring-source, native-testcase-preview, change-sets and source-history paths; Config authoring-source, change-sets and source-history paths; and the authoring-only POST/DELETE routes under admin SUT Metrics sources, profiles, metric-sources, and groups. Include the legacy flags set true. For read-only coverage include File-expression references as well as the Package/Shared Config, Manifest, Source, Visual, Dependencies, Testdata, Tool/Group, LOAD and SUT Metrics views.

### Scratch filesystem and H2 evidence recipe

Use separate empty-install and legacy-copy scratch roots beneath /tmp. Keep evidence output outside every scanned root. Read the effective Package root, registered Global Config root, and resolved managed source, staging, and metadata roots from the candidate's loaded configuration/runtime and pass those exact absolute paths. The manifest tool intentionally requires each path; it does not guess a Config or managed-root location from dataDir. Before and after each read-only run, produce deterministic manifests for:

- Package and the actual registered Global Config live roots;
- sibling .&lt;source-root&gt;.att-source-revisions-* directories;
- data/package-source-history and data/source-transactions (including new writer journals);
- data/job-source-closures (including snapshots and lease records);
- resolved managed source, staging, and ownership/manifest metadata roots.

Run the [manifest fixture test](#manifest-fixture-test), then run the [source-state manifest command](#source-state-manifest-command) before and after the same scratch operation. It hashes regular-file bytes and uses lstat to capture modes, executable bits and symlink targets without following links. It does not open or mutate the server DB. Compare the two JSON manifests and investigate every added, removed, or changed entry. For a fresh install, source-revision, publication-history, source-transaction, and legacy archive counts must remain zero during View/Refresh/Validate. For a legacy copy, every pre-existing path, byte, mode, link target, and relevant H2 row must match before/after. A new temporary source tree is allowed only in the separate P4D-09 active-Job fixture run and must be gone after safe terminal cleanup.

### Manifest fixture test

~~~sh
export PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin
python3 -B tools/test_source_state_manifest.py
~~~

The fixture verifies that a mode-only executable-bit change and a newly added source-transaction journal are detected. It also verifies symlink targets are recorded without hashing or traversing the target.

### Read and refresh subset

On 2026-12-12 both servlet tests passed on macOS using application code at 3f67a3165890b18dabcbab5c146369ae6a8490e8 and the additional closed-database assertions below. The fixture starts with no data directory. Startup creates one Package and one Config revision store, so the Phase 4 no-store requirement remains **BLOCKED**. The test uses these baseline stores to compare active pointers and revision IDs after external edits, refresh and restart. Replace the baseline store assertions with absence checks once #486 removes registration.

~~~sh
export PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin
mvn -B -q -pl att-server -am -Dtest=ApiServletIntegratedLimitsTest#liveReadApisObserveExternalPackageAndGlobalConfigEditsWithoutMovingRevisionPointers+rejectedScopedRefreshDoesNotAdvancePackageEpochButSuccessfulReadDoes -Dsurefire.failIfNoSpecifiedTests=false -Datt.skipFrontendUnitTests=true test
~~~

Check the Surefire report for two executed tests with zero failures, errors or skips. Denied PROD refresh returned 403 with no epoch change. Authorized SIT refresh returned 200 and advanced the Package epoch once. After the live reads and again after restart and shutdown, the read-only H2 queries found zero rows in jobs, job_worker_processes, source_publication_audit, load_schedules, load_schedule_executions, validation_records and saved_load_scenarios. No files or links remained under source-transactions, package-source-history or job-source-closures. These checkpoints cannot detect transient writes. Validate, legacy data preservation and active Job storage require separate checks.

### Source-state manifest command

Run once before and once after, changing only the output path. Use the exact registered Config and runtime-resolved managed roots for the disposable candidate. Use a new file under EVIDENCE_DIR for each capture. The checker rejects existing files and destinations inside scanned roots, including revision directories and paths reached through directory links. Keep the scratch filesystem stable during each capture.

~~~sh
export PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin
python3 -B tools/source_state_manifest.py \
  --package-root "$PACKAGE_ROOT" \
  --registered-config-root "$REGISTERED_CONFIG_ROOT" \
  --data-dir "$DATA_DIR" \
  --managed-source-root "$RESOLVED_MANAGED_SOURCE_ROOT" \
  --managed-staging-root "$RESOLVED_MANAGED_STAGING_ROOT" \
  --managed-metadata-root "$RESOLVED_MANAGED_METADATA_ROOT" \
  --output "$EVIDENCE_DIR/source-state-before.json"
~~~

After the same read-only operation, repeat with source-state-after.json and compare:

~~~sh
diff -u "$EVIDENCE_DIR/source-state-before.json" "$EVIDENCE_DIR/source-state-after.json"
~~~

An empty diff is required for P4D-06. Changes in P4D-09 are judged against the explicit active/terminal Job expectations and cannot be waived globally.

The current JobStore H2 URL is jdbc:h2:file:&lt;dataDir&gt;/db/att-server; its file is normally db/att-server.mv.db. Query the closed scratch DB in H2 read-only mode and save deterministic, ordered results for:

~~~sql
SELECT metric, n FROM (
  SELECT 'jobs' AS metric, COUNT(*) AS n FROM jobs
  UNION ALL SELECT 'active_jobs', COUNT(*) FROM jobs WHERE status IN ('QUEUED','RUNNING')
  UNION ALL SELECT 'worker_process_rows', COUNT(*) FROM job_worker_processes
  UNION ALL SELECT 'publication_history_rows', COUNT(*) FROM source_publication_audit
  UNION ALL SELECT 'validation_revision_refs', COUNT(*) FROM validation_records WHERE source_revision IS NOT NULL
  UNION ALL SELECT 'saved_scenario_revision_refs', COUNT(*) FROM saved_load_scenarios WHERE source_revision IS NOT NULL
  UNION ALL SELECT 'schedules', COUNT(*) FROM load_schedules
  UNION ALL SELECT 'schedule_occurrences', COUNT(*) FROM load_schedule_executions
) AS counts ORDER BY metric;
~~~

Before first startup, record an absent DB as absent. Run this query only against an existing, closed scratch database. Reject missing files and any H2 error, even if the shell exits successfully.

~~~sh
H2_JAR=$(find "$HOME/.m2/repository/com/h2database/h2" -name 'h2-2.2.224.jar' -print -quit)
java -cp "$H2_JAR" org.h2.tools.Shell \
  -url "jdbc:h2:file:$DATA_DIR/db/att-server;IFEXISTS=TRUE;ACCESS_MODE_DATA=r" \
  -user sa -password "" \
  -sql "SELECT metric, n FROM (SELECT 'jobs' AS metric, COUNT(*) AS n FROM jobs UNION ALL SELECT 'active_jobs', COUNT(*) FROM jobs WHERE status IN ('QUEUED','RUNNING') UNION ALL SELECT 'worker_process_rows', COUNT(*) FROM job_worker_processes UNION ALL SELECT 'publication_history_rows', COUNT(*) FROM source_publication_audit UNION ALL SELECT 'validation_revision_refs', COUNT(*) FROM validation_records WHERE source_revision IS NOT NULL UNION ALL SELECT 'saved_scenario_revision_refs', COUNT(*) FROM saved_load_scenarios WHERE source_revision IS NOT NULL UNION ALL SELECT 'schedules', COUNT(*) FROM load_schedules UNION ALL SELECT 'schedule_occurrences', COUNT(*) FROM load_schedule_executions) counts ORDER BY metric"
~~~

Also retain ordered row keys and selected non-secret identity fields for legacy records so row-count equality cannot hide a rewrite or rebinding. Provenance digests in validation, Job, or Schedule rows may legitimately change when those operations are explicitly exercised; compare their IDs and values and do not classify a digest/provenance write as a persistent revision store. In this no-Job run, Job and schedule counts and source-publication history must not grow. Do not use a whole .mv.db binary hash as the only equality test: the #466 restart control observed a changed H2 file hash across clean restart/read-only inspection while the relevant audit rows and fields remained stable. A schema-only change must be reported separately from a source-data mutation.

Do not count normal Job results, reports, testcase XML, audit events, or a temporary active-Job tree as retired source history. Conversely, an unchanged feature flag or an unchanged old directory does not prove that new requests stopped writing to it.

## Phase 5 migration handoff inventory

This is an inventory to validate against the integrated 4A/4B/4C diff and a sanitized database/filesystem copy. It is not a deletion list.

| Inventory area | Observed baseline locations / fields | Required Phase 5 decision and evidence |
| --- | --- | --- |
| Live authority and active divergence | Registered Package roots and configured Global Config; SourceRevisionStore uses sibling directories named .&lt;root-name&gt;.att-source-revisions-&lt;20-hex&gt; with identity/active revision metadata. | For each Package/config root, record owner, path, digest, active-pointer identity and whether live bytes diverge. Never silently rebind, reconcile, or discard either side. Resolve divergence only with an operator-reviewed mapping and a backup. |
| Publication/history and old drafts | data/package-source-history; H2 source_publication_audit rows (transaction, principal, action, domain/scope, before/after revision, snapshot IDs, validation revision, activation status, restore source). Current code's pending authoring drafts are in-memory; verify installed-version data separately. | Enumerate files and row identities; identify durable audit/restore obligations, pending/in-memory draft limitations, retention owner and export/backup requirement. Keep audit/history read-only until explicit migration approval. |
| Legacy Job source archives and readers | data/job-source-closures, including snapshots/leases; WorkerRequest sourceSnapshotArchivePath/sourceSnapshotArchiveSha256/sourceSnapshotDirectory; old Worker archive readers. | Map every persisted Job/schedule/occurrence to its source owner, digest, archive, status and retention. Preserve supported old readers for accepted/running/historical records; missing/corrupt source must fail explicitly, never fall back to current live source. |
| Temporary Phase 3 source ownership | data/managed-sources and current job-source-closures lifecycle metadata; jobs and job_worker_processes hold Job/process ownership facts; source provenance and execution specification are persisted with Job records. | Keep the new temporary owner store distinct from retired permanent revisions. Prove no active Worker/descendant owns a path before cleanup; account for PID reuse, restart/orphan recovery, cancellation and uncertain commit. Phase 4 must preserve the verified Phase 3 boundary. |
| H2 operational and provenance records | data/db/att-server; jobs, job_worker_processes, validation_records.source_revision, saved_load_scenarios.source_revision, load_schedules.schedule_json, load_schedule_executions, source_publication_audit, audit, result/artifact metadata. | Identify which fields are legacy source references versus durable operational provenance/results. Record rows and consumers. Do not drop, rewrite, truncate, or reinterpret them in Phase 4. |
| Other retained outputs | Job results/reports/artifacts, testcase XML snapshots, LOAD scenario definitions, SUT metrics history, audit and runtime/operational settings. | Explicitly classify as non-source data when applicable. Preserve existing bytes and readers; the word snapshot/draft/revision alone is not a deletion criterion. |
| Retired API/config/UI contracts | ApiServlet retired-route patterns; old source-authoring flags; WorkerRequest authoring fields; SourceManagementContracts revision DTOs; Studio authoring routes/state. | For each route/key/field record removed, ignored/deprecated, or legacy-read-only status; all old true flags must remain unable to enable writes. Preserve auth, CSRF, redaction, trusted roots, allowed environments and ordinary operational settings. |

### Backup, rollback, retention, and deletion constraints

- Before any Phase 5 migration, create an approved consistent backup of the H2 database and every source/archive/output tree referenced by its rows. Quiesce the server or use its supported consistent H2 backup method; do not treat copying a live database file as a consistent backup.
- Restore the DB, Package/Config source roots, legacy revision/history files, Job archives, outputs, and compatible reader version as one mapped recovery point. A database-only restore can orphan a source owner; a filesystem-only restore can point a Job at the wrong bytes.
- Record active Jobs, worker/process start times, schedule IDs and versions, scheduled occurrences, replay policy, archive hashes, source digests, data retention settings, and live/active divergences before proposing cleanup.
- Keep old readers and required historical bytes until no active/accepted Job, supported replay/schedule path, audit obligation, retention rule, or rollback window references them. Physical table/directory deletion and automatic reconciliation require a separately reviewed, operator-approved Phase 5 plan and a tested rollback.
- This Phase 4D artifact performs no migration, rewrite, backup of user data, or deletion.

## #466 classification and release gate

Apply #466 only to unaffected pre-existing regressions with matching cause evidence. PASS/PASS is PASS; FAIL-to-PASS is FIXED; PASS-to-FAIL is REGRESSION; FAIL/FAIL can be KNOWN-FAIL only when the cause and impact match and the workflow is unaffected. A blocked test remains BLOCKED. A directly affected, security, isolation, or data-safety failure cannot be waived as baseline. Unknown cause, worse impact, or a changed failure is unresolved and blocks the relevant gate.

Phase 4D remains NOT_RUN until the integrated candidate has exact #474 evidence, complete 4A/4B/4C inventories, focused regression results, and the scratch filesystem/H2 comparison. Phase 5 owns destructive migration, comprehensive final regression, performance/soak, and any release decision.
