import base64
import hashlib
import json
import pathlib
import shutil
import subprocess
import sys
import tarfile
import xml.etree.ElementTree as ET

state, candidate, port, evidence = sys.argv[1:]
state = pathlib.Path(state).resolve()
candidate = pathlib.Path(candidate).resolve()
root = pathlib.Path(evidence).resolve()
port = int(port)
if not 1024 <= port <= 65535:
    raise SystemExit('Use a nonprivileged loopback port.')
if root.is_relative_to(candidate):
    raise SystemExit('Keep the upgrade evidence outside the candidate checkout.')
if not (state / 'data/db/att-server.mv.db').is_file():
    raise SystemExit('The supplied M0 fixture has no persisted H2 database.')
if not (state / 'studio.jsonl').is_file() or not (state / 'tomcat.log').is_file():
    raise SystemExit('Run the M0 stock browser smoke with operational checks before upgrading this fixture.')
if not (candidate / 'att-server/target/att-server-4.6.2.war').is_file():
    raise SystemExit('Build the candidate packaged WAR before preparing the upgrade.')
local_archive = candidate / 'att-dist/target/att-4.6.2-local.tar.gz'
if not local_archive.is_file():
    raise SystemExit('The candidate Local runtime archive is missing.')
server_config = state / 'server.yaml'
config_text = server_config.read_text()
for expected in [str(state / 'data'), str(state / 'packages'), str(state / 'att/config/config.yaml')]:
    if expected not in config_text:
        raise SystemExit(f'The existing Server configuration does not point to the upgrade fixture: {expected}')

backup = root / 'm0-before-upgrade'
if backup.exists():
    raise SystemExit('Keep a fresh evidence directory for each upgrade run.')
shutil.copytree(state, backup, symlinks=False)

tomcat = state / 'tomcat'
server_path = tomcat / 'conf/server.xml'
server = ET.parse(server_path)
service = server.find('Service')
for connector in service.findall('Connector'):
    if connector.get('protocol') != 'HTTP/1.1':
        service.remove(connector)
    else:
        connector.set('address', '127.0.0.1')
        connector.set('port', str(port))
server.write(server_path)

war = tomcat / 'webapps/tools#att.war'
if not war.is_file():
    raise SystemExit('The M0 stock WAR is missing from the populated fixture.')
war.unlink()
shutil.copy2(candidate / 'att-server/target/att-server-4.6.2.war', war)
local_jar = state / 'att/lib/att-local-4.6.2.jar'
if not local_jar.is_file():
    raise SystemExit('The M0 version-matched Local runtime jar is missing.')
local_jar.unlink()
with tarfile.open(local_archive) as archive:
    matches = [entry for entry in archive.getmembers()
               if entry.isfile() and pathlib.PurePosixPath(entry.name).parts == ('att-4.6.2-local', 'lib', 'att-local-4.6.2.jar')]
    if len(matches) != 1:
        raise SystemExit('The candidate Local runtime archive must contain exactly one version-matched runtime JAR.')
    with archive.extractfile(matches[0]) as source, local_jar.open('xb') as output:
        shutil.copyfileobj(source, output)

package_identities = list((state / 'packages').glob('.*.att-source-revisions-*/identity'))
runtime_config_identities = list(state.glob('.att.att-source-revisions-*/identity'))

def identity_matches(item, expected_root, expected_relative):
    fields = item.read_text().strip().split('\t')
    if len(fields) != 5 or fields[0] != 'att-source-revision-store-v1':
        return False
    def decode(value):
        padded = value + '=' * (-len(value) % 4)
        return base64.urlsafe_b64decode(padded).decode()
    decoded_root = decode(fields[3])
    decoded_relative = decode(fields[4])
    return decoded_root == str(expected_root) and decoded_relative == expected_relative

package_identity_preserved = any(identity_matches(item, state / 'packages/default', 'null')
                                 for item in package_identities)
runtime_config_identity_preserved = any(identity_matches(item, state / 'att', 'config/config.yaml')
                                        for item in runtime_config_identities)
if not package_identity_preserved or not runtime_config_identity_preserved:
    raise SystemExit('The M0 fixture must have stable Package and Central Runtime Config source revision identities before upgrade.')
(root / 'upgrade-input.json').write_text(json.dumps({
    'baselineState': str(state),
    'baselineVersion': '4.6.2',
    'candidateHead': subprocess.check_output(['git', '-C', str(candidate), 'rev-parse', 'HEAD'], text=True).strip(),
    'priorH2DatabaseSha256': hashlib.sha256((backup / 'data/db/att-server.mv.db').read_bytes()).hexdigest(),
    'priorPackageSourceRevisionIdentityPreserved': package_identity_preserved,
    'priorCentralRuntimeConfigSourceRevisionIdentityPreserved': runtime_config_identity_preserved,
    'statePathPreserved': True,
    'stateBackup': str(backup),
    'port': port,
}, indent=2) + '\n')
print(state)
