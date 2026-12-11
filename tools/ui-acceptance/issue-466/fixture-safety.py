#!/usr/bin/env python3
"""Private state marker helpers for the #466 disposable Tomcat fixtures."""

import json
import os
import pathlib
import sys
import tempfile

MARKER = ".att-466-disposable-fixture.json"
SCHEMA = "att-466-disposable-fixture/v1"


def marker_path(state):
    return pathlib.Path(state) / MARKER


def read_marker(state):
    path = marker_path(state)
    try:
        marker = json.loads(path.read_text())
    except (OSError, ValueError) as failure:
        raise SystemExit("Fixture marker is missing or invalid; refusing to use this state.") from failure
    if marker.get("schema") != SCHEMA or marker.get("disposable") is not True:
        raise SystemExit("Fixture marker does not identify an ATT #466 disposable fixture.")
    return marker


def write_marker(state, marker):
    path = marker_path(state)
    fd, temporary = tempfile.mkstemp(prefix=path.name + ".", dir=path.parent)
    try:
        with os.fdopen(fd, "w") as output:
            json.dump(marker, output, indent=2, sort_keys=True)
            output.write("\n")
            output.flush()
            os.fsync(output.fileno())
        os.replace(temporary, path)
    except BaseException:
        try:
            os.unlink(temporary)
        except FileNotFoundError:
            pass
        raise


def main():
    if len(sys.argv) != 4 or sys.argv[1] not in ("running", "stopped"):
        raise SystemExit("Usage: fixture-safety.py running|stopped STATE_DIR PID")
    mode, state_arg, pid_arg = sys.argv[1:]
    state = pathlib.Path(state_arg).resolve(strict=True)
    pid = int(pid_arg)
    if pid <= 1:
        raise SystemExit("Invalid Tomcat process ID.")
    marker = read_marker(state)
    current = marker.get("tomcat", {})
    if mode == "running":
        if current.get("status") != "stopped":
            raise SystemExit("Fixture marker says a Tomcat process is already active.")
        marker["tomcat"] = {"status": "running", "pid": pid}
    else:
        if current.get("status") == "stopped":
            return
        if current.get("status") != "running" or current.get("pid") != pid:
            raise SystemExit("Fixture marker does not match the Tomcat process being stopped.")
        try:
            os.kill(pid, 0)
        except ProcessLookupError:
            marker["tomcat"] = {"status": "stopped"}
        else:
            raise SystemExit("Tomcat is still running; fixture remains marked active.")
    write_marker(state, marker)


if __name__ == "__main__":
    main()
