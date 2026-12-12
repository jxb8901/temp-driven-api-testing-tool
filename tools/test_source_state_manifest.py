#!/usr/bin/env python3
"""Offline fixture checks for source-state manifest change detection."""

import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from source_state_manifest import build_manifest, diff_manifests


class SourceStateManifestTest(unittest.TestCase):
    def test_cli_preserves_sources_and_existing_evidence(self):
        with tempfile.TemporaryDirectory(prefix="att-manifest-cli-") as temporary:
            base = Path(temporary)
            package = base / "package[1]"
            package.mkdir()
            (base / "config").mkdir()
            revisions = base / ".package[1].att-source-revisions-id"
            revisions.mkdir()
            pointer = revisions / "active"
            pointer.write_text("original", encoding="utf-8")
            alias = base / "alias"
            alias.symlink_to(package, target_is_directory=True)
            script = Path(__file__).with_name("source_state_manifest.py")
            command = [sys.executable, "-B", script, "--package-root", package,
                       "--registered-config-root", base / "config", "--data-dir", base / "data",
                       "--managed-source-root", base / "managed", "--managed-staging-root", base / "stage",
                       "--managed-metadata-root", base / "metadata", "--output"]
            evidence = base / "before.json"
            subprocess.run(command + [evidence], check=True, capture_output=True)
            original = evidence.read_bytes()
            for option in ("--package-root", "--registered-config-root", "--data-dir",
                           "--managed-source-root", "--managed-staging-root", "--managed-metadata-root"):
                linked = command.copy()
                linked[linked.index(option) + 1] = alias
                result = subprocess.run(linked + [base / "invalid.json"], capture_output=True)
                self.assertEqual(2, result.returncode)
                self.assertIn(b"symbolic link", result.stderr)
                self.assertFalse((base / "invalid.json").exists())
            with self.assertRaisesRegex(ValueError, "symbolic link"):
                build_manifest({"source_transactions": [alias]})
            stores = json.loads(original)["categories"]["source_revision_store"]
            self.assertEqual([str(revisions)], [store["root"] for store in stores])
            for output in (evidence, revisions / "new", alias / "new", pointer):
                result = subprocess.run(command + [output], capture_output=True)
                self.assertEqual(2, result.returncode, result.stderr)
                self.assertIn(b"--output must", result.stderr)
            self.assertEqual(original, evidence.read_bytes())
            self.assertEqual("original", pointer.read_text(encoding="utf-8"))
            self.assertFalse((package / "new").exists())
            self.assertFalse((revisions / "new").exists())

    def test_mode_only_change_is_detected(self):
        with tempfile.TemporaryDirectory(prefix="att-source-manifest-") as temporary:
            root = Path(temporary) / "package"
            root.mkdir()
            script = root / "run.sh"
            script.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
            script.chmod(0o644)
            before = build_manifest({"package": [root]})

            script.chmod(0o755)
            after = build_manifest({"package": [root]})
            changes = diff_manifests(before, after)

            self.assertEqual(["changed"], [change["change"] for change in changes])
            self.assertEqual("run.sh", changes[0]["path"])

    def test_new_source_transaction_journal_is_detected(self):
        with tempfile.TemporaryDirectory(prefix="att-source-manifest-") as temporary:
            data = Path(temporary) / "data"
            data.mkdir()
            transactions = data / "source-transactions"
            before = build_manifest({"source_transactions": [transactions]})

            transactions.mkdir()
            (transactions / "txn-001.json").write_text("{}\n", encoding="utf-8")
            after = build_manifest({"source_transactions": [transactions]})
            changes = diff_manifests(before, after)

            journal_change = next(change for change in changes if change["path"] == "txn-001.json")
            self.assertEqual("added", journal_change["change"])

    @unittest.skipUnless(hasattr(os, "symlink"), "symlinks are not supported")
    def test_symlink_target_is_recorded_without_following(self):
        with tempfile.TemporaryDirectory(prefix="att-source-manifest-") as temporary:
            root = Path(temporary) / "package"
            root.mkdir()
            outside = Path(temporary) / "outside.txt"
            outside.write_text("outside", encoding="utf-8")
            link = root / "linked.txt"
            link.symlink_to(outside)

            manifest = build_manifest({"package": [root]})
            entries = manifest["categories"]["package"][0]["entries"]
            entry = next(item for item in entries if item["path"] == "linked.txt")

            self.assertEqual("symlink", entry["kind"])
            self.assertEqual(os.fspath(outside), entry["target"])
            self.assertNotIn("sha256", entry)


if __name__ == "__main__":
    unittest.main(verbosity=2)
