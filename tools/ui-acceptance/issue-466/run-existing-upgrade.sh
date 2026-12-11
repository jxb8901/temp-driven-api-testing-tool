#!/bin/sh
set -eu
umask 077
scripts=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
evidence=${ATT_466_EVIDENCE_DIR:?Set ATT_466_EVIDENCE_DIR to a fresh private directory outside the checkouts}
if [ "$(id -u)" -eq 0 ]; then
    echo "Run the candidate Tomcat upgrade check as a non-root user." >&2
    exit 1
fi
candidate=$1
m0=$2
state_input=$3
port=$4
export JAVA_HOME=${JAVA_HOME:?Set JAVA_HOME to the Java 17 installation}
export CATALINA_HOME=${ATT_466_TOMCAT_HOME:?Set ATT_466_TOMCAT_HOME to the stock Tomcat installation}
state=$(python3 "$scripts/prepare-existing-upgrade.py" "$candidate" "$m0" "$state_input" "$port" "$evidence" "$CATALINA_HOME")
export CATALINA_BASE="$state/tomcat"
export ATT_HOME="$state/att"
export ATT_SERVER_CONFIG="$state/server.yaml"
base="http://127.0.0.1:$port"
"$CATALINA_HOME/bin/catalina.sh" run >"$state/tomcat.log" 2>&1 &
pid=$!
finalize() {
    result=$?
    trap - EXIT
    kill "$pid" 2>/dev/null || :
    wait "$pid" 2>/dev/null || :
    python3 "$scripts/fixture-safety.py" stopped "$state" "$pid"
    if [ -f "$state/upgrade-observation.json" ]; then
        if ! node "$scripts/verify-existing-upgrade-db.cjs" "$candidate" "$state" >/dev/null; then
            result=1
        fi
    fi
    python3 - "$state" "$evidence" "$result" <<'PY'
import hashlib, json, pathlib, sys
state, evidence = map(pathlib.Path, sys.argv[1:3])
result = int(sys.argv[3])
marker = json.loads((state / '.att-466-disposable-fixture.json').read_text())
files = {}
for name in ('health.json', 'version.json', 'studio.jsonl', 'upgrade-observation.json'):
    path = state / name
    if path.is_file():
        files[name] = hashlib.sha256(path.read_bytes()).hexdigest()
preservation = state / 'upgrade-preservation.json'
if preservation.is_file():
    files['upgrade-preservation.json'] = hashlib.sha256(preservation.read_bytes()).hexdigest()
(evidence / 'upgrade-evidence.json').write_text(json.dumps({
    'schema': 'att-466-upgrade-evidence/v1',
    'fixtureId': marker['fixtureId'],
    'm0Commit': '780a422c1a2fa3399a790aa7f3de912312cb35c5',
    'candidateCommit': marker.get('upgradedToCommit'),
    'tomcatStopped': marker['tomcat']['status'] == 'stopped',
    'exitCode': result,
    'sanitizedArtifactSha256': files,
}, indent=2, sort_keys=True) + '\n')
PY
    exit "$result"
}
trap finalize EXIT
trap 'exit 130' HUP INT TERM
python3 "$scripts/fixture-safety.py" running "$state" "$pid"
for attempt in $(seq 1 70); do
    if curl --fail --silent --max-time 2 "$base/tools/att/api/v1/health" >"$state/health.json"; then
        break
    fi
    if ! kill -0 "$pid" 2>/dev/null; then
        tail -35 "$state/tomcat.log" >&2
        exit 1
    fi
    sleep 1
done
test -s "$state/health.json" || { tail -35 "$state/tomcat.log" >&2; exit 1; }
curl --fail --silent "$base/tools/att/api/v1/version" >"$state/version.json"
: "${ATT_466_ASSERT_CANDIDATE:=1}"
: "${ATT_466_OPERATIONAL_SMOKE:=1}"
ATT_466_REQUIRE_PRIOR_DATA=1
export ATT_466_ASSERT_CANDIDATE ATT_466_OPERATIONAL_SMOKE ATT_466_REQUIRE_PRIOR_DATA
node "$scripts/stock-studio.cjs" "$candidate" "$base" container "$state" >"$state/studio.jsonl" 2>"$state/studio.err"
grep -Fq 'server.centralConfigurationEditingEnabled is deprecated and cannot enable online source authoring.' "$state/tomcat.log"
grep -Fq 'server.packageConfiguration.sourceEditingEnabled is deprecated and cannot enable online source authoring.' "$state/tomcat.log"
node "$scripts/verify-existing-upgrade.cjs" "$base" "$state" >"$state/upgrade-observation.stdout.json"
python3 - "$scripts/prepare-existing-upgrade.py" "$state" "$evidence" <<'PY'
import importlib.machinery, json, pathlib, sys
module = importlib.machinery.SourceFileLoader('upgrade', sys.argv[1]).load_module()
state, evidence = map(pathlib.Path, sys.argv[2:4])
expected = json.loads((evidence / 'upgrade-input.json').read_text())['sourceRevisionStore']
actual = module.revision_state(state)
if actual != expected:
    raise SystemExit('Source revision identities or active pointers changed across the candidate upgrade.')
print(json.dumps({'sourceRevisionStorePreserved': True, 'candidateHistoryApiRetired': True}))
PY
