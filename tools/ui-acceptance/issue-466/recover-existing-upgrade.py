#!/usr/bin/env python3
"""Restore only the matching stopped ATT #466 disposable upgrade fixture."""

import importlib.machinery
import json
import pathlib
import sys

here = pathlib.Path(__file__).resolve().parent
module = importlib.machinery.SourceFileLoader("upgrade", str(here / "prepare-existing-upgrade.py")).load_module()
fixture_safety = module.fixture_safety


def main():
    if len(sys.argv) != 3:
        raise SystemExit("Usage: recover-existing-upgrade.py FIXTURE_STATE EVIDENCE_DIR")
    state = pathlib.Path(sys.argv[1]).resolve(strict=True)
    evidence = pathlib.Path(sys.argv[2]).resolve(strict=True)
    module.validate_disjoint({"fixture state": state, "evidence": evidence})
    marker = fixture_safety.read_marker(state)
    if marker.get("baselineCommit") != module.M0:
        raise SystemExit("Recovery only accepts the pinned M0 disposable fixture.")
    manifest = json.loads((evidence / "upgrade-input.json").read_text())
    backup = evidence / "m0-before-upgrade"
    backup_marker = fixture_safety.read_marker(backup)
    if (manifest.get("schema") != "att-466-upgrade-input/v1"
            or manifest.get("fixtureId") != marker.get("fixtureId")
            or backup_marker.get("fixtureId") != marker.get("fixtureId")
            or manifest.get("m0Commit") != module.M0):
        raise SystemExit("Recovery evidence does not match this fixture identity and M0 baseline.")
    failed_state = module.restore_state(state, backup, marker["fixtureId"])
    (evidence / "recovery-evidence.json").write_text(json.dumps({
        "schema": "att-466-recovery-evidence/v1",
        "fixtureId": marker["fixtureId"],
        "restoredM0Commit": module.M0,
        "tomcatStopped": True,
        "failedCandidateStatePreserved": True,
    }, indent=2, sort_keys=True) + "\n")
    print(json.dumps({"restored": True, "failedCandidateStatePreserved": True}))


if __name__ == "__main__":
    main()
