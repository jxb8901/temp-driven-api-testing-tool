import importlib.util
import json
from pathlib import Path

root = Path('/workspace/att-evidence/three-version')
spec = importlib.util.spec_from_file_location('comparator', '/workspace/att-438/tools/compare_issue_437_benchmarks.py')
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)
sha = {'baseline': '428245caafb4e85d96b8fbf0d14da3852315cc80',
       'candidate': '758d65e83fa6597523ba758d846a78e3718f5c4d',
       'perf-index': '66f68abbf4b941694b99c6806bd941da7a8ac45b'}
comparisons = [('baseline', 'candidate'), ('candidate', 'perf-index'), ('baseline', 'perf-index')]
summary = {}
for round_number in range(1, 4):
    directory = root / f'round-{round_number}'
    for first, second in comparisons:
        reports = [json.loads((directory / f'{label}.json').read_text()) for label in (first, second)]
        module.COMMITS.update(baseline=sha[first], candidate=sha[second])
        comparison = module.compare_reports(*reports)
        name = f'{first}-vs-{second}'
        (directory / f'{name}.json').write_text(json.dumps(comparison, indent=2, sort_keys=True) + '\n')
        for operation, data in comparison['operations'].items():
            latency = data['latency_ms']['p95']
            change = latency['delta']
            major = change['relative_percent'] is not None and change['relative_percent'] > 20 and change['absolute'] > 100
            summary.setdefault(name, {}).setdefault(operation, []).append({
                'round': round_number, 'baseline_ms': latency['baseline'], 'candidate_ms': latency['candidate'],
                'difference_ms': change['absolute'], 'change_percent': change['relative_percent'], 'major': major})
for categories in summary.values():
    for operation, rounds in categories.items():
        categories[operation] = {'rounds': rounds, 'threshold_exceeded_in_two_rounds': sum(row['major'] for row in rounds) >= 2}
(root / 'summary.json').write_text(json.dumps(summary, indent=2, sort_keys=True) + '\n')
print(json.dumps(summary, indent=2))
