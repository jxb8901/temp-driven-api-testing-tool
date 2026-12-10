#!/bin/sh
set -eu
umask 077
scripts=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
evidence=${ATT_466_EVIDENCE_DIR:?Set ATT_466_EVIDENCE_DIR to a fresh private directory outside the checkouts}
mkdir -p "$evidence"
if [ "$(id -u)" -eq 0 ]; then
    echo "Run the candidate Tomcat upgrade check as a non-root user." >&2
    exit 1
fi
candidate=$1
baseline=$2
port=$3
export JAVA_HOME=${JAVA_HOME:?Set JAVA_HOME to the Java 17 installation}
export CATALINA_HOME=${ATT_466_TOMCAT_HOME:?Set ATT_466_TOMCAT_HOME to the stock Tomcat installation}
state=$(python3 "$scripts/prepare-existing-upgrade.py" "$baseline" "$candidate" "$port" "$evidence")
export CATALINA_BASE="$state/tomcat"
export ATT_HOME="$state/att"
export ATT_SERVER_CONFIG="$state/server.yaml"
base="http://127.0.0.1:$port"
"$CATALINA_HOME/bin/catalina.sh" run >"$state/tomcat.log" 2>&1 &
pid=$!
stop_tomcat() {
    kill "$pid" 2>/dev/null || :
    wait "$pid" 2>/dev/null || :
}
trap stop_tomcat EXIT
trap 'exit 130' HUP INT TERM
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
