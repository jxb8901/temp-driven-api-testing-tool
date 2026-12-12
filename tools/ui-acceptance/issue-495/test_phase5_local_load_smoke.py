import importlib.util
import tempfile
import unittest
from pathlib import Path
from unittest import mock


MODULE_PATH = Path(__file__).with_name("phase5_local_load_smoke.py")
SPEC = importlib.util.spec_from_file_location("phase5_local_load_smoke", MODULE_PATH)
smoke = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(smoke)


class Phase5LoadSmokeTest(unittest.TestCase):
    def test_benchmark_command_is_fixed_short_loopback_workload(self):
        with tempfile.TemporaryDirectory(prefix="phase5-runtime-") as temporary:
            command = smoke.benchmark_command(Path(temporary), "a" * 40, Path(temporary) / "report.json")
        self.assertEqual("1", command[command.index("--rates") + 1])
        self.assertEqual("1s", command[command.index("--duration") + 1])
        self.assertEqual("0s", command[command.index("--load-warmup") + 1])
        self.assertEqual("2", command[command.index("--runs") + 1])
        self.assertEqual("20", command[command.index("--case-count") + 1])
        self.assertNotIn("--url", command)

    def test_runtime_distribution_requires_launcher_att_jar_and_schemas(self):
        with tempfile.TemporaryDirectory(prefix="phase5-runtime-") as temporary:
            root = Path(temporary)
            self.assertRaises(smoke.PreflightError, smoke.checked_runtime_root, root)
            (root / "att.sh").write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
            (root / "lib").mkdir()
            (root / "lib/att-local.jar").write_bytes(b"synthetic test file")
            (root / "schemas").mkdir()
            self.assertEqual(root.resolve(), smoke.checked_runtime_root(root))

    def test_output_must_be_new_and_outside_repository(self):
        with tempfile.TemporaryDirectory(prefix="phase5-output-") as temporary:
            existing = Path(temporary) / "existing"
            existing.mkdir()
            self.assertRaises(smoke.PreflightError, smoke.checked_output, existing)
        checkout_path = smoke.ROOT / "target" / "must-not-be-created"
        self.assertRaises(smoke.PreflightError, smoke.checked_output, checkout_path)
        self.assertFalse(checkout_path.exists())

    def test_resource_preflight_fails_when_evidence_filesystems_are_under_floor(self):
        with tempfile.TemporaryDirectory(prefix="phase5-preflight-") as temporary:
            output_parent = Path(temporary)
            with mock.patch.object(smoke.shutil, "disk_usage") as usage:
                usage.return_value = type("Disk", (), {"free": 0})()
                self.assertRaises(smoke.PreflightError,
                                  smoke.resource_preflight,
                                  output_parent, 1, 0)

    def test_macos_available_memory_uses_reclaimable_vm_stat_pages(self):
        output = (
            "Mach Virtual Memory Statistics: (page size of 16384 bytes)\n"
            "Pages free: 10.\nPages inactive: 20.\nPages speculative: 3.\n"
        )
        completed = type("Completed", (), {"stdout": output})()
        with mock.patch.object(smoke.platform, "system", return_value="Darwin"), \
             mock.patch.object(smoke.subprocess, "run", return_value=completed):
            self.assertEqual(33 * 16384, smoke.available_memory_bytes())


if __name__ == "__main__":
    unittest.main()
