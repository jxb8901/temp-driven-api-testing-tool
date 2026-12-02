# Issue 437 three-version deployment evidence

Release screening criterion agreed before collection: p95 increases above both 20% and 100 ms in at least two rounds. The release owner reviews the full evidence and all errors, rejection, cancellation and cleanup outcomes.

A is pre-#436; B is the #436 merge; C is PR #438 head. All are 4.6.1. See artifact-manifest.json for full SHAs, sizes and artifact SHA-256 values.

Each run used 60 s warm-up and 240 s measurement at one request per operation per 4 s. Each pair is compared within its round. Order was A-B-C, B-C-A, C-A-B.

## p95 by round

| Comparison | Operation | Round 1 baseline → candidate (ms) | Round 2 | Round 3 | Screening threshold met in ≥2 rounds |
| --- | --- | ---: | ---: | ---: | --- |
| A → B | admission | 509.3 → 826.4 (+62.2%) | 519.3 → 725.2 (+39.7%) | 530.1 → 897.1 (+69.2%) | YES |
| A → B | config_impact | 689.0 → 843.3 (+22.4%) | 654.8 → 830.2 (+26.8%) | 721.3 → 1085.4 (+50.5%) | YES |
| A → B | inspection | 74.6 → 44.9 (-39.8%) | 70.9 → 41.8 (-41.0%) | 56.2 → 43.1 (-23.3%) | NO |
| B → C | admission | 826.4 → 784.5 (-5.1%) | 725.2 → 892.8 (+23.1%) | 897.1 → 597.6 (-33.4%) | NO |
| B → C | config_impact | 843.3 → 828.3 (-1.8%) | 830.2 → 974.8 (+17.4%) | 1085.4 → 699.4 (-35.6%) | NO |
| B → C | inspection | 44.9 → 55.0 (+22.5%) | 41.8 → 37.7 (-9.9%) | 43.1 → 42.9 (-0.5%) | NO |
| A → C | admission | 509.3 → 784.5 (+54.0%) | 519.3 → 892.8 (+71.9%) | 530.1 → 597.6 (+12.7%) | YES |
| A → C | config_impact | 689.0 → 828.3 (+20.2%) | 654.8 → 974.8 (+48.9%) | 721.3 → 699.4 (-3.0%) | YES |
| A → C | inspection | 74.6 → 55.0 (-26.3%) | 70.9 → 37.7 (-46.9%) | 56.2 → 42.9 (-23.7%) | NO |

## Run outcomes and resource sampling

| Round | Version | Measured operations | Errors/rejections | Jobs PASS/CANCELLED | Cancellation acknowledged | Admission / LOAD slots after settle | Temporary dirs created / removed / remaining | CPU / RSS / complete heap samples | Heap read failures |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | A | 180 | 0 | 48 / 12 | 12 / 12 | 0 / 0 | 120 / 120 / 0 | 184 / 184 / 176 | 8 |
| 1 | B | 180 | 0 | 48 / 12 | 12 / 12 | 0 / 0 | 1080 / 1080 / 0 | 184 / 184 / 179 | 5 |
| 1 | C | 180 | 0 | 48 / 12 | 12 / 12 | 0 / 0 | 1080 / 1080 / 0 | 184 / 184 / 179 | 5 |
| 2 | A | 180 | 0 | 48 / 12 | 12 / 12 | 0 / 0 | 120 / 120 / 0 | 184 / 184 / 183 | 1 |
| 2 | B | 180 | 0 | 48 / 12 | 12 / 12 | 0 / 0 | 1080 / 1080 / 0 | 184 / 184 / 181 | 3 |
| 2 | C | 180 | 0 | 48 / 12 | 12 / 12 | 0 / 0 | 1080 / 1080 / 0 | 184 / 184 / 179 | 5 |
| 3 | A | 180 | 0 | 48 / 12 | 12 / 12 | 0 / 0 | 120 / 120 / 0 | 184 / 184 / 182 | 2 |
| 3 | B | 180 | 0 | 48 / 12 | 12 / 12 | 0 / 0 | 1080 / 1080 / 0 | 184 / 184 / 181 | 3 |
| 3 | C | 180 | 0 | 48 / 12 | 12 / 12 | 0 / 0 | 1080 / 1080 / 0 | 184 / 184 / 183 | 1 |

The full reports retain p50, p95, successful throughput, resource summaries, errors, rejection, cancellation and cleanup. Raw observations retain individual attempts, job terminal statuses, sample timestamps, sampling failures and post-settle monitoring. Preflight documents retain validation and version metadata. Files are grouped by round and version.

The Local runtime includes the Worker and Engine for its matching build. CPU samples use process-tree CPU time normalized to cgroup quota; RSS sums process-tree resident memory; heap totals use available HotSpot counters and omit incomplete samples. Details and limitations are recorded in each JSON report.

## Packaged deployment and output evidence

C passed clean Tomcat smoke for RUN, DEBUG, LOAD, scheduled RUN, replay, Config Impact, central source publication, H2 DBHelper and business metrics. Smoke records are in reproducibility/. Exact-head CI passed 8/8 jobs, including 8 packaged WAR tests and the full distribution build. [CI run](https://github.com/jxb8901/temp-driven-api-testing-tool/actions/runs/46780754137)

ServerWarUiIT.executePackagedInterruptedDraft waits for an actual sandboxed Tool to write started and heartbeat under the Job output path before cancellation or timeout. ArtifactPublicationFaultTest checks output retention through publication failures and cleanup. The selected-closure test verifies pinned configuration and execution logs in the published archive.

Comparator reports compare A/B, B/C and A/C. For B/C and A/C only, the analysis harness supplies the independently verified commit identities to the same validation and comparison functions. This does not alter the repository comparator, which retains #437’s A/B exact-commit rule.

Release owner review remains required. No version bump or release was performed.
