import json
import pathlib
import shutil
import sys
import tarfile
import xml.etree.ElementTree as ET

worktree, mode, port, editing, evidence, tomcat_home = sys.argv[1:]
root = pathlib.Path(evidence).resolve()
worktree = pathlib.Path(worktree).resolve()
port = int(port)
if mode not in ('container', 'local') or editing not in ('true', 'false', 'central-only', 'package-only') or not 1024 <= port <= 65535:
    raise SystemExit('Use container or local mode, a nonprivileged port, and false, true, central-only, or package-only legacy flags.')
central_editing = editing in ('true', 'central-only')
package_editing = editing in ('true', 'package-only')
state = root / ('stock-' + mode + '-' + editing)
if root.is_relative_to(worktree):
    raise SystemExit("Keep the evidence directory outside the tested checkout.")
state.mkdir(mode=0o700)
base = state / 'tomcat'
home = state / 'att'
stock = pathlib.Path(tomcat_home).resolve()
shutil.copytree(stock / 'conf', base / 'conf')
for folder in ['logs', 'temp', 'webapps', 'work']:
    (base / folder).mkdir()
for folder in [home / 'lib', home / 'config', state / 'data']:
    folder.mkdir(parents=True)
local = worktree / 'att-dist/target/att-4.6.2-local.tar.gz'
with tarfile.open(local) as archive:
    for entry in archive:
        parts = pathlib.PurePosixPath(entry.name).parts
        if entry.isfile() and len(parts) == 3 and parts[:2] == ('att-4.6.2-local', 'lib') and parts[2].endswith('.jar'):
            with archive.extractfile(entry) as contents, (home / 'lib' / parts[2]).open('xb') as output:
                shutil.copyfileobj(contents, output)
if not (home / 'lib/att-local-4.6.2.jar').is_file():
    raise SystemExit('Matching Local runtime jar is missing from the distribution.')
shutil.copyfile(worktree / 'att-server/target/att-server-4.6.2.war', base / 'webapps/tools#att.war')
server_path = base / 'conf/server.xml'
server = ET.parse(server_path)
server.getroot().set('port', '-1')
service = server.find('Service')
for connector in service.findall('Connector'):
    if connector.get('protocol') != 'HTTP/1.1':
        service.remove(connector)
        continue
    connector.set('address', '127.0.0.1')
    connector.set('port', str(port))
host = service.find('Engine/Host')
host.set('unpackWARs', 'false')
host.set('autoDeploy', 'false')
server.write(server_path)
roles = ET.Element('tomcat-users')
for role in ('ATT_USER', 'ATT_ADMIN'):
    ET.SubElement(roles, 'role', rolename=role)
for user, role in [('observer', 'ATT_USER'), ('payments', 'ATT_USER'), ('shared-editor', 'ATT_USER'), ('phaseadmin', 'ATT_ADMIN')]:
    ET.SubElement(roles, 'user', username=user, password='FixtureLocalOnly123!', roles=role)
ET.ElementTree(roles).write(base / 'conf/tomcat-users.xml')
(home / 'config/config.yaml').write_text('''schemaVersion: att-config/v2.12
environment: SIT
environments:
  SIT: {}
  UAT: {}
testcase:
  root: testcase
templates:
  root: templates
''')
shared_tools = home / 'config/tools'
shared_tools.mkdir(parents=True)
(home / 'config/source-references.yaml').write_text("helperFile: '&{config/tools/att-helper.sh}'\n")
(shared_tools / 'att-helper.sh').write_text(
    '# ATT #466 synthetic safe-source fixture\necho password=ATT466_SYNTHETIC_SECRET_CANARY_ONLY\n')
packages = state / 'packages'
for package in ('default', 'payments'):
    pkg = packages / package
    for relative in ['testcase', 'templates/LOCAL_SMOKE', 'templates/READ_ONLY_LINKS', 'tools/demo', 'load', 'testdata']:
        (pkg / relative).mkdir(parents=True)
    files = {
        'package.yaml': 'schemaVersion: att-package/v1\ntestdata: {descriptors: [testdata/generated.yaml]}\n',
        'templates/LOCAL_SMOKE/template.yaml': 'schemaVersion: att-template/v3.6\nname: LOCAL_SMOKE\ndescription: Loopback log-only workload\nactions:\n  message:\n    type: log\n    message: baseline fixture\n',
        'templates/LOCAL_SMOKE/debug.yaml': 'schemaVersion: att-debug/v1.2\ninputs: {}\n',
        'templates/READ_ONLY_LINKS/template.yaml': "schemaVersion: att-template/v3.6\nname: READ_ONLY_LINKS\ndescription: Synthetic read-only Visual and File Expression fixture\nactions:\n  inspectPayload:\n    type: log\n    message: '&{./payload.xml}'\n",
        'templates/READ_ONLY_LINKS/debug.yaml': 'schemaVersion: att-debug/v1.2\ninputs: {}\n',
        'templates/READ_ONLY_LINKS/payload.xml': '<fixture>ATT466_SAFE_PACKAGE_PAYLOAD</fixture>\n',
        'tools/demo/tool-group.yaml': 'schemaVersion: att-tool-group/v3.0\nid: demo\nname: Fixture group\ndescription: Read-only fixture group\ntools: [inspect.yaml]\n',
        'tools/demo/inspect.yaml': 'schemaVersion: att-tool/v1\nid: inspect\nname: Fixture Tool\ncommand: [sh, tools/demo/check.sh]\nstdoutFormat: text\narguments: {}\n',
        'tools/demo/check.sh': '#!/bin/sh\necho safe\n',
        'load/scenario.yaml': 'schemaVersion: att-load/v1.6\nworkloads:\n  - id: fixture\n    target: {type: template, id: LOCAL_SMOKE}\n    load: {users: 1, duration: 2s}\n',
        'testdata/generated.yaml': "schemaVersion: att-testdata/v1.0\nid: generatedAccounts\nrecords:\n  generate:\n    seq: {from: 1000, to: 1002, format: '%06d'}\n  record: {id: 'A-%{seq}'}\nselection: {strategy: sequential, exhaustion: stop}\n",
    }
    for relative, content in files.items():
        (pkg / relative).write_text(content)
    (pkg / 'tools/demo/check.sh').chmod(0o700)
(state / 'server.yaml').write_text(f'''server:
  auth:
    mode: {mode}
  authenticationRequired: true
  centralConfigurationEditingEnabled: {str(central_editing).lower()}
  packageConfiguration:
    sourceEditingEnabled: {str(package_editing).lower()}
  runtimeConfigPath: {json.dumps(str(home / 'config/config.yaml'))}
  dataDir: {json.dumps(str(state / 'data'))}
  inlineLoad:
    enabled: true
  inspection:
    enabled: true
    maxConcurrent: 1
    queuedLimit: 8
    timeoutMs: 30000
    heapMaxMb: 256
    safeTextSources:
      default:
        - config/tools/att-helper.sh
  scheduling:
    enabled: true
workers:
  maxConcurrent: 1
  queuedLimit: 1
  maxConcurrentLoad: 2
packages:
  allowedRoots: [{json.dumps(str(packages))}]
  entries:
    default: {json.dumps(str(packages / 'default'))}
    payments:
      path: {json.dumps(str(packages / 'payments'))}
      editors: [shared-editor]
''')
print(state)
