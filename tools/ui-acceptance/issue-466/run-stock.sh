#!/bin/sh
set -eu
umask 077
if [ "${ATT_466_ASSERT_CANDIDATE:-0}" = 1 ] && [ "$(id -u)" -eq 0 ]; then
    echo "Run the candidate Tomcat check as a non-root user." >&2
    exit 1
fi
scripts=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
evidence=${ATT_466_EVIDENCE_DIR:?Set ATT_466_EVIDENCE_DIR to a fresh private directory outside the checkout}
state_dir=${ATT_466_STATE_DIR:?Set ATT_466_STATE_DIR to a fresh disposable fixture directory outside evidence and checkouts}
worktree=$1
mode=$2
port=$3
editing=$4
export JAVA_HOME=${JAVA_HOME:?Set JAVA_HOME to the Java 17 installation}
export CATALINA_HOME=${ATT_466_TOMCAT_HOME:?Set ATT_466_TOMCAT_HOME to the stock Tomcat installation}
state=$(python3 "$scripts/prepare-stock.py" "$worktree" "$mode" "$port" "$editing" "$evidence" "$state_dir" "$CATALINA_HOME")
export CATALINA_BASE="$state/tomcat"
export ATT_HOME="$state/att"
export ATT_SERVER_CONFIG="$state/server.yaml"
base="http://127.0.0.1:$port"
pid=
mock_pid=
mock_port=
if [ "${ATT_466_SUT_METRICS_SMOKE:-0}" = 1 ]; then
    test "$mode" = local && test "${ATT_466_ASSERT_CANDIDATE:-0}" = 1 || {
        echo "The packaged SUT Metrics check requires a local-auth candidate fixture." >&2
        exit 1
    }
    mock_port=${ATT_466_PROMETHEUS_PORT:?Set ATT_466_PROMETHEUS_PORT to an unused loopback port}
    python3 "$scripts/prepare-sut-metrics-fixture.py" "$state" "$mock_port"
    export ATT_SECRET_ATT466_SYNTHETIC_PROM_TOKEN=ATT466_TEST_ONLY_PROM_TOKEN
fi
finalize() {
    result=$?
    trap - EXIT
    if [ -n "$pid" ]; then
        kill "$pid" 2>/dev/null || :
        wait "$pid" 2>/dev/null || :
        python3 "$scripts/fixture-safety.py" stopped "$state" "$pid"
    fi
    if [ -n "$mock_pid" ]; then
        kill "$mock_pid" 2>/dev/null || :
        wait "$mock_pid" 2>/dev/null || :
    fi
    python3 - "$state" "$evidence" "$result" <<'PY'
import hashlib, json, pathlib, sys
state, evidence = map(pathlib.Path, sys.argv[1:3])
result = int(sys.argv[3])
marker = json.loads((state / '.att-466-disposable-fixture.json').read_text())
files = {}
for name in ('health.json', 'version.json', 'studio.jsonl', 'source-history-before.json', 'pending-record.json', 'upgrade-seed.json', 'prometheus-observed.json'):
    path = state / name
    if path.is_file():
        files[name] = hashlib.sha256(path.read_bytes()).hexdigest()
prometheus = state / 'prometheus-observed.json'
(evidence / 'fixture-evidence.json').write_text(json.dumps({
    'schema': 'att-466-fixture-evidence/v1',
    'fixtureId': marker['fixtureId'],
    'testedCommit': marker['baselineCommit'],
    'authMode': marker['authMode'],
    'legacyFlags': marker['legacyFlags'],
    'tomcatStopped': marker['tomcat']['status'] == 'stopped',
    'exitCode': result,
    'syntheticPrometheus': json.loads(prometheus.read_text()) if prometheus.is_file() else None,
    'sanitizedArtifactSha256': files,
}, indent=2, sort_keys=True) + '\n')
PY
    exit "$result"
}
trap finalize EXIT
trap 'exit 130' HUP INT TERM
if [ "${ATT_466_SUT_METRICS_SMOKE:-0}" = 1 ]; then
    node "$scripts/prometheus-fixture.cjs" "$mock_port" "$state" >"$state/prometheus.log" 2>&1 &
    mock_pid=$!
    ready=false
    for attempt in $(seq 1 30); do
        if curl --fail --silent --max-time 1 "http://127.0.0.1:$mock_port/health" >/dev/null; then
            ready=true
            break
        fi
        if ! kill -0 "$mock_pid" 2>/dev/null; then
            cat "$state/prometheus.log" >&2
            exit 1
        fi
        sleep 1
    done
    test "$ready" = true || { echo "The synthetic loopback Prometheus fixture did not start." >&2; exit 1; }
fi
"$CATALINA_HOME/bin/catalina.sh" run >"$state/tomcat.log" 2>&1 &
pid=$!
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
node "$scripts/stock-studio.cjs" "$worktree" "$base" "$mode" "$state" >"$state/studio.jsonl" 2>"$state/studio.err"
if [ "${ATT_466_SUT_METRICS_SMOKE:-0}" = 1 ]; then
    node "$scripts/run-form-packaged.cjs" "$worktree" "$base" >"$state/run-form.jsonl" 2>"$state/run-form.err"
    node "$scripts/settings-sut-metrics-packaged.cjs" "$worktree" "$base" "$state" >"$state/settings-sut-metrics.jsonl" 2>"$state/settings-sut-metrics.err"
fi
if [ "${ATT_466_SEED_EXISTING_UPGRADE:-0}" = 1 ]; then
    test "$mode" = container || { echo "Seed the upgrade fixture in container auth mode." >&2; exit 1; }
    node "$scripts/seed-existing-upgrade.cjs" "$base" "$state" >"$state/upgrade-seed.json"
fi
if [ "${ATT_466_ASSERT_CANDIDATE:-0}" = 1 ]; then
    grep -Fq 'server.centralConfigurationEditingEnabled is deprecated and cannot enable online source authoring.' "$state/tomcat.log"
    grep -Fq 'server.packageConfiguration.sourceEditingEnabled is deprecated and cannot enable online source authoring.' "$state/tomcat.log"
fi
