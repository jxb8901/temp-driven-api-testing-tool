# Compare the 4.6.1 release-gate runs

Use the standard-library tool at <code>tools/compare_issue_437_benchmarks.py</code> to validate paired measurements for the pre-#436 baseline and merged #436 candidate. It checks evidence completeness, exact commit identities, and matching environment and workload metadata. It reports metrics for release-owner review; it does not decide whether a regression is major.

The files under <code>tools/fixtures/issue-437/</code> are synthetic schema examples. Do not use them as deployment acceptance evidence.

## Capture each run

Create one JSON report per run with <code>schema_version: 1</code>. Keep the same <code>environment</code> and <code>workload</code> fields in both reports.

| Field group | Required contents |
| --- | --- |
| <code>run</code> | Unique <code>run_id</code> and UTC <code>captured_at</code> |
| <code>software</code> | Version 4.6.1, exact baseline or candidate commit, deployed WAR SHA-256 |
| <code>environment</code> | Hardware profile, OS, CPU model/count, memory, Java vendor/version, Tomcat version, database profile, Local runtime version and SHA-256 |
| <code>workload</code> | Scenario, sorted package/environment IDs, package/configuration SHA-256 values, operation concurrency, arrival rate, warm-up, measurement duration, cancellation rate and timeout |
| <code>operations</code> | <code>config_impact</code>, <code>inspection</code>, <code>admission</code>; one latency sample per attempt and attempted/successful/error/rejected/cancelled counts |
| <code>resources</code> | Non-empty CPU percent, RSS MiB, and JVM heap-used MiB samples |
| <code>resource_sampling</code> | Sampler name, interval, process scope, and definitions for CPU, RSS, and JVM heap |
| <code>cancellation</code> | Requested, acknowledged, timed-out, unresolved counts; one latency sample per acknowledged cancellation |
| <code>temporary_directories</code> | Created, removed, remaining counts and the post-run settle interval |

The baseline must use commit <code>428245caafb4e85d96b8fbf0d14da3852315cc80</code>. The candidate must use merge commit <code>758d65e83fa6597523ba758d846a78e3718f5c4d</code>. Both remain version 4.6.1 until the release gate passes.

Use the same hardware, OS, Java/Tomcat, database profile, Local runtime version, package/configuration set, operation mix, concurrency, warm-up, measurement window, resource sampler, process scope, and sampling interval. The Local runtime SHA-256 values are recorded as provenance and may differ because the candidate includes the Worker/Engine changes. The comparator requires the same Local runtime version.

The workload must include at least two packages and two environments. Use hashes for the deployed WAR, Local runtime, package set, and configuration set so reviewers can trace exactly what ran. Sort <code>package_ids</code> and <code>environment_ids</code> alphabetically. Sample the Tomcat process and its matching Local Worker descendants at a fixed interval. Define CPU percent as process-tree CPU time divided by total vCPU capacity over the sample interval, where 100 percent means all vCPUs are fully used. Define RSS as the sum across that process tree and JVM heap as the sum of used heap across its Java processes. Use the same collector and definitions for both runs.

Each operation latency array contains one terminal duration per attempt, including failed, rejected, or cancelled attempts. Percentiles use linear interpolation. Successful throughput is successful operations divided by <code>measurement_seconds</code>; the report includes error and rejection rates separately. Cancellation timing is compared with the configured timeout. Nonzero remaining temporary directories are reported for review.

## Compare the runs

Run the comparator from the repository root:

    python3 tools/compare_issue_437_benchmarks.py \
      --baseline /path/to/4.6.1-baseline.json \
      --candidate /path/to/merged-436-candidate.json \
      --output /path/to/issue-437-comparison.json

The tool exits with status 2 when evidence is missing or invalid, commits are wrong, or environment, workload, or resource-sampling metadata differ. A valid report includes p50/p95 latency, throughput, errors/rejections, CPU, RSS, JVM heap, cancellation outcomes/timing, cleanup counts, and <code>release_gate_decision: REVIEW_REQUIRED</code>.

Run the example pair to check the schema and command:

    python3 tools/compare_issue_437_benchmarks.py \
      --baseline tools/fixtures/issue-437/baseline.synthetic.json \
      --candidate tools/fixtures/issue-437/candidate.synthetic.json

Attach the real comparison and deployment smoke evidence to [issue #437](https://github.com/jxb8901/temp-driven-api-testing-tool/issues/437). The comparator does not deploy the WAR, collect measurements, or replace the clean packaged-WAR smoke paths listed there. No numeric regression threshold is defined here; the release owner reviews the deltas and resolves unexplained differences before the 4.6.2 version bump.
