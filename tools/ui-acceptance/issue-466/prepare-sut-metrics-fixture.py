import hashlib
import json
import pathlib
import socket
import sys

state = pathlib.Path(sys.argv[1]).resolve(strict=True)
port = int(sys.argv[2])
marker_path = state / '.att-466-disposable-fixture.json'
config_path = state / 'att' / 'config' / 'config.yaml'
if not 1024 <= port <= 65535:
    raise SystemExit('Use a nonprivileged loopback Prometheus fixture port.')
try:
    with socket.socket() as listener:
        listener.bind(('127.0.0.1', port))
except OSError as failure:
    raise SystemExit('The synthetic Prometheus loopback port is unavailable.') from failure
if not marker_path.is_file() or not config_path.is_file():
    raise SystemExit('The disposable fixture marker and Runtime Config must already exist.')
marker = json.loads(marker_path.read_text())
if marker.get('schema') != 'att-466-disposable-fixture/v1' or marker.get('disposable') is not True:
    raise SystemExit('Refusing to modify an unmarked or non-disposable fixture.')
if marker.get('tomcat', {}).get('status') != 'stopped':
    raise SystemExit('Stop the fixture Tomcat before installing the synthetic catalog.')
if marker.get('sutMetricsFixture'):
    raise SystemExit('A SUT Metrics fixture is already installed in this state directory.')
original = config_path.read_text()
if not original.startswith('schemaVersion: att-config/v2.12\n') or '\nsutMetrics:' in original:
    raise SystemExit('The fixture Runtime Config is not the expected clean stock input.')
updated = original.replace('schemaVersion: att-config/v2.12', 'schemaVersion: att-config/v2.14', 1)
updated += f'''\nsutMetrics:
  dataSources:
    - schemaVersion: att-sut-metrics-source/v1
      id: prom-main
      name: ATT466 Synthetic Local Prometheus
      provider: PROMETHEUS
      url: http://127.0.0.1:{port}
      apiPath: /api/v1/query_range
      tls: {{verify: true}}
      auth: {{mode: BEARER, secretRef: ATT466_SYNTHETIC_PROM_TOKEN}}
      readers: ['*']
      readRoles: [USER]
      limits: {{connectTimeoutMs: 1000, requestTimeoutMs: 5000, maxRangeSeconds: 3600,
        maxResponseBytes: 1048576, maxSamplesPerJob: 1000, maxSeriesPerJob: 10}}
  metricSources: []
  groups: []
  profiles:
    - schemaVersion: att-sut-metrics-profile/v1
      id: synthetic-profile
      name: ATT466 Synthetic Profile
      kind: base
      category: app
      params: {{instance: {{type: promLabelValue, required: true}}}}
      overridableParams: [instance]
      metrics:
        - {{id: up, title: Synthetic availability, unit: ratio, kind: gauge, query: 'up{{instance="{{{{instance}}}}"}}'}}
'''
config_path.write_text(updated)
marker['sutMetricsFixture'] = {
    'disposable': True,
    'sourceId': 'prom-main',
    'profileId': 'synthetic-profile',
    'mockPort': port,
    'configSha256': hashlib.sha256(updated.encode()).hexdigest(),
}
marker_path.write_text(json.dumps(marker, indent=2, sort_keys=True) + '\n')
print('Installed synthetic config-backed SUT Metrics source/profile fixture.')
