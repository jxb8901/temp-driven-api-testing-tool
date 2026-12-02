import collections
import datetime
import hashlib
import json
from pathlib import Path

root=Path('/workspace/att-evidence/three-version')
labels=[('A','baseline'),('B','candidate'),('C','perf-index')]
pairs=[('A → B','baseline-vs-candidate'),('B → C','candidate-vs-perf-index'),('A → C','baseline-vs-perf-index')]
data=json.loads((root/'summary.json').read_text())
lines=['# Issue 437 three-version deployment evidence','',
       'Release screening criterion agreed before collection: p95 increases above both 20% and 100 ms in at least two rounds. The release owner reviews the full evidence and all errors, rejection, cancellation and cleanup outcomes.','',
       'A is pre-#436; B is the #436 merge; C is PR #438 head. All are 4.6.1. See artifact-manifest.json for full SHAs, sizes and artifact SHA-256 values.','',
       'Each run used 60 s warm-up and 240 s measurement at one request per operation per 4 s. Each pair is compared within its round. Order was A-B-C, B-C-A, C-A-B.','',
       '## p95 by round','',
       '| Comparison | Operation | Round 1 baseline → candidate (ms) | Round 2 | Round 3 | Screening threshold met in ≥2 rounds |',
       '| --- | --- | ---: | ---: | ---: | --- |']
for title,key in pairs:
 for operation,entry in data[key].items():
  r=entry['rounds']
  values=[f"{x['baseline_ms']:.1f} → {x['candidate_ms']:.1f} ({x['change_percent']:+.1f}%)" for x in r]
  lines.append(f"| {title} | {operation} | {' | '.join(values)} | {'YES' if entry['threshold_exceeded_in_two_rounds'] else 'NO'} |")
lines += ['', '## Run outcomes and resource sampling','',
          '| Round | Version | Measured operations | Errors/rejections | Jobs PASS/CANCELLED | Cancellation acknowledged | Admission / LOAD slots after settle | Temporary dirs created / removed / remaining | CPU / RSS / complete heap samples | Heap read failures |',
          '| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |']
for n in (1,2,3):
 for letter,label in labels:
  d=root/f'round-{n}'
  r=json.loads((d/f'{label}.json').read_text())
  o=json.loads((d/f'{label}-observations.json').read_text())
  ops=r['operations']; errors=sum(v['errors']+v['rejected'] for v in ops.values())
  attempts=sum(v['attempted'] for v in ops.values())
  status=collections.Counter(x['terminal'] for x in o['jobs'])
  slots=o['monitoring_after_settle']['workers']
  dirs=r['temporary_directories']
  cnt=[len(r['resources'][key]) for key in ('cpu_percent','rss_mib','jvm_heap_used_mib')]
  c=r['cancellation']
  lines.append(f"| {n} | {letter} | {attempts} | {errors} | {status['PASS']} / {status['CANCELLED']} | {c['acknowledged']} / {c['requested']} | {slots['admissionSlotsUsed']} / {slots['loadSlotsUsed']} | {dirs['created']} / {dirs['removed']} / {dirs['remaining']} | {' / '.join(map(str,cnt))} | {len(o['sampling_failures'])} |")
lines += ['', 'The full reports retain p50, p95, successful throughput, resource summaries, errors, rejection, cancellation and cleanup. Raw observations retain individual attempts, job terminal statuses, sample timestamps, sampling failures and post-settle monitoring. Preflight documents retain validation and version metadata. Files are grouped by round and version.','',
          'The Local runtime includes the Worker and Engine for its matching build. CPU samples use process-tree CPU time normalized to cgroup quota; RSS sums process-tree resident memory; heap totals use available HotSpot counters and omit incomplete samples. Details and limitations are recorded in each JSON report.','',
          '## Packaged deployment and output evidence','',
          'C passed clean Tomcat smoke for RUN, DEBUG, LOAD, scheduled RUN, replay, Config Impact, central source publication, H2 DBHelper and business metrics. Smoke records are in reproducibility/. Exact-head CI passed 8/8 jobs, including 8 packaged WAR tests and the full distribution build. [CI run](https://github.com/jxb8901/temp-driven-api-testing-tool/actions/runs/46780754137)','',
          'ServerWarUiIT.executePackagedInterruptedDraft waits for an actual sandboxed Tool to write started and heartbeat under the Job output path before cancellation or timeout. ArtifactPublicationFaultTest checks output retention through publication failures and cleanup. The selected-closure test verifies pinned configuration and execution logs in the published archive.','',
          'Comparator reports compare A/B, B/C and A/C. For B/C and A/C only, the analysis harness supplies the independently verified commit identities to the same validation and comparison functions. This does not alter the repository comparator, which retains #437’s A/B exact-commit rule.','',
          'Release owner review remains required. No version bump or release was performed.']
(root/'README.md').write_text('\n'.join(lines)+'\n')
manifest=[]
for p in sorted(root.rglob('*')):
 if p.is_file() and p.name!='SHA256SUMS':
  manifest.append(f"{hashlib.sha256(p.read_bytes()).hexdigest()}  {p.relative_to(root)}\n")
(root/'SHA256SUMS').write_text(''.join(manifest))
print('\n'.join(lines[:17]))
