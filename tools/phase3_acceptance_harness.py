"""Offline-only synthetic source-handoff fixture for Phase 3 acceptance.

This deliberately does not import or invoke ATT production code. A passing
fixture check is not evidence that a Server, Job store, queue, or Worker is
integrated; the case matrix keeps those checks explicitly pending. The enqueue
fixture is single-caller only and does not synchronize concurrent callers.
An on-disk ATTEMPTING state means the outcome is unknown; this helper reports
UNKNOWN and never retries it.
"""

import hashlib
import json
import os
from dataclasses import dataclass
from pathlib import Path
import shutil
import stat
import tempfile


PENDING_INTEGRATION = "PENDING_INTEGRATION"
CASE_MATRIX = (
    ("run", "New local RUN", ("#473", "#450", "#451")),
    ("debug", "New local DEBUG", ("#473", "#450", "#451")),
    ("load", "New local LOAD", ("#473", "#450", "#451")),
    ("quick_load", "Quick LOAD", ("#473", "#450", "#451")),
    ("scheduled_occurrence", "Scheduled Run Now and occurrence", ("#473", "#450", "#451", "#452")),
    ("replay", "Strict Replay and explicitly latest rerun", ("#473", "#450", "#451", "#452")),
)


class HandoffContractError(RuntimeError):
    """A synthetic handoff must fail closed when its owner or source is invalid."""


class SyntheticEnqueueRejected(RuntimeError):
    """A deterministic fixture-only executor rejection."""


@dataclass(frozen=True)
class SyntheticWorkerInput:
    """Immutable harness-local value; not an ATT request or production interface."""

    job_id: str
    root: Path
    digest: str


def integration_matrix():
    """Return the machine-readable status without implying product integration."""
    return {
        "schemaVersion": "att-phase3e-synthetic-matrix/v1",
        "scope": "SYNTHETIC_FIXTURE_ONLY",
        "syntheticEnqueueScope": "SINGLE_CALLER_ONLY",
        "ambiguousEnqueueOutcome": "UNKNOWN_NO_RETRY",
        "fixtureDigestScope": "ILLUSTRATIVE_ONLY_NOT_EQUIVALENT_TO_449_CANONICAL",
        "integrationStatus": PENDING_INTEGRATION,
        "cases": [
            {"id": case_id, "workflow": workflow, "integrationStatus": PENDING_INTEGRATION,
             "pendingOn": list(owners)}
            for case_id, workflow, owners in CASE_MATRIX
        ],
    }


def logical_fixture_digest(root):
    """Hash a small illustrative subset; this is not the #449 canonical digest.

    This helper records paths, bytes, and one executable-bit boolean per file,
    while skipping directory and special-entry metadata. It does not implement
    #449's canonical modes, namespace, or source-authority contract.
    """
    root = Path(root)
    if root.is_symlink() or not root.is_dir():
        raise HandoffContractError("synthetic source root is unavailable")
    root = root.resolve(strict=True)
    entries = []
    for path in sorted(root.rglob("*"), key=lambda item: item.relative_to(root).as_posix()):
        if path.is_symlink():
            raise HandoffContractError("synthetic source contains a link")
        if not path.is_file():
            continue
        relative = path.relative_to(root).as_posix()
        data = path.read_bytes()
        executable = bool(stat.S_IMODE(path.stat().st_mode) & 0o111)
        entries.append({"path": relative, "bytes": len(data), "sha256": hashlib.sha256(data).hexdigest(),
                        "executable": executable})
    encoded = json.dumps(entries, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return hashlib.sha256(encoded).hexdigest()


def _make_synthetic_source(live_root, case_id):
    package = Path(live_root) / "Package"
    config = Path(live_root) / "Config"
    (package / "testdata").mkdir(parents=True)
    (package / "scripts").mkdir()
    (config / "helpers").mkdir(parents=True)
    (package / "package.yaml").write_text(
        "schemaVersion: synthetic-package/v1\ncase: " + case_id + "\n", encoding="utf-8")
    (package / "testdata" / "input.csv").write_text("case,revision\n" + case_id + ",1\n", encoding="utf-8")
    script = package / "scripts" / "entry.sh"
    script.write_text("#!/bin/sh\n# inert acceptance fixture\nexit 0\n", encoding="utf-8")
    script.chmod(0o755)
    (config / "config.yaml").write_text(
        "schemaVersion: synthetic-config/v1\nenvironment: TEST\n", encoding="utf-8")
    (config / "helpers" / "mapping.yaml").write_text("name: synthetic-only\n", encoding="utf-8")


def _capture_fixture(live_root, snapshot_root):
    """Create one fixture tree and verify its bytes and executable metadata."""
    expected = logical_fixture_digest(live_root)
    snapshot_root = Path(snapshot_root)
    snapshot_root.parent.mkdir(parents=True, exist_ok=True)
    shutil.copytree(live_root, snapshot_root, copy_function=shutil.copy2)
    actual = logical_fixture_digest(snapshot_root)
    if actual != expected:
        raise HandoffContractError("synthetic captured tree did not verify")
    return actual


def _fsync_directory(path):
    descriptor = os.open(str(path), os.O_RDONLY)
    try:
        os.fsync(descriptor)
    finally:
        os.close(descriptor)


def _write_synthetic_record(path, record):
    """Durably replace one local fixture record; this is not a product store."""
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    descriptor, temporary_name = tempfile.mkstemp(prefix=".record-", dir=str(path.parent))
    try:
        with os.fdopen(descriptor, "w", encoding="utf-8") as stream:
            json.dump(record, stream, sort_keys=True, separators=(",", ":"))
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary_name, path)
        _fsync_directory(path.parent)
    finally:
        if os.path.exists(temporary_name):
            os.unlink(temporary_name)
    return path


def _persist_synthetic_owner(managed_root, job_id, snapshot_root, digest):
    """Persist a fixture owner receipt before the harness exposes queue state."""
    if job_id not in {case[0] for case in CASE_MATRIX}:
        raise HandoffContractError("synthetic owner identifier is invalid")
    managed_root = Path(managed_root).resolve(strict=True)
    snapshot_root = Path(snapshot_root).resolve(strict=True)
    try:
        relative_root = snapshot_root.relative_to(managed_root).as_posix()
    except ValueError as error:
        raise HandoffContractError("synthetic owned root is outside managed storage") from error
    owner_dir = managed_root / "owners"
    owner_dir.mkdir(parents=True, exist_ok=True)
    target = owner_dir / (job_id + ".json")
    receipt = {"jobId": job_id, "root": relative_root, "logicalDigest": digest}
    payload = json.dumps(receipt, sort_keys=True, separators=(",", ":")).encode("utf-8")
    descriptor, temporary_name = tempfile.mkstemp(prefix=".owner-", dir=str(owner_dir))
    try:
        with os.fdopen(descriptor, "wb") as stream:
            stream.write(payload)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary_name, target)
        _fsync_directory(owner_dir)
    finally:
        if os.path.exists(temporary_name):
            os.unlink(temporary_name)
    return target


def _persist_synthetic_job_record(managed_root, job_id, digest):
    """Write a fixture QUEUED row only after resolving its durable owner."""
    owner = _queue_after_owner(managed_root, job_id)
    if owner.digest != digest:
        raise HandoffContractError("synthetic Job does not match its owned source")
    record = {"jobId": job_id, "owner": job_id, "sourceDigest": digest,
              "status": "QUEUED", "enqueueState": "NOT_ATTEMPTED", "enqueueAttempts": 0}
    return _write_synthetic_record(Path(managed_root) / "jobs" / (job_id + ".json"), record)


def _enqueue_synthetic_once(job_record_path, enqueue):
    """Exercise a single-caller fixture enqueue; never retry an unknown outcome.

    ATTEMPTING can mean the previous enqueue succeeded but its acknowledgement
    was lost. The caller receives UNKNOWN while the durable fixture record stays
    ATTEMPTING; no recovery or concurrent-caller guarantee is modeled here.
    """
    path = Path(job_record_path)
    record = json.loads(path.read_text(encoding="utf-8"))
    enqueue_state = record.get("enqueueState")
    if enqueue_state in {"ATTEMPTING", "UNKNOWN"}:
        return {**record, "enqueueOutcome": "UNKNOWN"}
    if record.get("status") != "QUEUED" or enqueue_state != "NOT_ATTEMPTED":
        return record
    managed_root = path.parent.parent
    owner = _queue_after_owner(managed_root, record.get("owner"))
    if owner.digest != record.get("sourceDigest"):
        raise HandoffContractError("synthetic Job does not match its owned source")
    record["enqueueAttempts"] += 1
    record["enqueueState"] = "ATTEMPTING"
    _write_synthetic_record(path, record)
    try:
        enqueue(record["jobId"])
    except SyntheticEnqueueRejected:
        record["status"] = "REJECTED"
        record["enqueueState"] = "REJECTED"
        _write_synthetic_record(path, record)
        return record
    record["status"] = "ACCEPTED"
    record["enqueueState"] = "HANDED_OFF"
    _write_synthetic_record(path, record)
    return record


def _queue_after_owner(managed_root, job_id):
    """Model the queue gate: a verified durable owner must already exist."""
    if job_id not in {case[0] for case in CASE_MATRIX}:
        raise HandoffContractError("synthetic owner identifier is invalid")
    managed_root = Path(managed_root).resolve(strict=True)
    receipt_path = managed_root / "owners" / (job_id + ".json")
    if receipt_path.is_symlink() or not receipt_path.is_file():
        raise HandoffContractError("queue is unavailable before durable ownership")
    try:
        receipt = json.loads(receipt_path.read_text(encoding="utf-8"))
        relative = Path(receipt["root"])
        if relative.is_absolute() or ".." in relative.parts or receipt["jobId"] != job_id:
            raise HandoffContractError("synthetic owner receipt is invalid")
        digest = receipt["logicalDigest"]
    except (KeyError, OSError, ValueError, TypeError) as error:
        raise HandoffContractError("synthetic owner receipt is invalid") from error
    candidate = managed_root / relative
    if candidate.is_symlink():
        raise HandoffContractError("synthetic owner receipt is invalid")
    try:
        root = candidate.resolve(strict=True)
    except OSError as error:
        raise HandoffContractError("synthetic owned source is unavailable") from error
    try:
        root.relative_to(managed_root)
    except ValueError as error:
        raise HandoffContractError("synthetic owner receipt is invalid") from error
    if not root.is_dir() or logical_fixture_digest(root) != digest:
        raise HandoffContractError("synthetic owned source failed verification before queue")
    return SyntheticWorkerInput(job_id, root, digest)


def _worker_open_verified_root(worker_input):
    """Model exact-root consumption and fail closed; it has no live-root fallback."""
    root = worker_input.root.resolve(strict=True)
    if not root.is_dir() or logical_fixture_digest(root) != worker_input.digest:
        raise HandoffContractError("synthetic Worker root failed verification")
    return root


def run_synthetic_case(case_id, workspace):
    if case_id not in {case[0] for case in CASE_MATRIX}:
        raise ValueError("unknown Phase 3 synthetic case")
    workspace = Path(workspace)
    live_root = workspace / "live" / case_id
    managed_root = workspace / "managed" / case_id
    snapshot_root = managed_root / "snapshots" / "source"
    managed_root.mkdir(parents=True)
    _make_synthetic_source(live_root, case_id)
    initial_input = (live_root / "Package" / "testdata" / "input.csv").read_text(encoding="utf-8")
    digest = _capture_fixture(live_root, snapshot_root)
    _persist_synthetic_owner(managed_root, case_id, snapshot_root, digest)
    worker_input = _queue_after_owner(managed_root, case_id)
    worker_root = _worker_open_verified_root(worker_input)

    (live_root / "Package" / "testdata" / "input.csv").write_text(
        "case,revision\n" + case_id + ",2\n", encoding="utf-8")
    handed_off_input = (worker_root / "Package" / "testdata" / "input.csv").read_text(encoding="utf-8")
    if worker_root != snapshot_root.resolve(strict=True) or handed_off_input != initial_input:
        raise HandoffContractError("synthetic Worker did not retain the exact captured root")
    _worker_open_verified_root(worker_input)

    return {"caseId": case_id, "syntheticHandoffStatus": "PASS",
            "integrationStatus": PENDING_INTEGRATION}


def run_matrix(workspace):
    workspace = Path(workspace)
    workspace.mkdir(parents=True, exist_ok=True)
    results = []
    for case_id, _, _ in CASE_MATRIX:
        case_workspace = workspace / case_id
        case_workspace.mkdir()
        results.append(run_synthetic_case(case_id, case_workspace))
    report = integration_matrix()
    report["syntheticHandoffStatus"] = "PASS"
    report["results"] = results
    return report


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="att-phase3e-synthetic-") as temporary:
        print(json.dumps(run_matrix(temporary), indent=2, sort_keys=True))
