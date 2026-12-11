#!/bin/sh
set -eu
umask 077

scripts=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
if [ "$#" -ne 2 ]; then
    echo "Usage: run-m0-restart-control.sh M0_CHECKOUT PORT" >&2
    exit 2
fi
if [ "$(id -u)" -eq 0 ]; then
    echo "Run the M0 restart control as a non-root Tomcat user." >&2
    exit 1
fi
test -n "$ATT_466_STATE_DIR" || { echo "Set ATT_466_STATE_DIR to the stopped, seeded M0 disposable fixture." >&2; exit 2; }
test -n "$ATT_466_EVIDENCE_DIR" || { echo "Set ATT_466_EVIDENCE_DIR to a fresh private evidence directory." >&2; exit 2; }
test -n "$ATT_466_TOMCAT_HOME" || { echo "Set ATT_466_TOMCAT_HOME to stock Tomcat 10.1.24." >&2; exit 2; }
test -n "$JAVA_HOME" || { echo "Set JAVA_HOME to Java 17." >&2; exit 2; }
state_arg=$ATT_466_STATE_DIR
evidence_arg=$ATT_466_EVIDENCE_DIR
tomcat_arg=$ATT_466_TOMCAT_HOME
worktree_arg=$1
port=$2
state=$(python3 -c 'import pathlib,sys; print(pathlib.Path(sys.argv[1]).resolve(strict=True))' "$state_arg")
worktree=$(python3 -c 'import pathlib,sys; print(pathlib.Path(sys.argv[1]).resolve(strict=True))' "$worktree_arg")
tomcat=$(python3 -c 'import pathlib,sys; print(pathlib.Path(sys.argv[1]).resolve(strict=True))' "$tomcat_arg")
evidence=$(python3 -c 'import pathlib,sys; print(pathlib.Path(sys.argv[1]).resolve())' "$evidence_arg")

# Fail closed before evidence creation or Tomcat startup.
python3 - "$state" "$evidence" "$worktree" "$tomcat" "$port" <<'PY'
import json, pathlib, socket, subprocess, sys
state, evidence, worktree, tomcat = map(pathlib.Path, sys.argv[1:5])
state, evidence, worktree, tomcat = state.resolve(strict=True), evidence.resolve(), worktree.resolve(strict=True), tomcat.resolve(strict=True)
port = int(sys.argv[5])
marker = json.loads((state / ".att-466-disposable-fixture.json").read_text())
if marker.get("schema") != "att-466-disposable-fixture/v1" or marker.get("disposable") is not True:
    raise SystemExit("Fixture is not marked disposable; refusing to restart it.")
if marker.get("baselineCommit") != "780a422c1a2fa3399a790aa7f3de912312cb35c5":
    raise SystemExit("Fixture is not the pinned M0 baseline.")
if marker.get("authMode") != "container" or marker.get("legacyFlags") != "package-only":
    raise SystemExit("Fixture auth mode or legacy flag differs from the seeded control.")
if marker.get("tomcat", {}).get("status") != "stopped":
    raise SystemExit("Fixture marker does not say Tomcat is stopped.")
if subprocess.check_output(["git", "-C", str(worktree), "rev-parse", "HEAD"], text=True).strip() != marker["baselineCommit"]:
    raise SystemExit("M0 checkout HEAD differs from the marked fixture baseline.")
if evidence.exists():
    raise SystemExit("Evidence directory must be fresh and nonexistent.")
for left, right in ((state,evidence),(state,worktree),(state,tomcat),(evidence,worktree),(evidence,tomcat),(worktree,tomcat)):
    if left == right or left in right.parents or right in left.parents:
        raise SystemExit("Fixture state, evidence, checkout, and Tomcat must not overlap.")
if not (state / "pending-record.json").is_file() or not (state / "source-history-before.json").is_file():
    raise SystemExit("Seeded pending-draft or durable-history evidence is missing.")
if not 1024 <= port <= 65535:
    raise SystemExit("Port must be an unprivileged TCP port.")
probe = socket.socket()
try:
    probe.bind(("127.0.0.1", port))
except OSError as failure:
    raise SystemExit("Loopback port is unavailable; refusing to contact an existing service.") from failure
finally:
    probe.close()
PY
mkdir -m 700 "$evidence"
node "$scripts/verify-m0-restart-control.cjs" before "http://127.0.0.1:$port" "$state" "$evidence" "$worktree"

export CATALINA_HOME=$tomcat
export CATALINA_BASE="$state/tomcat"
export ATT_HOME="$state/att"
export ATT_SERVER_CONFIG="$state/server.yaml"
base="http://127.0.0.1:$port"
pid=
finalize() {
    result=$?
    trap - EXIT HUP INT TERM
    if [ -n "$pid" ]; then
        kill "$pid" 2>/dev/null || :
        wait "$pid" 2>/dev/null || :
        python3 "$scripts/fixture-safety.py" stopped "$state" "$pid"
    fi
    python3 - "$state" "$evidence" "$result" <<'PY'
import json, pathlib, sys
state, evidence = map(pathlib.Path, sys.argv[1:3])
result = int(sys.argv[3])
marker = json.loads((state / ".att-466-disposable-fixture.json").read_text())
summary = {"schema":"att-466-m0-restart-control-run/v1","fixtureId":marker["fixtureId"],
           "baselineCommit":marker["baselineCommit"],"tomcatStopped":marker.get("tomcat",{}).get("status")=="stopped",
           "exitCode":result}
(evidence / "m0-restart-control-run.json").write_text(json.dumps(summary,indent=2,sort_keys=True)+"\n")
if not summary["tomcatStopped"]:
    raise SystemExit("Tomcat did not stop cleanly; fixture remains blocked.")
PY
    exit "$result"
}
trap finalize EXIT
trap 'exit 130' HUP INT TERM
"$CATALINA_HOME/bin/catalina.sh" run >"$state/tomcat-restart.log" 2>&1 &
pid=$!
python3 "$scripts/fixture-safety.py" running "$state" "$pid"
ready=false
for attempt in $(seq 1 70); do
    if curl --fail --silent --max-time 2 "$base/tools/att/api/v1/health" >"$state/health-after-restart.json"; then
        ready=true
        break
    fi
    if ! kill -0 "$pid" 2>/dev/null; then
        tail -35 "$state/tomcat-restart.log" >&2
        exit 1
    fi
    sleep 1
done
test "$ready" = true || { tail -35 "$state/tomcat-restart.log" >&2; exit 1; }
curl --fail --silent "$base/tools/att/api/v1/version" >"$state/version-after-restart.json"
node "$scripts/verify-m0-restart-control.cjs" after "$base" "$state" "$evidence" "$worktree"
