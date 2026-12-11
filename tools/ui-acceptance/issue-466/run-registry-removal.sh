#!/bin/sh
set -eu
umask 077
if [ "$(id -u)" -eq 0 ]; then
    echo "Run the stock Tomcat registry-removal check as a non-root user." >&2
    exit 1
fi
scripts=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
evidence=${ATT_466_EVIDENCE_DIR:?Set ATT_466_EVIDENCE_DIR to a fresh private directory outside the checkout}
state_dir=${ATT_466_STATE_DIR:?Set ATT_466_STATE_DIR to a fresh disposable fixture directory outside evidence and checkouts}
worktree=$1
port=$2
export JAVA_HOME=${JAVA_HOME:?Set JAVA_HOME to the Java 17 installation}
export CATALINA_HOME=${ATT_466_TOMCAT_HOME:?Set ATT_466_TOMCAT_HOME to stock Tomcat 10.1.24}
state=$(python3 "$scripts/prepare-stock.py" "$worktree" container "$port" false "$evidence" "$state_dir" "$CATALINA_HOME")
export CATALINA_BASE="$state/tomcat"
export ATT_HOME="$state/att"
export ATT_SERVER_CONFIG="$state/server.yaml"
base="http://127.0.0.1:$port"
app="$base/tools/att"
pid=
start_tomcat() {
    "$CATALINA_HOME/bin/catalina.sh" run >>"$state/tomcat.log" 2>&1 &
    pid=$!
    python3 "$scripts/fixture-safety.py" running "$state" "$pid"
    for attempt in $(seq 1 70); do
        if curl --fail --silent --max-time 2 "$app/api/v1/health" >"$state/health.json"; then return; fi
        if ! kill -0 "$pid" 2>/dev/null; then tail -35 "$state/tomcat.log" >&2; exit 1; fi
        sleep 1
    done
    tail -35 "$state/tomcat.log" >&2
    exit 1
}
stop_tomcat() {
    if [ -n "$pid" ]; then
        stopping_pid=$pid
        kill "$pid" 2>/dev/null || :
        wait "$pid" 2>/dev/null || :
        python3 "$scripts/fixture-safety.py" stopped "$state" "$stopping_pid"
        pid=
    fi
}
trap stop_tomcat EXIT
trap 'exit 130' HUP INT TERM
start_tomcat
curl --fail --silent --user 'observer:FixtureLocalOnly123!' "$app/api/v1/packages" >"$state/registry-before.json"
python3 - "$state/registry-before.json" <<'PY'
import json, sys
ids = {item.get('packageId') for item in json.load(open(sys.argv[1])).get('items', [])}
if not {'default', 'payments'} <= ids:
    raise SystemExit(f'Initial fixture registry is incomplete: {sorted(ids)}')
print(json.dumps({'registryBeforeRemoval': sorted(ids)}))
PY
python3 "$scripts/remove-stock-package.py" "$state/server.yaml" >"$state/registry-config-change.txt"
stop_tomcat
start_tomcat
curl --fail --silent "$app/api/v1/version" >"$state/version-after-removal.json"
curl --fail --silent --user 'observer:FixtureLocalOnly123!' "$app/api/v1/packages" >"$state/registry-after.json"
python3 - "$state/registry-after.json" <<'PY'
import json, sys
ids = {item.get('packageId') for item in json.load(open(sys.argv[1])).get('items', [])}
if 'default' not in ids or 'payments' in ids:
    raise SystemExit(f'Restarted fixture registry did not remove only payments: {sorted(ids)}')
print(json.dumps({'registryAfterRestart': sorted(ids)}))
PY
: "${ATT_466_ASSERT_CANDIDATE:=1}"
export ATT_466_ASSERT_CANDIDATE
node "$scripts/stock-registry-removal.cjs" "$worktree" "$base" >"$state/registry-removal.jsonl" 2>"$state/registry-removal.err"
