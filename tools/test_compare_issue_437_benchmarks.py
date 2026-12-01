import copy
import importlib.util
import json
import pathlib
import unittest


TOOLS = pathlib.Path(__file__).parent
SCRIPT = TOOLS / "compare_issue_437_benchmarks.py"
FIXTURES = TOOLS / "fixtures" / "issue-437"
SPEC = importlib.util.spec_from_file_location("issue_437_benchmarks", SCRIPT)
benchmark = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(benchmark)


def read_fixture(name):
    with (FIXTURES / name).open("r", encoding="utf-8") as stream:
        return json.load(stream)


class Issue437BenchmarkComparisonTest(unittest.TestCase):
    def setUp(self):
        self.baseline = read_fixture("baseline.synthetic.json")
        self.candidate = read_fixture("candidate.synthetic.json")

    def test_compares_complete_evidence_and_preserves_different_runtime_hashes(self):
        report = benchmark.compare_reports(self.baseline, self.candidate)

        self.assertEqual("REVIEW_REQUIRED", report["release_gate_decision"])
        self.assertTrue(report["metadata_match"]["environment"])
        self.assertTrue(report["metadata_match"]["workload"])
        self.assertEqual(
            "4.6.1", report["matched_metadata"]["environment"]["local_runtime_version"]
        )
        self.assertNotEqual(
            report["runs"]["baseline"]["local_runtime_sha256"],
            report["runs"]["candidate"]["local_runtime_sha256"],
        )
        self.assertAlmostEqual(
            130.0, report["operations"]["config_impact"]["latency_ms"]["p50"]["baseline"]
        )
        self.assertAlmostEqual(
            140.0, report["operations"]["config_impact"]["latency_ms"]["p50"]["candidate"]
        )
        self.assertAlmostEqual(
            3 / 300,
            report["operations"]["config_impact"]["successful_throughput_per_second"]["baseline"],
        )
        self.assertAlmostEqual(
            25.0, report["operations"]["config_impact"]["error_rate_percent"]["baseline"]
        )
        self.assertEqual(4, report["resources"]["rss_mib"]["sample_count"]["baseline"])
        self.assertEqual(0, report["cancellation"]["timed_out"]["candidate"])
        self.assertEqual(0, report["temporary_directories"]["remaining"]["candidate"])

    def test_rejects_environment_or_workload_mismatch(self):
        for section, field, value, expected in (
            ("environment", "tomcat_version", "10.1.0", "environment.tomcat_version"),
            ("environment", "local_runtime_version", "4.6.2", "environment.local_runtime_version"),
            ("workload", "measurement_seconds", 301, "workload.measurement_seconds"),
            ("resource_sampling", "interval_ms", 2000, "resource_sampling.interval_ms"),
        ):
            candidate = copy.deepcopy(self.candidate)
            candidate[section][field] = value
            with self.subTest(path=expected):
                with self.assertRaisesRegex(benchmark.EvidenceError, expected):
                    benchmark.compare_reports(self.baseline, candidate)

    def test_rejects_missing_data_inconsistent_counts_and_wrong_commit(self):
        missing = copy.deepcopy(self.candidate)
        del missing["resources"]["rss_mib"]
        with self.assertRaisesRegex(benchmark.EvidenceError, "resources.rss_mib"):
            benchmark.compare_reports(self.baseline, missing)

        inconsistent = copy.deepcopy(self.candidate)
        inconsistent["operations"]["inspection"]["successful"] = 3
        with self.assertRaisesRegex(benchmark.EvidenceError, "outcome counts"):
            benchmark.compare_reports(self.baseline, inconsistent)

        wrong_commit = copy.deepcopy(self.baseline)
        wrong_commit["software"]["commit_sha"] = "0" * 40
        with self.assertRaisesRegex(benchmark.EvidenceError, "commit_sha"):
            benchmark.compare_reports(wrong_commit, self.candidate)

    def test_reports_cleanup_leaks_and_rejects_incomplete_cleanup_counts(self):
        leaking = copy.deepcopy(self.candidate)
        leaking["temporary_directories"].update({"removed": 1, "remaining": 1})
        report = benchmark.compare_reports(self.baseline, leaking)
        self.assertEqual(1, report["temporary_directories"]["remaining"]["candidate"])

        incomplete = copy.deepcopy(self.candidate)
        incomplete["temporary_directories"].update({"removed": 1, "remaining": 0})
        with self.assertRaisesRegex(benchmark.EvidenceError, "created = removed"):
            benchmark.compare_reports(self.baseline, incomplete)


if __name__ == "__main__":
    unittest.main()
