import base64
import collections
import concurrent.futures
import ctypes
import contextlib
import datetime
import hashlib
import json
import os
import pathlib
import platform
import struct
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request

TOOLS = pathlib.Path('/workspace/att-tools')
EVIDENCE = pathlib.Path(os.environ['ATT_THREE_EVIDENCE'])
ORIGIN = 'http://127.0.0.1:18090'
PACKAGES = ('payments', 'settlements')
ENVIRONMENTS = ('SIT', 'UAT')
TERMINAL = {'PASS', 'FAIL', 'ERROR', 'CANCELLED', 'ABORTED', 'TIMED_OUT', 'INVALID'}
CAPACITY = int(pathlib.Path('/sys/fs/cgroup/cpu.max').read_text().split()[0]) / int(pathlib.Path('/sys/fs/cgroup/cpu.max').read_text().split()[1])
PERIOD = 1.3
WARMUP = 60
DURATION = 240
SETTLE = 15
CANCEL_TIMEOUT = 10
START_EVERY = 4
OPS = ('config_impact', 'inspection', 'admission')

def write_json(path, value):
    path.write_text(json.dumps(value, indent=2, sort_keys=True) + '\n')

def request(route, method='GET', data=None, expected=200):
    identity = b'admin:fixture' if route.startswith('/configuration/') or route in ('/metrics', '/monitoring') else b'fixture:fixture'
    headers = {'Authorization': 'Basic ' + base64.b64encode(identity).decode(),
               'Origin': ORIGIN, 'Content-Type': 'application/json'}
    req = urllib.request.Request(ORIGIN + '/att/api/v1' + route,
                                 data=None if data is None else json.dumps(data).encode(),
                                 headers=headers, method=method)
    try:
        result = urllib.request.urlopen(req, timeout=40)
    except urllib.error.HTTPError as exc:
        with exc:
            raise RequestError(exc.code, exc.read().decode()[:800]) from None
    with result:
        if result.status != expected:
            raise RequestError(result.status, result.read().decode()[:800])
        return json.load(result)

class RequestError(Exception):
    def __init__(self, status, body):
        super().__init__(status, body)
        self.status = status

def tree_hash(root):
    digest = hashlib.sha256()
    for package in PACKAGES:
        for path in sorted((root / package).rglob('*')):
            if path.is_file():
                digest.update(str(path.relative_to(root)).encode() + b'\0')
                digest.update(hashlib.sha256(path.read_bytes()).digest())
    return digest.hexdigest()

def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

class Directories:
    prefixes = ('att-config-impact-', 'att-source-candidate-', 'source-operation-')
    def __init__(self, paths):
        self.paths = paths
        libc = ctypes.CDLL(None, use_errno=True)
        self.fd = libc.inotify_init1(os.O_NONBLOCK | os.O_CLOEXEC)
        if self.fd == -1:
            raise OSError(ctypes.get_errno(), 'inotify_init1')
        for path in paths:
            if libc.inotify_add_watch(self.fd, os.fsencode(path), 0x100 | 0x200 | 0x40 | 0x80) == -1:
                raise OSError(ctypes.get_errno(), str(path))
        self.created = self.removed = 0

    def drain(self):
        while True:
            try:
                data = os.read(self.fd, 65536)
            except BlockingIOError:
                break
            offset = 0
            while offset < len(data):
                _, mask, _, size = struct.unpack_from('iIII', data, offset)
                offset += 16
                name = data[offset:offset + size].rstrip(b'\0').decode()
                offset += size
                if mask & 0x4000:
                    raise RuntimeError('Directory event queue overflow')
                if mask & 0x40000000 and name.startswith(self.prefixes):
                    self.created += bool(mask & (0x100 | 0x80))
                    self.removed += bool(mask & (0x200 | 0x40))

    def report(self):
        self.drain()
        remaining = [str(p) for root in self.paths for p in root.iterdir()
                     if p.is_dir() and p.name.startswith(self.prefixes)]
        return {'created': self.created, 'removed': self.removed,
                'remaining': len(remaining), 'settle_seconds': SETTLE}, remaining

def process_tree(root):
    descendants = collections.defaultdict(list)
    stats = {}
    for proc in pathlib.Path('/proc').iterdir():
        if not proc.name.isdecimal():
            continue
        try:
            text = (proc / 'stat').read_text()
            name, fields = text.rsplit(')', 1)
            fields = fields.split()
            parent = int(fields[1])
            pid = int(proc.name)
            descendants[parent].append(pid)
            ticks = sum(int(fields[index]) for index in (11, 12, 13, 14))
            stats[pid] = (ticks, int(fields[21]), int(fields[19]), name.endswith('(java'))
        except (FileNotFoundError, ProcessLookupError, PermissionError):
            continue
    rows = {}
    pending = [root]
    while pending:
        pid = pending.pop()
        if pid not in stats or pid in rows:
            continue
        rows[pid] = stats[pid]
        pending.extend(descendants[pid])
    return rows

def used_heap(pid, sample_time):
    proc = pathlib.Path('/proc') / str(pid)
    prefix = f'hsperfdata_{os.environ.get("USER", "agent")}'
    file = pathlib.Path('/tmp') / prefix / str(pid)
    try:
        data = file.read_bytes()
    except FileNotFoundError:
        status = (proc / 'status').read_text()
        namespace_pid = next(line.split()[-1] for line in status.splitlines() if line.startswith('NSpid:'))
        data = (proc / 'root/tmp' / prefix / namespace_pid).read_bytes()
    if len(data) < 32 or data[4] not in (0, 1) or data[5] != 2 or not data[7]:
        raise ValueError('HotSpot PerfData file is not available')
    order = '<' if data[4] else '>'
    offset, count = struct.unpack_from(order + 'ii', data, 24)
    used = []
    for _ in range(count):
        length, name, _, _, _, _, _, value = struct.unpack_from(order + 'iiiBBBBi', data, offset)
        if length < 20 or offset + length > len(data):
            raise ValueError('Incomplete HotSpot PerfData entry')
        key = data[offset + name:data.index(b'\0', offset + name, offset + length)]
        if key.startswith(b'sun.gc.generation.') and b'.space.' in key and key.endswith(b'.used'):
            used.append(struct.unpack_from(order + 'q', data, offset + value)[0])
        offset += length
    if not used:
        raise ValueError('HotSpot did not expose heap generation counters')
    return sum(used) / 1048576

def sampling(pid, start, stop, samples, failures, tracker):
    clock_ticks = os.sysconf('SC_CLK_TCK')
    page_mib = os.sysconf('SC_PAGE_SIZE') / 1048576
    previous = process_tree(pid)
    last = time.monotonic()
    tick = start + PERIOD
    with concurrent.futures.ThreadPoolExecutor(max_workers=12) as executor:
        while tick < stop and time.monotonic() < stop:
            time.sleep(max(0, tick - time.monotonic()))
            now = time.monotonic()
            current = process_tree(pid)
            delta = max(0, sum(row[0] for row in current.values()) - sum(row[0] for row in previous.values()))
            futures = {p: executor.submit(used_heap, p, now) for p, row in current.items() if row[3]}
            heap = []
            timestamp = round(now - start, 3)
            for p, future in futures.items():
                try:
                    heap.append(future.result())
                except (OSError, struct.error, ValueError, StopIteration) as exc:
                    failures.append({'at_s': timestamp, 'pid': p, 'tomcat': p == pid,
                                     'reason': type(exc).__name__})
            samples.append({'at_s': timestamp,
                            'cpu_percent': 100 * delta / (clock_ticks * CAPACITY * (now - last)),
                            'rss_mib': sum(row[1] for row in current.values()) * page_mib,
                            'jvm_heap_used_mib': sum(heap) if heap and len(heap) == len(futures) else None,
                            'java_processes': len(futures)})
            tracker.drain()
            previous, last = current, now
            tick += PERIOD

def create_impact(config_text):
    source = request('/configuration/authoring-source?path=config/config.yaml')
    draft = request('/configuration/change-sets', 'POST',
                    {'baseSourceRevision': source['baseSourceRevision'],
                     'operations': [{'operation': 'replace', 'path': 'config/config.yaml',
                                     'content': config_text.replace('10000', '11000')}]}, 201)
    route = '/configuration/change-sets/' + draft['changeSetId']
    validation = request(route + '/validate', 'POST', {})
    return route + '/impact', validation

def wait_job(route, accepted, cancellation=None):
    deadline = time.monotonic() + (CANCEL_TIMEOUT if cancellation is not None else 40)
    while time.monotonic() < deadline:
        record = request(route)
        status = record.get('status')
        if status in TERMINAL:
            return status
        time.sleep(0.15)
    return 'TIMEOUT'

def operation(kind, index, impact, measured, rows, cancellations, jobs):
    pkg = PACKAGES[index % len(PACKAGES)]
    env = ENVIRONMENTS[(index // len(PACKAGES)) % len(ENVIRONMENTS)]
    start = time.monotonic()
    row = {'operation': kind, 'index': index, 'package': pkg, 'environment': env,
           'started_monotonic': start, 'outcome': 'successful'}
    try:
        if kind == 'config_impact':
            reply = request(impact)
            pairs = sorted([item['packageId'], item['environment']] for item in reply['affectedPackages'])
            row.update(provider_state=reply['providerState'], affected=pairs, coverage=reply['coverage'])
            if reply['providerState'] != 'AVAILABLE' or reply['coverage'] != 'COMPLETE' or not all([p, e] in pairs for p in PACKAGES for e in ENVIRONMENTS):
                row['outcome'] = 'errors'
        elif kind == 'inspection':
            reply = request(f'/packages/{pkg}/package-configuration/effective?environment={env}')
            row['response_environment'] = reply.get('environment')
        elif kind == 'admission':
            is_cancel = index % 5 == 0
            if is_cancel:
                route = '/jobs/load'
                payload = {'packageId': pkg, 'scenario': 'load/scenario.yaml', 'environment': env}
            else:
                draft = request('/drafts/run', 'POST',
                                {'schemaVersion': 'att-execution/v1', 'executionType': 'run',
                                 'packageId': pkg, 'environment': env,
                                 'target': {'type': 'template', 'id': 'SMOKE'}, 'input': {},
                                 'options': {'debug': False}}, 201)
                route = '/jobs/run'
                payload = {'packageId': pkg, 'draftId': draft['draftId']}
            start = time.monotonic()
            accepted = request(route, 'POST', payload, 202)
            row['latency_ms'] = (time.monotonic() - start) * 1000
            job = '/jobs/' + accepted['jobId']
            if is_cancel:
                time.sleep(0.5)
                cancel_started = time.monotonic()
                result = request(job, 'DELETE')
                status = wait_job(job, accepted, cancel_started)
                if measured:
                    cancellations.append({'job_id': accepted['jobId'], 'response': result.get('status'),
                                          'terminal': status, 'latency_ms': (time.monotonic() - cancel_started) * 1000})
            else:
                status = wait_job(job, accepted)
            jobs.append({'job_id': accepted['jobId'], 'terminal': status, 'measured': measured,
                         'expected': 'CANCELLED' if is_cancel else 'PASS'})
    except (OSError, ValueError, KeyError, RequestError) as exc:
        row['outcome'] = 'rejected' if isinstance(exc, RequestError) and exc.status in {429, 503} else 'errors'
        row['reason'] = str(exc)
    row.setdefault('latency_ms', (time.monotonic() - start) * 1000)
    rows.append(row)
    return row

def phase(duration, impact, measured, rows, cancellations, jobs, start):
    futures = []
    with contextlib.ExitStack() as stack:
        pools = {kind: stack.enter_context(concurrent.futures.ThreadPoolExecutor(max_workers=2)) for kind in OPS}
        for index, offset in enumerate(range(0, duration, START_EVERY)):
            time.sleep(max(0, start + offset - time.monotonic()))
            for kind in OPS:
                futures.append(pools[kind].submit(operation, kind, index, impact, measured, rows, cancellations, jobs))
        for future in futures:
            future.result()
        time.sleep(max(0, start + duration - time.monotonic()))

def main():
    label, pid_text, commit = sys.argv[1:]
    root = TOOLS / f'deploy-{label}'
    runtime = root / 'att-4.6.1-local'
    pid = int(pid_text)
    config = runtime / 'config/config.yaml'
    repo = pathlib.Path({'baseline': '/workspace/att-437-base', 'candidate': '/workspace/att-437-candidate',
                         'perf-index': '/workspace/att-438'}[label])
    for _ in range(90):
        try:
            version = request('/version')
            break
        except (OSError, RequestError):
            time.sleep(1)
    else:
        raise RuntimeError('Tomcat API did not become ready')
    assert version['version'] == '4.6.1' and len(version['gitCommit']) >= 7 and commit.startswith(version['gitCommit']), version
    impact, validation = create_impact(config.read_text())
    preflight = [operation(kind, 0 if kind != 'admission' else 1, impact, False, [], [], []) for kind in OPS]
    write_json(EVIDENCE / f'{label}-preflight.json', {'version': version, 'validation': validation, 'checks': preflight})
    if any(row['outcome'] != 'successful' for row in preflight):
        raise RuntimeError(preflight)
    if os.getenv('ATT_BENCHMARK_PREFLIGHT'):
        return
    phase(WARMUP, impact, False, [], [], [], time.monotonic())
    tracker = Directories([root / 'tmp', root / 'data/tmp'])
    started_utc = datetime.datetime.now(datetime.timezone.utc).isoformat()
    start = time.monotonic()
    rows, cancellations, jobs, samples, sampling_failures = [], [], [], [], []
    sampler = threading.Thread(target=sampling,
                               args=(pid, start, start + DURATION, samples, sampling_failures, tracker))
    sampler.start()
    phase(DURATION, impact, True, rows, cancellations, jobs, start)
    sampler.join()
    time.sleep(SETTLE)
    dirs, remaining = tracker.report()
    metrics = request('/metrics')
    monitoring = request('/monitoring')
    live_processes = process_tree(pid)
    write_json(EVIDENCE / f'{label}-observations.json', {'attempts': rows, 'jobs': jobs, 'cancellations': cancellations,
               'samples': samples, 'sampling_failures': sampling_failures, 'remaining_temp_directories': remaining,
               'live_processes_after_settle': list(live_processes), 'server_metrics_after_settle': metrics, 'monitoring_after_settle': monitoring})
    cpu_model = next(line.partition(':')[2].strip() for line in pathlib.Path('/proc/cpuinfo').read_text().splitlines()
                     if line.startswith('model name'))
    mem = int(pathlib.Path('/sys/fs/cgroup/memory.max').read_text()) // 1048576
    workload = {'scenario': 'multi-package-multi-environment-config-impact',
                'package_set_sha256': tree_hash(root / 'packages'),
                'configuration_set_sha256': hashlib.sha256(config.read_bytes() + b'\0' +
                     (root / 'server.yaml').read_text().replace(str(root), '${deployment_root}').encode()).hexdigest(),
                'package_ids': PACKAGES, 'environment_ids': ENVIRONMENTS,
                'config_impact_concurrency': 2, 'inspection_concurrency': 2, 'admission_concurrency': 2,
                'arrival_rate_per_second': len(OPS) / START_EVERY, 'warmup_seconds': WARMUP,
                'measurement_seconds': DURATION, 'cancellation_rate_percent': 20,
                'cancellation_timeout_seconds': CANCEL_TIMEOUT}
    operations = {}
    for kind in OPS:
        attempts = sorted((r for r in rows if r['operation'] == kind), key=lambda r: r['index'])
        counts = collections.Counter(r['outcome'] for r in attempts)
        operations[kind] = {'latency_ms': [r['latency_ms'] for r in attempts], 'attempted': len(attempts),
                            **{key: counts[key] for key in ('successful', 'errors', 'rejected', 'cancelled')}}
    acknowledged = [c['latency_ms'] for c in cancellations if c['terminal'] == 'CANCELLED']
    timed_out = sum(c['terminal'] == 'TIMEOUT' for c in cancellations)
    report = {
        'schema_version': 1, 'run': {'run_id': f'cloud-{label}-{started_utc}', 'captured_at': started_utc},
        'software': {'version': '4.6.1', 'commit_sha': commit, 'artifact_sha256': digest(root / 'tomcat/webapps/att.war')},
        'environment': {'hardware_profile': 'Codex Cloud isolated sequential runs, Linux child subreaper, cgroup 2-vCPU quota, 3 schedulable CPUs',
                        'os': platform.platform(), 'cpu_model': cpu_model, 'vcpu_count': int(CAPACITY), 'memory_mib': mem,
                        'java_vendor': 'Amazon Corretto', 'java_version': '17.0.21.1', 'tomcat_version': '10.1.24',
                        'database_profile': 'fresh embedded H2 file store per run', 'local_runtime_version': '4.6.1',
                        'local_runtime_sha256': digest(repo / 'att-dist/target/att-4.6.1-local.tar.gz')},
        'workload': workload, 'operations': operations,
        'resources': {key: [round(r[key], 4) for r in samples if r[key] is not None]
                      for key in ('cpu_percent', 'rss_mib', 'jvm_heap_used_mib')},
        'resource_sampling': {'method': 'Linux procfs and HotSpot PerfData', 'interval_ms': round(PERIOD * 1000),
                              'process_scope': 'Tomcat and its matching Local Worker descendants',
                              'cpu_definition': 'Delta of process-tree own and waited-child CPU / cgroup vCPU quota; excludes CPU reparented outside Tomcat tree',
                              'rss_definition': 'Sum of resident process-tree pages at poll time',
                              'jvm_heap_definition': 'Sum of HotSpot used heap space counters across observed Java processes; omit incomplete samples'},
        'cancellation': {'requested': len(cancellations), 'acknowledged': len(acknowledged),
                         'timed_out': timed_out, 'unresolved': len(cancellations) - len(acknowledged) - timed_out,
                         'latency_ms': acknowledged},
        'temporary_directories': dirs,
    }
    write_json(EVIDENCE / f'{label}.json', report)
    print(label, {k: {a: b for a, b in op.items() if a != 'latency_ms'} for k, op in operations.items()},
          report['cancellation'], dirs, flush=True)

if __name__ == '__main__':
    main()
