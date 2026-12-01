#!/usr/bin/env python3
"""Unit tests for tools/check_server_war_inventory.py (#435)."""
from __future__ import annotations

import io
import json
import tempfile
import unittest
import zipfile
from pathlib import Path

import check_server_war_inventory as inventory


ROOT = Path(__file__).resolve().parents[1]
EXCEPTIONS = ROOT / "tools" / "war-inventory-exceptions.json"


def _required_application_entries() -> dict[str, bytes]:
    return {
        "att/server/ApiServlet.class": b"servlet",
        "att/validation/SourceCandidateValidator.class": b"validator",
        "att/load/LoadScenarioLoader.class": b"load",
        "att/metrics/InspectionMetrics.class": b"metrics",
        "att/security/SecretProtection.class": b"security",
        "att-build.properties": b"att.version=4.6.1\n",
        "META-INF/resources/ui/index.html": b"<html></html>",
        "att-schemas/catalog.yaml": b"schemas: []\n",
    }


def _jar_bytes(entries: dict[str, bytes], duplicate_member: str | None = None) -> bytes:
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w") as archive:
        for name, payload in entries.items():
            archive.writestr(name, payload)
        if duplicate_member is not None:
            archive.writestr(duplicate_member, entries.get(duplicate_member, b"dup-a"))
            archive.writestr(duplicate_member, b"dup-b")
    return buffer.getvalue()


def _write_war(
    path: Path,
    jars: dict[str, dict[str, bytes]],
    extra_entries: dict[str, bytes] | None = None,
    duplicate_war_jar: str | None = None,
    duplicate_member_in_jar: str | None = None,
) -> None:
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as war:
        for jar_name, contents in jars.items():
            war.writestr(
                f"WEB-INF/lib/{jar_name}",
                _jar_bytes(
                    contents,
                    duplicate_member=duplicate_member_in_jar if jar_name == duplicate_war_jar else None,
                ),
            )
            if jar_name == duplicate_war_jar:
                war.writestr(f"WEB-INF/lib/{jar_name}", _jar_bytes(contents))
        for name, payload in (extra_entries or {}).items():
            war.writestr(name, payload)


class ServerWarInventoryTest(unittest.TestCase):
    def setUp(self) -> None:
        self.exceptions = inventory.load_exceptions(EXCEPTIONS)

    def test_exceptions_cover_reviewed_module_info_and_license_overlaps(self) -> None:
        self.assertTrue(inventory.matches_any("module-info.class", self.exceptions["class_patterns"]))
        self.assertTrue(
            inventory.matches_any(
                "META-INF/versions/9/module-info.class",
                self.exceptions["class_patterns"],
            )
        )
        self.assertTrue(
            inventory.matches_any("META-INF/LICENSE", self.exceptions["resource_patterns"])
        )
        self.assertTrue(
            inventory.matches_any("att-engine-4.6.1.jar", self.exceptions["forbidden_jars"])
        )

    def test_clean_war_passes_budget_and_required_application_entries(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            war = Path(tmp) / "att-server-4.6.1.war"
            _write_war(
                war,
                {
                    "att-server-4.6.1.jar": {
                        **_required_application_entries(),
                        "META-INF/services/org.apache.logging.log4j.spi.Provider": b"provider",
                        "META-INF/MANIFEST.MF": b"Manifest-Version: 1.0\n",
                    },
                    "h2-2.2.224.jar": {
                        "org/h2/Driver.class": b"h2",
                    },
                },
            )
            report = inventory.inventory_war(war, self.exceptions, max_bytes=1_000_000)
            self.assertTrue(report["ok"], report["failures"])
            self.assertEqual(report["forbiddenStandaloneAttJars"], [])
            self.assertEqual(report["duplicateClasses"], [])
            self.assertEqual(report["applicationJars"], ["att-server-4.6.1.jar"])
            self.assertGreaterEqual(report["applicationJar"]["schemaEntryCount"], 1)
            self.assertTrue(report["workerOnlyRuntimeWarContract"]["ok"])

    def test_detects_forbidden_engine_jar_and_duplicate_class(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            war = Path(tmp) / "att-server-4.6.1.war"
            shared_class = "att/load/LoadScenarioLoader.class"
            entries = _required_application_entries()
            entries[shared_class] = b"load"
            _write_war(
                war,
                {
                    "att-server-4.6.1.jar": entries,
                    "att-engine-4.6.1.jar": {
                        shared_class: b"load",
                    },
                },
            )
            report = inventory.inventory_war(war, self.exceptions, max_bytes=1_000_000)
            self.assertFalse(report["ok"])
            self.assertIn("att-engine-4.6.1.jar", report["forbiddenStandaloneAttJars"])
            self.assertTrue(
                any(item["name"] == shared_class for item in report["duplicateClasses"]),
                report["duplicateClasses"],
            )

    def test_rejects_duplicate_war_member_names(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            war = Path(tmp) / "att-server-4.6.1.war"
            _write_war(
                war,
                {"att-server-4.6.1.jar": _required_application_entries()},
                duplicate_war_jar="att-server-4.6.1.jar",
            )
            report = inventory.inventory_war(war, self.exceptions, max_bytes=1_000_000)
            self.assertFalse(report["ok"])
            self.assertIn("WEB-INF/lib/att-server-4.6.1.jar", report["duplicateWarMembers"])
            self.assertTrue(any("Duplicate WAR ZIP member" in failure for failure in report["failures"]))

    def test_rejects_duplicate_members_inside_embedded_jar(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            war = Path(tmp) / "att-server-4.6.1.war"
            with zipfile.ZipFile(war, "w", compression=zipfile.ZIP_DEFLATED) as archive:
                archive.writestr(
                    "WEB-INF/lib/att-server-4.6.1.jar",
                    _jar_bytes(
                        _required_application_entries(),
                        duplicate_member="att/server/ApiServlet.class",
                    ),
                )
            report = inventory.inventory_war(war, self.exceptions, max_bytes=1_000_000)
            self.assertFalse(report["ok"])
            self.assertTrue(report["duplicateEmbeddedMembers"])
            self.assertEqual(report["duplicateEmbeddedMembers"][0]["jar"], "att-server-4.6.1.jar")

    def test_rejects_web_inf_classes_payload(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            war = Path(tmp) / "att-server-4.6.1.war"
            _write_war(
                war,
                {"att-server-4.6.1.jar": _required_application_entries()},
                extra_entries={"WEB-INF/classes/att/server/ApiServlet.class": b"dup"},
            )
            report = inventory.inventory_war(war, self.exceptions, max_bytes=1_000_000)
            self.assertFalse(report["ok"])
            self.assertIn(
                "WEB-INF/classes/att/server/ApiServlet.class",
                report["webInfClassesEntries"],
            )
            self.assertTrue(
                any(item["name"] == "att/server/ApiServlet.class" for item in report["duplicateClasses"]),
                report["duplicateClasses"],
            )

    def test_requires_exactly_one_application_jar(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            war = Path(tmp) / "att-server-4.6.1.war"
            _write_war(
                war,
                {
                    "att-server-4.6.1.jar": _required_application_entries(),
                    "att-server-extra.jar": {"att/other/Extra.class": b"x"},
                },
            )
            report = inventory.inventory_war(war, self.exceptions, max_bytes=1_000_000)
            self.assertFalse(report["ok"])
            self.assertTrue(any("exactly one combined" in failure for failure in report["failures"]))

    def test_enforces_measured_size_budget(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            war = Path(tmp) / "att-server-4.6.1.war"
            entries = _required_application_entries()
            entries["padding.bin"] = b"x" * 4096
            _write_war(war, {"att-server-4.6.1.jar": entries})
            report = inventory.inventory_war(war, self.exceptions, max_bytes=100)
            self.assertFalse(report["ok"])
            self.assertTrue(any("budget" in failure for failure in report["failures"]))

    def test_engine_coverage_and_full_report_json(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            war = Path(tmp) / "att-server-4.6.1.war"
            engine = Path(tmp) / "att-engine-4.6.1.jar"
            tree = Path(tmp) / "tree.txt"
            local_archive = Path(tmp) / "att-4.6.1-local.tar.gz"
            server_archive = Path(tmp) / "att-4.6.1-server.tar.gz"
            report_path = Path(tmp) / "report.json"
            app_entries = {
                **_required_application_entries(),
                "META-INF/MANIFEST.MF": b"Manifest-Version: 1.0\n",
            }
            engine.write_bytes(_jar_bytes({
                "att/load/LoadScenarioLoader.class": b"load",
                "att-schemas/catalog.yaml": b"schemas: []\n",
                "att-build.properties": b"att.version=4.6.1\natt.buildTime=engine-time\n",
                "META-INF/MANIFEST.MF": b"Manifest-Version: 1.0\nCreated-By: engine\n",
            }))
            local_archive.write_bytes(b"local")
            server_archive.write_bytes(b"server")
            tree.write_text("att:att-server:war:4.6.1\n", encoding="utf-8")
            _write_war(war, {"att-server-4.6.1.jar": app_entries})
            code = inventory.main([
                str(war),
                "--report", str(report_path),
                "--max-bytes", "1000000",
                "--engine-jar", str(engine),
                "--local-archive", str(local_archive),
                "--server-archive", str(server_archive),
                "--dependency-tree", str(tree),
            ])
            self.assertEqual(code, 0)
            payload = json.loads(report_path.read_text(encoding="utf-8"))
            self.assertTrue(payload["ok"])
            self.assertIn("entries", payload)
            self.assertTrue(payload["engineCoverage"]["ok"])
            self.assertEqual(
                sorted(payload["engineCoverage"]["explicitExceptions"]),
                ["META-INF/MANIFEST.MF", "att-build.properties"],
            )
            self.assertEqual(payload["distribution"]["localArchive"]["bytes"], 5)
            self.assertIn("att:att-server:war:4.6.1", payload["dependencyTree"])

    def test_engine_coverage_fails_when_member_missing_or_content_changes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            war = Path(tmp) / "att-server-4.6.1.war"
            engine = Path(tmp) / "att-engine-4.6.1.jar"
            app_entries = _required_application_entries()
            # Omit att-schemas/extra.yaml and mutate LoadScenarioLoader content.
            app_entries["att/load/LoadScenarioLoader.class"] = b"mutated"
            engine.write_bytes(_jar_bytes({
                "att/load/LoadScenarioLoader.class": b"load",
                "att-schemas/extra.yaml": b"extra: true\n",
                "att-build.properties": b"att.version=4.6.1\natt.buildTime=engine-time\n",
                "META-INF/MANIFEST.MF": b"Manifest-Version: 1.0\nCreated-By: engine\n",
            }))
            _write_war(war, {"att-server-4.6.1.jar": app_entries})
            report = inventory.inventory_war(
                war,
                self.exceptions,
                max_bytes=1_000_000,
                engine_jar=engine,
            )
            self.assertFalse(report["ok"])
            coverage = report["engineCoverage"]
            self.assertFalse(coverage["ok"])
            self.assertIn("att-schemas/extra.yaml", coverage["missingFromApplication"])
            self.assertTrue(
                any(item["name"] == "att/load/LoadScenarioLoader.class"
                    for item in coverage["contentMismatches"]),
                coverage["contentMismatches"],
            )

    def test_detects_worker_only_jar_in_war_even_when_dependency_tree_omits_it(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            war = Path(tmp) / "att-server-4.6.1.war"
            tree = Path(tmp) / "server-dependency-tree.txt"
            tree.write_text("att:att-server:war:4.6.1\n", encoding="utf-8")
            _write_war(
                war,
                {
                    "att-server-4.6.1.jar": _required_application_entries(),
                    "HikariCP-5.1.0.jar": {"com/zaxxer/hikari/HikariConfig.class": b"hikari"},
                    "httpclient-4.5.14.jar": {"org/apache/http/impl/client/CloseableHttpClient.class": b"httpclient"},
                    "com.ibm.mq.allclient-9.4.0.0.jar": {"com/ibm/mq/MQQueueManager.class": b"mq"},
                    "poi-5.2.5.jar": {"org/apache/poi/ss/usermodel/DataFormatter.class": b"poi"},
                    "poi-ooxml-5.2.5.jar": {"org/apache/poi/xssf/usermodel/XSSFWorkbook.class": b"poi-ooxml"},
                },
            )

            report = inventory.inventory_war(
                war, self.exceptions, max_bytes=1_000_000, dependency_tree=tree
            )

            self.assertFalse(report["ok"])
            self.assertEqual(report["workerOnlyRuntimeDependencyContract"]["present"], [])
            self.assertEqual(
                report["workerOnlyRuntimeWarContract"]["present"],
                ["HikariCP-5.1.0.jar", "com.ibm.mq.allclient-9.4.0.0.jar", "httpclient-4.5.14.jar",
                 "poi-5.2.5.jar", "poi-ooxml-5.2.5.jar"],
            )
            self.assertTrue(
                any("packaged Server WAR" in failure for failure in report["failures"]),
                report["failures"],
            )

    def test_detects_poi_in_runtime_dependency_tree(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            war = Path(tmp) / "att-server-4.6.1.war"
            tree = Path(tmp) / "server-dependency-tree.txt"
            tree.write_text(
                "org.apache.poi:poi:jar:5.2.5:compile\n"
                "org.apache.poi:poi-ooxml:jar:5.2.5:compile\n",
                encoding="utf-8",
            )
            _write_war(war,{"att-server-4.6.1.jar":_required_application_entries()})

            report=inventory.inventory_war(war,self.exceptions,max_bytes=1_000_000,dependency_tree=tree)

            self.assertFalse(report["ok"])
            self.assertEqual(report["workerOnlyRuntimeDependencyContract"]["present"],
                    ["org.apache.poi:poi", "org.apache.poi:poi-ooxml"])


if __name__ == "__main__":
    unittest.main()
