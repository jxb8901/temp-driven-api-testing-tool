"""Offline checks for the Phase 3 synthetic owner-to-Worker handoff fixture."""

import json
import os
import shutil
import tempfile
from dataclasses import FrozenInstanceError
import unittest
from pathlib import Path

import phase3_acceptance_harness as harness


class LostCommitAcknowledgement(Exception):
    """Synthetic fault raised after the fixture's durable row has been recorded."""


class Phase3SyntheticHandoffHarnessTest(unittest.TestCase):
    def test_six_planned_workflows_are_pending_integration(self):
        matrix = harness.integration_matrix()
        self.assertEqual("SYNTHETIC_FIXTURE_ONLY", matrix["scope"])
        self.assertEqual("SINGLE_CALLER_ONLY", matrix["syntheticEnqueueScope"])
        self.assertEqual("UNKNOWN_NO_RETRY", matrix["ambiguousEnqueueOutcome"])
        self.assertEqual("ILLUSTRATIVE_ONLY_NOT_EQUIVALENT_TO_449_CANONICAL", matrix["fixtureDigestScope"])
        self.assertEqual(harness.PENDING_INTEGRATION, matrix["integrationStatus"])
        self.assertEqual(
            ["run", "debug", "load", "quick_load", "scheduled_occurrence", "replay"],
            [case["id"] for case in matrix["cases"]])
        self.assertTrue(all(case["integrationStatus"] == harness.PENDING_INTEGRATION
                            for case in matrix["cases"]))

    def test_each_planned_workflow_uses_the_same_synthetic_handoff(self):
        with tempfile.TemporaryDirectory(prefix="att-phase3e-matrix-") as temporary:
            report = harness.run_matrix(Path(temporary) / "cases")
        self.assertEqual("PASS", report["syntheticHandoffStatus"])
        self.assertEqual(harness.PENDING_INTEGRATION, report["integrationStatus"])
        self.assertEqual(6, len(report["results"]))
        for result in report["results"]:
            with self.subTest(case=result["caseId"]):
                self.assertEqual("PASS", result["syntheticHandoffStatus"])
                self.assertEqual(harness.PENDING_INTEGRATION, result["integrationStatus"])

    def test_queue_refuses_to_expose_a_job_before_owner_receipt(self):
        with tempfile.TemporaryDirectory(prefix="att-phase3e-owner-order-") as temporary:
            workspace = Path(temporary)
            live = workspace / "live"
            managed = workspace / "managed"
            managed.mkdir()
            harness._make_synthetic_source(live, "run")
            snapshot = managed / "snapshots" / "source"
            digest = harness._capture_fixture(live, snapshot)
            with self.assertRaisesRegex(harness.HandoffContractError, "before durable ownership"):
                harness._queue_after_owner(managed, "run")
            receipt = harness._persist_synthetic_owner(managed, "run", snapshot, digest)
            self.assertTrue(receipt.is_file())
            queued = harness._queue_after_owner(managed, "run")
            self.assertEqual(snapshot.resolve(), harness._worker_open_verified_root(queued))
            with self.assertRaises(FrozenInstanceError):
                queued.root = live

    def test_worker_fails_closed_when_verified_root_changes(self):
        with tempfile.TemporaryDirectory(prefix="att-phase3e-root-integrity-") as temporary:
            workspace = Path(temporary)
            live = workspace / "live"
            managed = workspace / "managed"
            managed.mkdir()
            harness._make_synthetic_source(live, "debug")
            snapshot = managed / "snapshots" / "source"
            digest = harness._capture_fixture(live, snapshot)
            harness._persist_synthetic_owner(managed, "debug", snapshot, digest)
            queued = harness._queue_after_owner(managed, "debug")
            (snapshot / "Config" / "config.yaml").write_text(
                "schemaVersion: synthetic-config/v1\nenvironment: CHANGED\n", encoding="utf-8")
            with self.assertRaisesRegex(harness.HandoffContractError, "Worker root failed verification"):
                harness._worker_open_verified_root(queued)

    def test_fixture_identity_includes_executable_mode(self):
        with tempfile.TemporaryDirectory(prefix="att-phase3e-mode-") as temporary:
            source = Path(temporary) / "source"
            harness._make_synthetic_source(source, "load")
            script = source / "Package" / "scripts" / "entry.sh"
            executable_digest = harness.logical_fixture_digest(source)
            script.chmod(0o644)
            non_executable_digest = harness.logical_fixture_digest(source)
        self.assertNotEqual(executable_digest, non_executable_digest)

    def test_owner_receipt_cannot_name_a_root_outside_managed_storage(self):
        with tempfile.TemporaryDirectory(prefix="att-phase3e-scope-") as temporary:
            workspace = Path(temporary)
            managed = workspace / "managed"
            outside = workspace / "outside"
            managed.mkdir()
            outside.mkdir()
            digest = harness.logical_fixture_digest(outside)
            with self.assertRaisesRegex(harness.HandoffContractError, "outside managed storage"):
                harness._persist_synthetic_owner(managed, "run", outside, digest)

    def test_ambiguous_commit_recovery_uses_owned_root_after_live_source_changes(self):
        with tempfile.TemporaryDirectory(prefix="att-phase3e-ambiguous-commit-") as temporary:
            workspace = Path(temporary)
            live = workspace / "live"
            managed = workspace / "managed"
            managed.mkdir()
            harness._make_synthetic_source(live, "run")
            live_input = live / "Package" / "testdata" / "input.csv"
            snapshot = managed / "snapshots" / "source"
            digest = harness._capture_fixture(live, snapshot)
            receipt = harness._persist_synthetic_owner(managed, "run", snapshot, digest)
            accepted_row = workspace / "accepted-job.json"

            # Simulate a database commit whose acknowledgement is lost after the row is durable.
            with self.assertRaises(LostCommitAcknowledgement):
                with accepted_row.open("w", encoding="utf-8") as stream:
                    json.dump({"jobId": "run", "owner": "run", "sourceDigest": digest}, stream, sort_keys=True)
                    stream.flush()
                    os.fsync(stream.fileno())
                harness._fsync_directory(workspace)
                raise LostCommitAcknowledgement()

            live_input.write_text("case,revision\nrun,2\n", encoding="utf-8")
            durable_record = json.loads(accepted_row.read_text(encoding="utf-8"))
            self.assertTrue(receipt.is_file(), "An uncertain commit must not release its durable source owner.")
            recovered = harness._queue_after_owner(managed, durable_record["owner"])
            self.assertEqual(durable_record["jobId"], recovered.job_id)
            self.assertEqual(durable_record["sourceDigest"], recovered.digest)
            recovered_root = harness._worker_open_verified_root(recovered)
            self.assertEqual(snapshot.resolve(), recovered_root)
            self.assertEqual("case,revision\nrun,1\n",
                             (recovered_root / "Package" / "testdata" / "input.csv").read_text(encoding="utf-8"))
            self.assertEqual("case,revision\nrun,2\n", live_input.read_text(encoding="utf-8"))

    def test_rejected_enqueue_after_owned_job_is_not_retried_after_restart(self):
        with tempfile.TemporaryDirectory(prefix="att-phase3e-rejected-enqueue-") as temporary:
            workspace = Path(temporary)
            live = workspace / "live"
            managed = workspace / "managed"
            managed.mkdir()
            harness._make_synthetic_source(live, "run")
            snapshot = managed / "snapshots" / "source"
            digest = harness._capture_fixture(live, snapshot)
            receipt = harness._persist_synthetic_owner(managed, "run", snapshot, digest)
            job_record = harness._persist_synthetic_job_record(managed, "run", digest)
            self.assertTrue(receipt.is_file(), "The owner must be durable before enqueue is attempted.")

            calls = []

            def rejecting_executor(job_id):
                calls.append(job_id)
                raise harness.SyntheticEnqueueRejected("fixture rejection")

            failed = harness._enqueue_synthetic_once(job_record, rejecting_executor)
            self.assertEqual("REJECTED", failed["status"])
            self.assertEqual("REJECTED", failed["enqueueState"])
            self.assertEqual(1, failed["enqueueAttempts"])

            # A restarted process reloads the durable terminal outcome, not memory state.
            reopened = json.loads(job_record.read_text(encoding="utf-8"))
            recovered = harness._enqueue_synthetic_once(job_record, rejecting_executor)
            self.assertEqual(reopened, recovered)
            self.assertEqual(["run"], calls, "Recovery must not issue a duplicate queue handoff.")

    def test_attempting_enqueue_outcome_is_unknown_and_never_retried(self):
        with tempfile.TemporaryDirectory(prefix="att-phase3e-unknown-enqueue-") as temporary:
            workspace = Path(temporary)
            live = workspace / "live"
            managed = workspace / "managed"
            managed.mkdir()
            harness._make_synthetic_source(live, "run")
            snapshot = managed / "snapshots" / "source"
            digest = harness._capture_fixture(live, snapshot)
            harness._persist_synthetic_owner(managed, "run", snapshot, digest)
            job_record = harness._persist_synthetic_job_record(managed, "run", digest)

            attempted = json.loads(job_record.read_text(encoding="utf-8"))
            attempted["enqueueState"] = "ATTEMPTING"
            attempted["enqueueAttempts"] = 1
            harness._write_synthetic_record(job_record, attempted)
            calls = []

            first = harness._enqueue_synthetic_once(job_record, calls.append)
            second = harness._enqueue_synthetic_once(job_record, calls.append)

            self.assertEqual("UNKNOWN", first["enqueueOutcome"])
            self.assertEqual("UNKNOWN", second["enqueueOutcome"])
            self.assertEqual("ATTEMPTING", second["enqueueState"])
            self.assertEqual(1, second["enqueueAttempts"])
            self.assertEqual([], calls, "An ambiguous attempt must not be submitted again.")
            persisted = json.loads(job_record.read_text(encoding="utf-8"))
            self.assertEqual("ATTEMPTING", persisted["enqueueState"],
                             "Unknown is not silently reconciled into accepted or rejected.")
            self.assertNotIn("enqueueOutcome", persisted)

    def test_restart_fails_closed_when_owned_root_is_missing_even_if_live_source_exists(self):
        with tempfile.TemporaryDirectory(prefix="att-phase3e-missing-root-") as temporary:
            workspace = Path(temporary)
            live = workspace / "live"
            managed = workspace / "managed"
            managed.mkdir()
            harness._make_synthetic_source(live, "debug")
            live_input = live / "Package" / "testdata" / "input.csv"
            snapshot = managed / "snapshots" / "source"
            digest = harness._capture_fixture(live, snapshot)
            harness._persist_synthetic_owner(managed, "debug", snapshot, digest)
            job_record = harness._persist_synthetic_job_record(managed, "debug", digest)

            # Simulate a newer mutable source and restart with the owner's tree gone.
            live_input.write_text("case,revision\ndebug,2\n", encoding="utf-8")
            shutil.rmtree(snapshot)
            reopened = json.loads(job_record.read_text(encoding="utf-8"))
            self.assertEqual("QUEUED", reopened["status"])
            with self.assertRaisesRegex(harness.HandoffContractError, "owned source is unavailable"):
                harness._queue_after_owner(managed, reopened["owner"])
            self.assertEqual("case,revision\ndebug,2\n", live_input.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
