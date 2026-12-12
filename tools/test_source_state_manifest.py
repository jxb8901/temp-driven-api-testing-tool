#!/usr/bin/env python3
"""Offline fixture checks for source-state manifest change detection."""

import os
import tempfile
import unittest
from pathlib import Path

from source_state_manifest import build_manifest, diff_manifests


class SourceStateManifestTest(unittest.TestCase):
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
