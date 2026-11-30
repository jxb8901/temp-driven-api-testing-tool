#!/usr/bin/env python3
"""Inventory the packaged ATT Server WAR and enforce dependency/size contracts (#435).

Checks:
  - measured WAR byte budget
  - no forbidden standalone ATT module JARs in WEB-INF/lib
  - no unexpected duplicate classes/resources across embedded JARs
  - combined att-server application JAR still carries Engine schemas, SPI and build metadata

Write a machine-readable report with --report, or print a human summary to stdout.
"""
from __future__ import annotations

import argparse
import io
import json
import re
import sys
import zipfile
from collections import defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DEFAULT_EXCEPTIONS = ROOT / "tools" / "war-inventory-exceptions.json"
# Measured after removing the duplicated att-engine JAR from WEB-INF/lib (~27.7 MiB).
# Budget leaves headroom for small dependency/metadata growth but fails if the
# standalone Engine JAR (~1.76 MiB compressed) is reintroduced.
DEFAULT_MAX_WAR_BYTES = 28_500_000


def load_exceptions(path: Path) -> dict:
    data = json.loads(path.read_text(encoding="utf-8"))
    return {
        "resource_patterns": [re.compile(p) for p in data.get("resourceNamePatterns", [])],
        "class_patterns": [re.compile(p) for p in data.get("classNamePatterns", [])],
        "forbidden_jars": [re.compile(p) for p in data.get("forbiddenStandaloneAttJars", [])],
        "raw": data,
    }


def matches_any(name: str, patterns: list[re.Pattern[str]]) -> bool:
    return any(pattern.fullmatch(name) for pattern in patterns)


def inventory_war(war_path: Path, exceptions: dict, max_bytes: int) -> dict:
    size = war_path.stat().st_size
    class_owners: dict[str, list[str]] = defaultdict(list)
    resource_owners: dict[str, list[str]] = defaultdict(list)
    jar_rows: list[dict] = []
    entry_rows: list[dict] = []
    application_entries: set[str] = set()
    forbidden_present: list[str] = []

    with zipfile.ZipFile(war_path) as war:
        for info in sorted(war.infolist(), key=lambda item: item.filename):
            entry_rows.append({
                "name": info.filename,
                "compressedBytes": info.compress_size,
                "uncompressedBytes": info.file_size,
            })
            if not (info.filename.startswith("WEB-INF/lib/") and info.filename.endswith(".jar")):
                continue
            jar_name = Path(info.filename).name
            jar_rows.append({
                "name": jar_name,
                "warEntry": info.filename,
                "compressedBytes": info.compress_size,
                "uncompressedBytes": info.file_size,
            })
            if matches_any(jar_name, exceptions["forbidden_jars"]):
                forbidden_present.append(jar_name)
            with zipfile.ZipFile(io.BytesIO(war.read(info.filename))) as embedded:
                names = [name for name in embedded.namelist() if not name.endswith("/")]
                if re.fullmatch(r"att-server-[^/]+\.jar", jar_name):
                    application_entries = set(names)
                for name in names:
                    if name.endswith(".class"):
                        class_owners[name].append(jar_name)
                    else:
                        resource_owners[name].append(jar_name)

    jar_rows.sort(key=lambda row: (-row["compressedBytes"], row["name"]))
    duplicate_classes = []
    for name, owners in sorted(class_owners.items()):
        unique = sorted(set(owners))
        if len(unique) < 2:
            continue
        if matches_any(name, exceptions["class_patterns"]):
            continue
        duplicate_classes.append({"name": name, "jars": unique})

    duplicate_resources = []
    for name, owners in sorted(resource_owners.items()):
        unique = sorted(set(owners))
        if len(unique) < 2:
            continue
        if matches_any(name, exceptions["resource_patterns"]):
            continue
        duplicate_resources.append({"name": name, "jars": unique})

    required_application = [
        "att/server/ApiServlet.class",
        "att/validation/SourceCandidateValidator.class",
        "att/load/LoadScenarioLoader.class",
        "att/metrics/InspectionMetrics.class",
        "att/security/SecretProtection.class",
        "att-build.properties",
        "META-INF/resources/ui/index.html",
    ]
    missing_application = [name for name in required_application if name not in application_entries]
    schema_count = sum(1 for name in application_entries if name.startswith("att-schemas/"))
    spi_entries = sorted(name for name in application_entries if name.startswith("META-INF/services/"))

    failures: list[str] = []
    if size >= max_bytes:
        failures.append(
            f"WAR exceeds measured budget: {size} bytes >= {max_bytes} bytes"
        )
    if forbidden_present:
        failures.append(
            "Forbidden standalone ATT module JAR(s) present in WEB-INF/lib: "
            + ", ".join(forbidden_present)
        )
    if duplicate_classes:
        failures.append(
            f"Unexpected duplicate classes across WEB-INF/lib JARs: {len(duplicate_classes)}"
        )
    if duplicate_resources:
        failures.append(
            f"Unexpected duplicate resources across WEB-INF/lib JARs: {len(duplicate_resources)}"
        )
    if missing_application:
        failures.append(
            "Combined att-server application JAR is missing required entries: "
            + ", ".join(missing_application)
        )
    if schema_count < 1:
        failures.append("Combined att-server application JAR contains no att-schemas/ entries")
    if "att/worker/WorkerMain.class" in application_entries:
        failures.append("Combined att-server application JAR must not contain WorkerMain")

    return {
        "war": str(war_path),
        "warBytes": size,
        "maxWarBytes": max_bytes,
        "entryCount": len(entry_rows),
        "jars": jar_rows,
        "entries": entry_rows,
        "duplicateClasses": duplicate_classes,
        "duplicateResources": duplicate_resources,
        "forbiddenStandaloneAttJars": forbidden_present,
        "applicationJar": {
            "entryCount": len(application_entries),
            "schemaEntryCount": schema_count,
            "spiEntries": spi_entries,
            "missingRequiredEntries": missing_application,
            "containsWorkerMain": "att/worker/WorkerMain.class" in application_entries,
        },
        "topJarsByCompressedBytes": jar_rows[:15],
        "failures": failures,
        "ok": not failures,
    }


def print_summary(report: dict) -> None:
    print(f"ATT Server WAR inventory: {report['war']}")
    print(f"  size: {report['warBytes']} / {report['maxWarBytes']} bytes")
    print(f"  entries: {report['entryCount']}; embedded JARs: {len(report['jars'])}")
    print("  top JARs by compressed size:")
    for row in report["topJarsByCompressedBytes"]:
        print(
            f"    {row['compressedBytes']:10d}  {row['uncompressedBytes']:10d}  {row['name']}"
        )
    app = report["applicationJar"]
    print(
        f"  combined application JAR entries={app['entryCount']} "
        f"schemas={app['schemaEntryCount']} spi={len(app['spiEntries'])}"
    )
    print(
        f"  duplicate classes={len(report['duplicateClasses'])} "
        f"duplicate resources={len(report['duplicateResources'])} "
        f"forbidden standalone ATT JARs={len(report['forbiddenStandaloneAttJars'])}"
    )
    if report["failures"]:
        print("  FAILURES:")
        for failure in report["failures"]:
            print(f"    - {failure}")
            if "duplicate classes" in failure.lower():
                for item in report["duplicateClasses"][:20]:
                    print(f"      {item['name']}: {', '.join(item['jars'])}")
            if "duplicate resources" in failure.lower():
                for item in report["duplicateResources"][:20]:
                    print(f"      {item['name']}: {', '.join(item['jars'])}")
    else:
        print("  OK")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("war", type=Path, help="Path to att-server-*.war")
    parser.add_argument(
        "--exceptions",
        type=Path,
        default=DEFAULT_EXCEPTIONS,
        help="JSON exception list for intentional overlapping resources",
    )
    parser.add_argument(
        "--max-bytes",
        type=int,
        default=DEFAULT_MAX_WAR_BYTES,
        help="Measured WAR size budget in bytes",
    )
    parser.add_argument(
        "--report",
        type=Path,
        help="Optional path to write the full JSON inventory report",
    )
    args = parser.parse_args(argv)
    if not args.war.is_file():
        print(f"WAR not found: {args.war}", file=sys.stderr)
        return 2
    if not args.exceptions.is_file():
        print(f"Exceptions file not found: {args.exceptions}", file=sys.stderr)
        return 2
    report = inventory_war(args.war, load_exceptions(args.exceptions), args.max_bytes)
    print_summary(report)
    if args.report:
        args.report.parent.mkdir(parents=True, exist_ok=True)
        # Omit the full entry list from the default on-disk report unless useful;
        # keep jars + duplicate details for CI artifacts.
        serializable = dict(report)
        serializable.pop("entries", None)
        args.report.write_text(json.dumps(serializable, indent=2) + "\n", encoding="utf-8")
        print(f"  wrote report: {args.report}")
    return 0 if report["ok"] else 1


if __name__ == "__main__":
    sys.exit(main())
