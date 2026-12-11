#!/usr/bin/env python3
"""Prepare disposable issue #468 fixture pairs and validate their Packages."""

from __future__ import annotations

import hashlib
import json
import os
import pathlib
import shutil
import subprocess
import tempfile
from datetime import datetime, timezone


ROOT = pathlib.Path(__file__).resolve().parents[4]
FIXTURES = pathlib.Path(__file__).resolve().parent
SOURCE = FIXTURES / "live-source"
MUTATIONS = FIXTURES / "mutations"
PLACEHOLDER_NAMES = (
    "PHASE2D_DB_USERNAME",
    "PHASE2D_DB_PASSWORD",
    "PHASE2D_SIT_TOKEN",
    "PHASE2D_UAT_TOKEN",
)
PLACEHOLDER_VALUE = "att-phase2d-validation-placeholder"


def sha256(path: pathlib.Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def copy_pair(destination: pathlib.Path) -> tuple[pathlib.Path, pathlib.Path]:
    live = destination / "live"
    legacy = destination / "legacy"
    shutil.copytree(SOURCE / "packages", live / "packages", copy_function=shutil.copy2)
    shutil.copytree(SOURCE / "global-config", live / "global-config", copy_function=shutil.copy2)
    shutil.copytree(SOURCE / "packages", legacy / "packages", copy_function=shutil.copy2)
    shutil.copytree(SOURCE / "global-config", legacy / "global-config", copy_function=shutil.copy2)
    return live, legacy


def validate(package_root: pathlib.Path, config_root: pathlib.Path) -> dict[str, object]:
    env = os.environ.copy()
    env["ATT_PACKAGE_ROOT"] = str(package_root)
    for name in PLACEHOLDER_NAMES:
        env[name] = PLACEHOLDER_VALUE
    command = [
        "./att.sh",
        "validate",
        "--config",
        str(config_root / "config" / "config.yaml"),
        "--env",
        "SIT",
        "--package",
        "--format",
        "json",
    ]
    completed = subprocess.run(
        command,
        cwd=ROOT,
        env=env,
        check=False,
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        timeout=60,
    )
    try:
        report = json.loads(completed.stdout)
    except json.JSONDecodeError as exc:
        raise RuntimeError(
            f"VALIDATE did not return JSON (exit {completed.returncode}): {completed.stdout!r}; {completed.stderr!r}"
        ) from exc
    if completed.returncode != 0 or report.get("valid") is not True:
        raise RuntimeError(
            f"VALIDATE failed (exit {completed.returncode}): {completed.stdout!r}; {completed.stderr!r}"
        )
    if report.get("summary", {}).get("errors") != 0:
        raise RuntimeError(f"VALIDATE reported errors: {report!r}")
    return {
        "command": "./att.sh validate --config <temporary>/global-config/config/config.yaml --env SIT --package --format json",
        "package": package_root.name,
        "valid": report["valid"],
        "mode": report.get("mode"),
        "attVersion": report.get("attVersion"),
        "summary": report.get("summary"),
        "exitCode": completed.returncode,
        "stderrEmpty": completed.stderr == "",
    }


def assert_target(package_root: pathlib.Path, relative: str, marker: bytes) -> None:
    path = package_root / relative
    if not path.is_file() or marker not in path.read_bytes():
        raise RuntimeError(f"Expected selected target fixture is missing or mismatched: {relative}")


def main() -> None:
    revision = subprocess.run(
        ["git", "rev-parse", "HEAD"],
        cwd=ROOT,
        check=True,
        text=True,
        stdout=subprocess.PIPE,
    ).stdout.strip()
    working_tree_status = subprocess.run(
        ["git", "status", "--porcelain", "--untracked-files=all"],
        cwd=ROOT,
        check=True,
        text=True,
        stdout=subprocess.PIPE,
    ).stdout
    evidence: dict[str, object] = {
        "evidenceSchemaVersion": 2,
        "recordedAtUtc": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "recordedCodeCommit": revision,
        "workingTreeCleanAtCapture": working_tree_status == "",
        "scope": "local fixture preparation and read-only CLI Package validation",
        "source": "tools/ui-acceptance/issue-468/fixtures/live-source",
        "temporaryDataDeletedOnExit": True,
        "executionEvidence": {
            "externalServicesStarted": {
                "measured": False,
                "basis": "By construction: this preparation script has no service-start operation.",
            },
            "networkRequestsMade": {
                "measured": False,
                "basis": "By construction: the script invokes only local CLI VALIDATE; it has no network client or transport counter. This is not host-wide network instrumentation.",
            },
            "toolsOrJobsExecuted": {
                "measured": False,
                "basis": "By construction: the script invokes only CLI VALIDATE and does not submit Server Jobs; there is no Tool or Job execution counter.",
            },
        },
        "placeholderEnvironmentVariables": list(PLACEHOLDER_NAMES),
        "packageValidationRuns": [],
    }
    with tempfile.TemporaryDirectory(prefix="att-issue-468-fixtures-") as temp_name:
        temp = pathlib.Path(temp_name)
        divergence_root = temp / "selected-default-divergence"
        live, legacy = copy_pair(divergence_root)
        live_payments = live / "packages" / "payments"
        legacy_payments = legacy / "packages" / "payments"

        shutil.copy2(
            MUTATIONS / "template-changed.yaml",
            legacy_payments / "templates" / "phase2d" / "template.yaml",
        )
        shutil.copy2(
            MUTATIONS / "request-changed.txt",
            legacy_payments / "templates" / "phase2d" / "request.txt",
        )
        shutil.copy2(
            MUTATIONS / "debug-sidecar-legacy.yaml",
            legacy_payments / "templates" / "phase2d" / "debug.yaml",
        )
        manifest_live = live_payments / "package.yaml"
        manifest_legacy = legacy_payments / "package.yaml"
        config_live = live / "global-config" / "config" / "config.yaml"
        config_legacy = legacy / "global-config" / "config" / "config.yaml"
        for left, right, label in (
            (manifest_live, manifest_legacy, "Package manifest"),
            (config_live, config_legacy, "Global Config"),
        ):
            if sha256(left) != sha256(right):
                raise RuntimeError(f"The selected-default pair changed its {label}")
        if sha256(live_payments / "templates/phase2d/template.yaml") == sha256(
            legacy_payments / "templates/phase2d/template.yaml"
        ):
            raise RuntimeError("Template mutation did not create a divergent pair")
        if sha256(live_payments / "templates/phase2d/request.txt") == sha256(
            legacy_payments / "templates/phase2d/request.txt"
        ):
            raise RuntimeError("File Expression mutation did not create a divergent pair")
        if b"LIVE-SELECTED-DEFAULT" not in (live_payments / "templates/phase2d/debug.yaml").read_bytes():
            raise RuntimeError("Live debug default marker is missing")
        if b"LEGACY-SELECTED-DEFAULT" not in (legacy_payments / "templates/phase2d/debug.yaml").read_bytes():
            raise RuntimeError("Legacy debug default marker is missing")
        if sha256(live_payments / "templates/phase2d/debug.yaml") == sha256(
            legacy_payments / "templates/phase2d/debug.yaml"
        ):
            raise RuntimeError("Debug sidecar mutation did not create a divergent pair")

        for side, tree in (("live", live), ("legacy", legacy)):
            for package_id in ("default", "payments"):
                package_root = tree / "packages" / package_id
                result = validate(package_root, tree / "global-config")
                result["side"] = side
                evidence["packageValidationRuns"].append(result)

        binding_root = temp / "same-id-sut-binding-divergence"
        binding_live, binding_legacy = copy_pair(binding_root)
        binding_source_live = (
            binding_live / "global-config/config/sut-metrics/prometheus-sit.yaml"
        )
        binding_source_legacy = (
            binding_legacy / "global-config/config/sut-metrics/prometheus-sit.yaml"
        )
        shutil.copy2(MUTATIONS / "prometheus-sit-legacy-binding.yaml", binding_source_legacy)
        live_source = binding_source_live.read_text(encoding="utf-8")
        legacy_source = binding_source_legacy.read_text(encoding="utf-8")
        if "id: phase2d-prometheus" not in live_source or "id: phase2d-prometheus" not in legacy_source:
            raise RuntimeError("SUT binding fixture IDs differ or are missing")
        if "https://prometheus-sit.example.invalid" not in live_source:
            raise RuntimeError("Expected inert live SUT endpoint is missing")
        if "https://prometheus-legacy-sit.example.invalid" not in legacy_source:
            raise RuntimeError("Expected inert legacy SUT endpoint is missing")
        result = validate(binding_live / "packages" / "payments", binding_live / "global-config")
        result["side"] = "binding-live"
        evidence["packageValidationRuns"].append(result)
        result = validate(binding_legacy / "packages" / "payments", binding_legacy / "global-config")
        result["side"] = "binding-legacy"
        evidence["packageValidationRuns"].append(result)

        payments = live_payments
        assert_target(
            payments,
            "flows/phase2d/read-fixture.yaml",
            b"phase2d.payments.read",
        )
        assert_target(
            payments,
            "templates/phase2d/template.yaml",
            b"PHASE2D_PAYMENTS",
        )
        mode_script = payments / "tools/phase2d-mode-only.sh"
        mode = mode_script.stat().st_mode & 0o777
        if mode != 0o755:
            raise RuntimeError(f"Expected executable mode 0755, got {mode:04o}")
        evidence["selectedTargets"] = {
            "flow": "phase2d.payments.read",
            "template": "PHASE2D_PAYMENTS",
            "templateDebugSidecar": "templates/phase2d/debug.yaml",
            "fileExpression": "templates/phase2d/request.txt",
            "manifestSha256Live": sha256(manifest_live),
            "manifestSha256Legacy": sha256(manifest_legacy),
            "globalConfigSha256Live": sha256(config_live),
            "globalConfigSha256Legacy": sha256(config_legacy),
            "templateSha256Live": sha256(live_payments / "templates/phase2d/template.yaml"),
            "templateSha256Legacy": sha256(legacy_payments / "templates/phase2d/template.yaml"),
            "fileExpressionSha256Live": sha256(live_payments / "templates/phase2d/request.txt"),
            "fileExpressionSha256Legacy": sha256(legacy_payments / "templates/phase2d/request.txt"),
            "debugSidecarSha256Live": sha256(live_payments / "templates/phase2d/debug.yaml"),
            "debugSidecarSha256Legacy": sha256(legacy_payments / "templates/phase2d/debug.yaml"),
            "modeOnlyScriptMode": f"{mode:04o}",
            "modeOnlyScriptExecuted": False,
        }
        evidence["sameIdSutBinding"] = {
            "id": "phase2d-prometheus",
            "liveUrl": "https://prometheus-sit.example.invalid",
            "legacyUrl": "https://prometheus-legacy-sit.example.invalid",
            "liveDescriptorSha256": sha256(binding_source_live),
            "legacyDescriptorSha256": sha256(binding_source_legacy),
            "bothEndpointsAreExampleInvalid": True,
            "endpointRequestCount": None,
            "endpointRequestCountMeasured": False,
            "endpointRequestCountBasis": "By construction: VALIDATE parses inert descriptors; the prep script performs no SUT transport call. This count is not instrumented.",
        }
    evidence["packageValidationRunCount"] = len(evidence["packageValidationRuns"])
    print(json.dumps(evidence, indent=2, sort_keys=True))


if __name__ == "__main__":
    main()
