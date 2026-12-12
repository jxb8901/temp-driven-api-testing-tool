<!-- att-doc-status: planned release=4.7.0 issue=495 candidate-soak-pending -->

# Phase 5C: Synthetic LOAD measurement plan

This procedure prepares isolated measurement for [#495](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/495), under [#463](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/463). The short smoke validates the existing local benchmark entry point; it is not a baseline comparison, performance claim, Phase 3 isolation result or release soak.

## Bounded local smoke

The wrapper reuses [`tools/benchmark_run_load_workloads.py`](../../tools/benchmark_run_load_workloads.py). It creates a synthetic 20-case Run workbook, invokes the local distribution launcher for two samples and offers 1 TPS for one second to a helper bound to `127.0.0.1`. It strips inherited proxy variables from the benchmark process and does not accept an external URL. The output is a new evidence directory outside the checkout; the runtime tree is read-only. The smoke records the supplied runtime commit, tree digest, command, CPU, available memory, free space on output/temp filesystems, open-file limit, run report and explicit `soakStatus: NOT_RUN`.

After building or unpacking an isolated local distribution, run only against that copy. The parent directory must exist, the output directory must not exist, and the runtime must contain its local launcher, `lib/` ATT JAR and repository schemas:

```sh
python3 tools/ui-acceptance/issue-495/phase5_local_load_smoke.py \
  --runtime-root /absolute/path/to/extracted-att-distribution \
  --runtime-revision <exact-40-character-source-commit> \
  --output /absolute/path/to/new-phase5-smoke-evidence
```

The default preflight requires at least 512 MiB free on both evidence and temporary filesystems. `--minimum-available-memory-mib` can impose an additional host-specific floor; the script records observed memory/CPU/file limits. Linux memory uses `MemAvailable`; macOS estimates reclaimable memory from `vm_stat` free, inactive and speculative pages. If a requested memory floor cannot be measured or preflight fails, it fails closed before starting the benchmark and preserves failure evidence. Do not point it at production, a shared live installation, a remote endpoint, or a directory containing irreplaceable data.

## Final candidate methodology

Before measuring, the release owner and test operator must agree the feasible workload, concurrency, hardware/resource budget, acceptance thresholds, logging/report retention and stop conditions. Pin exact 4.6.2 baseline and integrated candidate commits/artifacts; use equivalent host/VM, OS, Java, Tomcat, Worker settings, DB/MQ/HTTP doubles or controlled SUT, package size/content, warmup, workload, reports and concurrency. Record unavoidable differences and baseline failures rather than inventing equivalence or results.

For a valid comparison, collect repeated Refresh/discovery, standalone Validate, approval/admission/capture and Worker startup latency (median/p95/p99 only where sample count supports them); source bytes/files and hashing/read/write I/O; CPU, heap/RSS, GC, threads/processes/file descriptors; and separate temporary-source growth from normal logs, reports and artifacts. Cover a small and representative larger Package, at least 100 completed unchanged-source Jobs, and a representative concurrent queued/running batch. Preserve raw reports and manifests with checksums.

Run the required real, continuous 24-hour LOAD on the fully integrated final candidate. The checked-in `tools/run_load_soak.py` currently enforces a minimum of **25 measured hours** and a five-minute-sampled continuous window exceeding 24 hours; budget its actual gate rather than shortening it. It chooses its own local synthetic no-op workload, but the final-candidate acceptance still requires coordinated provisioning, configured thresholds, retained evidence and issue #474/#453 safety handoff. Do not run it against this unintegrated documentation branch. If interrupted or not started, report **NOT RUN/BLOCKED**, never PASS.

The release soak must include agreed offered/achieved TPS, latency percentiles, errors/timeouts/drops, queue/in-flight work, CPU/memory/GC, Worker/process counts, disk and output growth over time. Under controlled edits, verify an accepted Job keeps approved captured bytes while a later validated Job observes new live Package/Config/helper/script-mode bytes. Verify completion, cleanup and accounting for active, failed and cancelled work. Do not disable required isolation, logging or reports to improve measurements. A separate short smoke cannot substitute for this run.

## Current evidence and limits

- Wrapper unit tests: **PASS** only for command shape, local distribution preflight, safe new output path and resource-floor failure behavior.
- Host-only resource preflight: **PASS** at the default 512 MiB free-space floor. The captured sample reported 8 logical CPUs, 2,174,468,096 available-memory estimate bytes, 30,268,383,232 free bytes on both output/temp filesystems and an open-file soft limit of 1,048,575; this did not start a workload.
- Manual short local smoke: **BLOCKED** before execution. `mvn -pl att-dist -am -DskipTests package` still entered `att-engine` LOAD tests and observed `MultiWorkloadRuntimeTest.coordinatedRunKeepsPerWorkloadSuccessCapsIndependent` fail (`expected: <2> but was: <1>`); the reactor was interrupted before it produced a local distribution. No test-skip workaround was used, no smoke report exists, and no runtime package was deployed.
- Comparable 4.6.2/candidate benchmark, 100-Job/concurrent storage measurement and final 24-hour soak: **NOT RUN**.
- Final soak readiness: **BLOCKED** pending integrated #474/#453 candidate, owner-approved resource budget/thresholds and safe isolated test resources.
- No external or production traffic is authorized by this procedure.

Refs #495, #494, #453, #474, #463.
