import importlib.util
import json
import os
import stat
import tempfile
import unittest
from pathlib import Path


MODULE_PATH = Path(__file__).with_name("prepare_synthetic_fixture.py")
SPEC = importlib.util.spec_from_file_location("phase5a_fixture", MODULE_PATH)
fixture = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(fixture)


class SyntheticMigrationFixtureTest(unittest.TestCase):
    def test_manifest_records_divergent_bytes_and_script_modes_without_faking_h2(self):
        with tempfile.TemporaryDirectory(prefix="att-phase5a-fixture-") as temporary:
            output = Path(temporary) / "scenario"
            manifest = fixture.prepare(output)

            active_script = output / "legacy-active-projection/packages/payments/tools/check.sh"
            live_script = output / "configured-live/packages/payments/tools/check.sh"
            active_template = output / "legacy-active-projection/packages/payments/templates/PAYMENT/template.yaml"
            live_template = output / "configured-live/packages/payments/templates/PAYMENT/template.yaml"

            self.assertNotEqual(active_template.read_bytes(), live_template.read_bytes())
            self.assertNotEqual(hash_file(active_template), hash_file(live_template))
            self.assertEqual(0o750, stat.S_IMODE(active_script.stat().st_mode))
            self.assertEqual(0o640, stat.S_IMODE(live_script.stat().st_mode))
            self.assertFalse((output / "application-data/db/att-server.mv.db").exists())
            self.assertFalse(manifest["databaseIncluded"])
            self.assertEqual("BLOCK_AND_RECONCILE_EXPLICITLY", manifest["decision"])
            self.assertTrue((output / ".att-phase5a-fixture.json").is_file())
            self.assertEqual(manifest["files"], fixture._inventory(output, [
                "legacy-active-projection", "configured-live"]))

    def test_existing_target_is_refused_without_overwriting_anything(self):
        with tempfile.TemporaryDirectory(prefix="att-phase5a-fixture-") as temporary:
            output = Path(temporary) / "existing"
            output.mkdir()
            sentinel = output / "operator-data.txt"
            sentinel.write_text("leave me alone", encoding="utf-8")

            with self.assertRaisesRegex(fixture.FixtureError, "new, nonexistent"):
                fixture.validate_output(str(output))

            self.assertEqual("leave me alone", sentinel.read_text(encoding="utf-8"))
            self.assertEqual([sentinel], list(output.iterdir()))

    def test_repository_checkout_is_never_a_fixture_output_target(self):
        nested = fixture.ROOT / "target" / "phase5a-fixture-do-not-create"
        with self.assertRaisesRegex(fixture.FixtureError, "inside the repository"):
            fixture.validate_output(str(nested))
        self.assertFalse(nested.exists())


def hash_file(path):
    import hashlib
    return hashlib.sha256(path.read_bytes()).hexdigest()


if __name__ == "__main__":
    unittest.main()
