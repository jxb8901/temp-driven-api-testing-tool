<!-- att-doc-status: current release=unassigned status=current -->

# Issue #448 Phase 1 baseline (pre-refactor)

Parent architecture: [#447](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/447). Phase 1 separates source publication from read-only revision lookup. This note records how to capture a **repeatable pre-refactor baseline** for the final #447 benchmark comparison. It does not claim production numbers from this change set.

## Setup

- Branch tip under test (PR #455 head or later stacked build), Java/Maven versions from the repository CI matrix, one Server process, one Local Worker pool.
- Representative Package: at least one Package with Templates/Flows, File Expressions, Testdata, and a LOAD scenario; Central Runtime Config unchanged across runs.
- Workloads (repeat each at least three times after a warm-up):
  1. **Validate** — Studio/API validate of a fixed Case selection against the active Package revision.
  2. **Admission** — RUN/DEBUG/LOAD submit of the same selection (measure Server admission wall time before Worker start).
  3. **Startup** — cold Server start with registered Packages (measure time to first successful package scope / active-revision read).
  4. **Source I/O** — repeated concurrent package view / scope / inspection reads with an unchanged configured mirror.
  5. **LOAD overhead** — LOAD prepare + first VU start for a fixed scenario.
  6. **Publication latency** — Change Set publish of a one-file Package edit; also configured-source import of an identical tree (expect no-op) and of a changed tree.

## Metrics to record

| Metric | Notes |
| --- | --- |
| Validate p50/p95 latency | Include failures separately |
| Admission p50/p95 latency | Server-side only |
| Startup to ready | Include revision store open |
| Active-revision read latency | Pointer + integrity verify |
| Concurrent unchanged readers | Assert revision id stable; count new revisions = 0 |
| LOAD prepare wall time | Before first sample |
| Publication wall time | Change Set publish and configured-source import |
| Source store growth | Bytes under `.*.att-source-revisions-*` per Job and per publish |

## Acceptance hooks for Phase 1

- Unchanged source: repeated/concurrent reads and execution preparation (including after restart) create **no** new revisions and do not move the active pointer.
- Unpublished mirror edits are not observed by readers until explicit import/publish.
- No-op import/publish creates no source revision; failed publish leaves last-known-good.

## Results

Capture JSON reports under `docs/performance/baselines/issue-448/` with environment, workload hashes, and commit SHA. Compare against the post-#453 cutover report owned by the parent #447 acceptance. This Phase 1 PR establishes the measurement contract and side-effect-free readers; fill numeric baselines from representative CI or lab runs before the final #447 gate.

## Deferred numeric baseline (#453)

Measured p50/p95 numbers for the workloads above are **deferred** to [#453](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/453) (parent [#447](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/447) cutover acceptance). Phase 1 lands the side-effect-free reader/publish contracts and this reproducible pre-refactor workload definition; the final gate compares a recorded baseline revision against the post-#453 cutover report using the same Package fixture and workload hashes.
