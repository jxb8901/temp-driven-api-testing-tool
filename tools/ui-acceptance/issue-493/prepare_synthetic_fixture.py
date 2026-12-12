#!/usr/bin/env python3
"""Create a synthetic Phase 5A source-divergence fixture in a new scratch directory.

This deliberately does not create an H2 database or a Server-consumable backup.
Use the existing issue-466 application seeder for real disposable H2/Job/Schedule
records after a supported baseline and candidate are available.
"""

import argparse
import hashlib
import json
import os
import platform
import stat
from pathlib import Path


ROOT = Path(__file__).resolve().parents[3]
SCHEMA = "att-phase5a-synthetic-filesystem/v1"
FIXTURE_ID = "phase5a-synthetic-divergence-v1"


class FixtureError(ValueError):
    pass


def validate_output(raw_path):
    requested = Path(raw_path).expanduser()
    if not requested.is_absolute():
        raise FixtureError("--output must be an absolute path outside the checkout")
    output = requested.resolve()
    if output == ROOT or ROOT in output.parents:
        raise FixtureError("--output must not be inside the repository checkout")
    if requested.exists() or requested.is_symlink() or output.exists():
        raise FixtureError("--output must be a new, nonexistent directory; nothing was overwritten")
    if not output.parent.is_dir():
        raise FixtureError("--output parent must already exist; the tool will not create parent paths")
    if os.name == "nt" or not hasattr(os, "chmod"):
        raise FixtureError("the executable-mode fixture requires a POSIX filesystem")
    return output


def _write(root, relative, content, mode=0o640):
    destination = root / relative
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_text(content, encoding="utf-8", newline="\n")
    os.chmod(destination, mode)
    return destination


def _inventory(root, tree_names):
    entries = []
    for tree_name in tree_names:
        tree = root / tree_name
        for path in sorted(tree.rglob("*")):
            if path.is_symlink():
                raise FixtureError("generated source fixture unexpectedly contains a symbolic link")
            if path.is_file():
                relative = path.relative_to(root).as_posix()
                entries.append({
                    "path": relative,
                    "sha256": hashlib.sha256(path.read_bytes()).hexdigest(),
                    "mode": format(stat.S_IMODE(path.stat().st_mode), "04o"),
                })
    return entries


def prepare(output):
    output.mkdir(mode=0o700)
    marker = {
        "schemaVersion": SCHEMA,
        "fixtureId": FIXTURE_ID,
        "synthetic": True,
        "disposable": True,
        "databaseIncluded": False,
        "source": "generated test data; no installation or user data is copied",
    }
    (output / ".att-phase5a-fixture.json").write_text(
        json.dumps(marker, indent=2, sort_keys=True) + "\n", encoding="utf-8")

    active = "legacy-active-projection"
    live = "configured-live"
    _write(output, f"{active}/packages/payments/package.yaml",
           "schemaVersion: att-package/v1\nmetadata: {name: Synthetic payments active}\n")
    _write(output, f"{live}/packages/payments/package.yaml",
           "schemaVersion: att-package/v1\nmetadata: {name: Synthetic payments configured}\n")
    _write(output, f"{active}/packages/payments/templates/PAYMENT/template.yaml",
           "schemaVersion: att-template/v3.6\nname: PAYMENT\ndescription: Active synthetic template\nactions: {record: {type: log, message: active}}\n")
    _write(output, f"{live}/packages/payments/templates/PAYMENT/template.yaml",
           "schemaVersion: att-template/v3.6\nname: PAYMENT\ndescription: Configured synthetic template\nactions: {record: {type: log, message: configured}}\n")
    script = "#!/bin/sh\nprintf '%s\\n' 'synthetic fixture only'\n"
    _write(output, f"{active}/packages/payments/tools/check.sh", script, 0o750)
    _write(output, f"{live}/packages/payments/tools/check.sh", script, 0o640)

    shared_package = (
        "schemaVersion: att-package/v1\n"
        "metadata: {name: Synthetic ledger}\n"
    )
    _write(output, f"{active}/packages/ledger/package.yaml", shared_package)
    _write(output, f"{live}/packages/ledger/package.yaml", shared_package)
    _write(output, f"{active}/global-config/config/config.yaml",
           "schemaVersion: att-config/v2.15\nenvironment: SIT\n")
    _write(output, f"{live}/global-config/config/config.yaml",
           "schemaVersion: att-config/v2.15\nenvironment: UAT\n")

    job_id = "J0000000000000493"
    _write(output, f"application-data/jobs/{job_id}/output/case.log",
           "fixture=synthetic\ncase=PAYMENT-001\nstatus=PASS\n")
    _write(output, f"application-data/jobs/{job_id}/events.jsonl",
           '{"type":"completed","fixture":"synthetic"}\n')

    seed_plan = {
        "schemaVersion": "att-phase5a-seed-plan/v1",
        "notice": "Examples only. These are not H2 rows and cannot be imported directly.",
        "verifiedH2File": "application-data/db/att-server.mv.db",
        "applicationTablesToSeedThroughTheSupportedBaseline": [
            "auth_users", "jobs", "load_schedules", "load_schedule_executions",
            "source_publication_audit",
        ],
        "users": [
            {"loginId": "fixture-admin", "role": "ADMIN", "active": True},
            {"loginId": "fixture-runner", "role": "USER", "active": True},
        ],
        "jobs": [
            {"jobId": job_id, "command": "RUN", "principal": "fixture-runner",
             "status": "SUCCEEDED", "artifactRoot": f"application-data/jobs/{job_id}",
             "source": "legacy fixture seed only"},
            {"jobId": "J0000000000000494", "command": "LOAD", "principal": "fixture-runner",
             "status": "SUCCEEDED", "source": "legacy fixture seed only"},
        ],
        "schedule": {
            "scheduleId": "S5A000000000000000000000000000001",
            "owner": "fixture-runner", "enabled": False,
            "occurrenceId": "S5A000000000000000000000000000001:2026-01-01T00:00:00Z",
            "note": "disabled synthetic occurrence; do not dispatch automatically",
        },
        "pendingAuthoringState": {
            "kind": "synthetic process-local change-set descriptor",
            "note": "pending ChangeSets are not durable H2 rows; export reviewed content before stopping the legacy Server",
        },
    }
    (output / "seed-plan.json").write_text(
        json.dumps(seed_plan, indent=2, sort_keys=True) + "\n", encoding="utf-8")

    source_trees = [active, live]
    manifest = {
        **marker,
        "baseline": {"label": "4.6.2 migration target", "exactBuild": "must be recorded per rehearsal"},
        "createdAt": "not recorded by this deterministic fixture generator",
        "platform": platform.platform(),
        "purpose": "Show content, global-config and executable-mode divergence without choosing either tree.",
        "activeProjection": active,
        "configuredLiveTree": live,
        "decision": "BLOCK_AND_RECONCILE_EXPLICITLY",
        "files": _inventory(output, source_trees),
        "seedPlan": "seed-plan.json",
        "limitations": [
            "No H2 file, Server process, credential, installed package, active pointer, or archived revision is created.",
            "legacy-active-projection is a content comparison input, not a SourceRevisionStore directory.",
            "Use the issue-466 disposable application seeder to create real H2, Jobs, Schedules, and publication-history records.",
            "This fixture is not a 4.6.2 backup and cannot be used as an upgrade or rollback input.",
        ],
    }
    (output / "fixture-manifest.json").write_text(
        json.dumps(manifest, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    return manifest


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True, help="new absolute scratch directory outside this checkout")
    args = parser.parse_args(argv)
    try:
        output = validate_output(args.output)
        manifest = prepare(output)
    except (FixtureError, OSError) as failure:
        parser.error(str(failure))
    print(json.dumps({
        "status": "SYNTHETIC_FIXTURE_CREATED",
        "path": str(output),
        "fileCount": len(manifest["files"]),
        "databaseIncluded": False,
        "decision": manifest["decision"],
    }, indent=2))


if __name__ == "__main__":
    main()
