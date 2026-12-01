#!/usr/bin/env python3
"""Inventory the packaged ATT Server WAR and enforce dependency/size contracts (#435).

Checks:
  - measured WAR byte budget
  - no forbidden standalone ATT module JARs in WEB-INF/lib
  - exactly one combined att-server application JAR
  - no unexpected WEB-INF/classes payload under the combined-JAR packaging contract
  - no duplicate WAR/JAR ZIP member names
  - no unexpected duplicate classes/resources across (or within) classpath owners
  - combined application JAR still carries Engine schemas, SPI and build metadata
  - optional Engine member/hash coverage against the standalone Engine JAR

Write a machine-readable report with --report. The default report keeps the full
entry list for auditability; pass --omit-entries only for a compact summary.
"""
from __future__ import annotations

import argparse
import hashlib
import io
import json
import re
import subprocess
import sys
import zipfile
from collections import Counter, defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DEFAULT_EXCEPTIONS = ROOT / "tools" / "war-inventory-exceptions.json"
# Measured after removing the duplicated att-engine JAR from WEB-INF/lib (~27.7 MiB).
# Budget leaves headroom for small dependency/metadata growth but fails if the
# standalone Engine JAR (~1.76 MiB compressed) is reintroduced.
DEFAULT_MAX_WAR_BYTES = 28_500_000
APPLICATION_JAR_PATTERN = re.compile(r"att-server-[^/]+\.jar")
DEPENDENCY_COORDINATE_PATTERN = re.compile(
    r"(?<![A-Za-z0-9_.-])([A-Za-z0-9_.-]+):([A-Za-z0-9_.-]+):(?:jar|war|pom):[^:\s]+:[^:\s]+"
)
# These adapters are executed only by Worker JVMs using the matching Local
# runtime; they must not re-enter the Server WAR through another transitive path.
# Apache POI is retained in Local for Excel/Native selection and workbook parsing.
# JSch is intentionally retained because Server business metrics may execute an
# SSH-backed Package Tool and need the Java fallback when local OpenSSH is absent.
WORKER_ONLY_RUNTIME_ARTIFACTS = frozenset({
    ("com.zaxxer", "HikariCP"),
    ("org.apache.httpcomponents", "httpclient"),
    ("com.ibm.mq", "com.ibm.mq.allclient"),
    ("org.apache.poi", "poi-ooxml"),
    ("org.apache.poi", "poi"),
})
WORKER_ONLY_WAR_JAR_PATTERNS = {
    "com.zaxxer:HikariCP": re.compile(r"HikariCP(?:-[^/]*)?\.jar", re.IGNORECASE),
    "org.apache.httpcomponents:httpclient": re.compile(r"httpclient(?:-[^/]*)?\.jar", re.IGNORECASE),
    "com.ibm.mq:com.ibm.mq.allclient": re.compile(r"com\.ibm\.mq\.allclient(?:-[^/]*)?\.jar", re.IGNORECASE),
    "org.apache.poi:poi-ooxml": re.compile(r"poi-ooxml(?:-[^/]*)?\.jar", re.IGNORECASE),
    "org.apache.poi:poi": re.compile(r"poi(?:-[^/]*)?\.jar", re.IGNORECASE),
}
# Manifest and build-properties are rewritten per assembled module (timestamps /
# Created-By), so content hashes legitimately differ from the standalone Engine JAR.
ENGINE_COMPARE_EXCEPTIONS = frozenset({"META-INF/MANIFEST.MF", "att-build.properties"})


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


def sha256_bytes(payload: bytes) -> str:
    return hashlib.sha256(payload).hexdigest()


def duplicate_names(names: list[str]) -> list[str]:
    counts = Counter(names)
    return sorted(name for name, count in counts.items() if count > 1)


def archive_member_bytes(archive: zipfile.ZipFile, info: zipfile.ZipInfo) -> bytes:
    """Read the bytes for a specific ZipInfo, not merely the first matching name."""
    with archive.open(info, "r") as handle:
        return handle.read()


def build_identity(war_path: Path) -> dict:
    version = None
    match = re.search(r"att-server-([^/]+)\.war$", war_path.name)
    if match:
        version = match.group(1)
    commit = "unknown"
    try:
        commit = subprocess.check_output(
            ["git", "-C", str(ROOT), "rev-parse", "HEAD"],
            stderr=subprocess.DEVNULL,
            universal_newlines=True,
        ).strip() or "unknown"
    except (OSError, subprocess.CalledProcessError):
        pass
    return {
        "productVersion": version,
        "gitCommit": commit,
        "warPath": str(war_path),
    }


def compare_engine_coverage(application_entries: dict[str, bytes], engine_jar: Path) -> dict:
    engine_entries: dict[str, bytes] = {}
    with zipfile.ZipFile(engine_jar) as archive:
        for info in archive.infolist():
            if info.is_dir() or info.filename.endswith("/"):
                continue
            engine_entries[info.filename] = archive_member_bytes(archive, info)

    missing = sorted(name for name in engine_entries if name not in application_entries)
    mismatched = []
    matched = 0
    for name, payload in sorted(engine_entries.items()):
        if name in ENGINE_COMPARE_EXCEPTIONS:
            continue
        if name not in application_entries:
            continue
        app_hash = sha256_bytes(application_entries[name])
        eng_hash = sha256_bytes(payload)
        if app_hash == eng_hash:
            matched += 1
        else:
            mismatched.append({
                "name": name,
                "applicationSha256": app_hash,
                "engineSha256": eng_hash,
            })
    return {
        "engineJar": str(engine_jar),
        "engineEntryCount": len(engine_entries),
        "matchedContentCount": matched,
        "missingFromApplication": missing,
        "contentMismatches": mismatched,
        "explicitExceptions": sorted(ENGINE_COMPARE_EXCEPTIONS),
        "ok": not missing and not mismatched,
    }


def inventory_war(
    war_path: Path,
    exceptions: dict,
    max_bytes: int,
    engine_jar: Path | None = None,
    local_archive: Path | None = None,
    server_archive: Path | None = None,
    dependency_tree: Path | None = None,
) -> dict:
    size = war_path.stat().st_size
    class_owners: dict[str, list[str]] = defaultdict(list)
    resource_owners: dict[str, list[str]] = defaultdict(list)
    jar_rows: list[dict] = []
    entry_rows: list[dict] = []
    application_entries: dict[str, bytes] = {}
    application_jars: list[str] = []
    forbidden_present: list[str] = []
    worker_only_war_jars_present: list[str] = []
    duplicate_war_members: list[str] = []
    duplicate_embedded_members: list[dict] = []
    web_inf_classes_entries: list[str] = []

    with zipfile.ZipFile(war_path) as war:
        war_names = [info.filename for info in war.infolist()]
        duplicate_war_members = duplicate_names(war_names)
        for info in sorted(war.infolist(), key=lambda item: (item.filename, item.header_offset)):
            entry_rows.append({
                "name": info.filename,
                "compressedBytes": info.compress_size,
                "uncompressedBytes": info.file_size,
                "headerOffset": info.header_offset,
            })
            if info.filename.startswith("WEB-INF/classes/") and not info.filename.endswith("/"):
                web_inf_classes_entries.append(info.filename)
                owner = "WEB-INF/classes"
                if info.filename.endswith(".class"):
                    class_owners[info.filename[len("WEB-INF/classes/"):]].append(owner)
                else:
                    resource_owners[info.filename[len("WEB-INF/classes/"):]].append(owner)
                continue
            if not (info.filename.startswith("WEB-INF/lib/") and info.filename.endswith(".jar")):
                continue
            jar_name = Path(info.filename).name
            jar_rows.append({
                "name": jar_name,
                "warEntry": info.filename,
                "compressedBytes": info.compress_size,
                "uncompressedBytes": info.file_size,
                "headerOffset": info.header_offset,
            })
            if matches_any(jar_name, exceptions["forbidden_jars"]):
                forbidden_present.append(jar_name)
            if any(pattern.fullmatch(jar_name) for pattern in WORKER_ONLY_WAR_JAR_PATTERNS.values()):
                worker_only_war_jars_present.append(jar_name)
            jar_bytes = archive_member_bytes(war, info)
            with zipfile.ZipFile(io.BytesIO(jar_bytes)) as embedded:
                embedded_infos = [item for item in embedded.infolist() if not item.is_dir() and not item.filename.endswith("/")]
                embedded_names = [item.filename for item in embedded_infos]
                embedded_duplicates = duplicate_names(embedded_names)
                if embedded_duplicates:
                    duplicate_embedded_members.append({
                        "jar": jar_name,
                        "warEntry": info.filename,
                        "duplicateMembers": embedded_duplicates,
                    })
                if APPLICATION_JAR_PATTERN.fullmatch(jar_name):
                    application_jars.append(jar_name)
                    application_entries = {
                        item.filename: archive_member_bytes(embedded, item)
                        for item in embedded_infos
                    }
                for item in embedded_infos:
                    name = item.filename
                    if name.endswith(".class"):
                        class_owners[name].append(jar_name)
                    else:
                        resource_owners[name].append(jar_name)

    jar_rows.sort(key=lambda row: (-row["compressedBytes"], row["name"], row["headerOffset"]))

    def collect_duplicates(owners_by_name: dict[str, list[str]], patterns: list[re.Pattern[str]]) -> list[dict]:
        duplicates = []
        for name, owners in sorted(owners_by_name.items()):
            if len(owners) < 2:
                continue
            if matches_any(name, patterns):
                continue
            duplicates.append({
                "name": name,
                "owners": owners,
                "uniqueOwners": sorted(set(owners)),
                "occurrenceCount": len(owners),
            })
        return duplicates

    duplicate_classes = collect_duplicates(class_owners, exceptions["class_patterns"])
    duplicate_resources = collect_duplicates(resource_owners, exceptions["resource_patterns"])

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
        failures.append(f"WAR exceeds measured budget: {size} bytes >= {max_bytes} bytes")
    if duplicate_war_members:
        failures.append(
            "Duplicate WAR ZIP member name(s): " + ", ".join(duplicate_war_members[:20])
        )
    if duplicate_embedded_members:
        failures.append(
            "Duplicate ZIP member name(s) inside embedded JAR(s): "
            + ", ".join(item["jar"] for item in duplicate_embedded_members)
        )
    if web_inf_classes_entries:
        failures.append(
            "Unexpected WEB-INF/classes entries under the combined application JAR contract: "
            + ", ".join(web_inf_classes_entries[:20])
        )
    if len(application_jars) != 1:
        failures.append(
            "Expected exactly one combined att-server application JAR in WEB-INF/lib; found "
            + str(application_jars)
        )
    if forbidden_present:
        failures.append(
            "Forbidden standalone ATT module JAR(s) present in WEB-INF/lib: "
            + ", ".join(forbidden_present)
        )
    if worker_only_war_jars_present:
        failures.append(
            "Worker-only transport JAR(s) present in the packaged Server WAR: "
            + ", ".join(sorted(worker_only_war_jars_present))
        )
    if duplicate_classes:
        failures.append(
            "Unexpected duplicate classes across classpath owners: " + str(len(duplicate_classes))
        )
    if duplicate_resources:
        failures.append(
            "Unexpected duplicate resources across classpath owners: "
            + str(len(duplicate_resources))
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

    engine_coverage = None
    if engine_jar is not None:
        if not engine_jar.is_file():
            failures.append(f"Engine JAR for coverage comparison not found: {engine_jar}")
        else:
            engine_coverage = compare_engine_coverage(application_entries, engine_jar)
            if not engine_coverage["ok"]:
                failures.append(
                    "Combined application JAR does not fully retain Engine members/content "
                    "(see engineCoverage)"
                )

    distribution = {}
    for label, path in (("localArchive", local_archive), ("serverArchive", server_archive)):
        if path is None:
            continue
        distribution[label] = {
            "path": str(path),
            "bytes": path.stat().st_size if path.is_file() else None,
            "present": path.is_file(),
        }
        if not path.is_file():
            failures.append(f"Distribution archive missing for inventory evidence: {path}")

    dependency_tree_text = None
    worker_only_dependencies_present: list[str] | None = None
    if dependency_tree is not None:
        if dependency_tree.is_file():
            dependency_tree_text = dependency_tree.read_text(encoding="utf-8")
            tree_artifacts = set(DEPENDENCY_COORDINATE_PATTERN.findall(dependency_tree_text))
            worker_only_dependencies_present = sorted(
                f"{group_id}:{artifact_id}"
                for group_id, artifact_id in WORKER_ONLY_RUNTIME_ARTIFACTS
                if (group_id, artifact_id) in tree_artifacts
            )
            if worker_only_dependencies_present:
                failures.append(
                    "Worker-only artifacts present in the Server runtime dependency tree: "
                    + ", ".join(worker_only_dependencies_present)
                )
        else:
            failures.append(f"Dependency tree file missing for inventory evidence: {dependency_tree}")

    return {
        "identity": build_identity(war_path),
        "war": str(war_path),
        "warBytes": size,
        "maxWarBytes": max_bytes,
        "entryCount": len(entry_rows),
        "jars": jar_rows,
        "entries": entry_rows,
        "duplicateWarMembers": duplicate_war_members,
        "duplicateEmbeddedMembers": duplicate_embedded_members,
        "webInfClassesEntries": web_inf_classes_entries,
        "applicationJars": application_jars,
        "duplicateClasses": duplicate_classes,
        "duplicateResources": duplicate_resources,
        "forbiddenStandaloneAttJars": forbidden_present,
        "applicationJar": {
            "names": application_jars,
            "entryCount": len(application_entries),
            "schemaEntryCount": schema_count,
            "spiEntries": spi_entries,
            "missingRequiredEntries": missing_application,
            "containsWorkerMain": "att/worker/WorkerMain.class" in application_entries,
        },
        "engineCoverage": engine_coverage,
        "distribution": distribution,
        "dependencyTree": dependency_tree_text,
        "workerOnlyRuntimeDependencyContract": None if worker_only_dependencies_present is None else {
            "expectedAbsent": sorted(
                f"{group_id}:{artifact_id}"
                for group_id, artifact_id in WORKER_ONLY_RUNTIME_ARTIFACTS
            ),
            "present": worker_only_dependencies_present,
            "ok": not worker_only_dependencies_present,
        },
        "workerOnlyRuntimeWarContract": {
            "expectedAbsent": sorted(WORKER_ONLY_WAR_JAR_PATTERNS),
            "present": sorted(worker_only_war_jars_present),
            "ok": not worker_only_war_jars_present,
        },
        "topJarsByCompressedBytes": jar_rows[:15],
        "failures": failures,
        "ok": not failures,
    }


def print_summary(report: dict) -> None:
    identity = report.get("identity") or {}
    print(f"ATT Server WAR inventory: {report['war']}")
    print(
        f"  identity: version={identity.get('productVersion')} "
        f"commit={identity.get('gitCommit')}"
    )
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
        f"schemas={app['schemaEntryCount']} spi={len(app['spiEntries'])} "
        f"jars={app['names']}"
    )
    print(
        f"  duplicate classes={len(report['duplicateClasses'])} "
        f"duplicate resources={len(report['duplicateResources'])} "
        f"forbidden standalone ATT JARs={len(report['forbiddenStandaloneAttJars'])} "
        f"duplicate WAR members={len(report['duplicateWarMembers'])} "
        f"WEB-INF/classes entries={len(report['webInfClassesEntries'])}"
    )
    coverage = report.get("engineCoverage")
    if coverage:
        print(
            f"  engine coverage: matched={coverage['matchedContentCount']}/"
            f"{coverage['engineEntryCount']} missing={len(coverage['missingFromApplication'])} "
            f"mismatched={len(coverage['contentMismatches'])}"
        )
    if report["failures"]:
        print("  FAILURES:")
        for failure in report["failures"]:
            print(f"    - {failure}")
            if "duplicate classes" in failure.lower():
                for item in report["duplicateClasses"][:20]:
                    print(f"      {item['name']}: {', '.join(item['owners'])}")
            if "duplicate resources" in failure.lower():
                for item in report["duplicateResources"][:20]:
                    print(f"      {item['name']}: {', '.join(item['owners'])}")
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
        help="Optional path to write the JSON inventory report",
    )
    parser.add_argument(
        "--omit-entries",
        action="store_true",
        help="Omit the full WAR entry list from the on-disk report",
    )
    parser.add_argument(
        "--engine-jar",
        type=Path,
        help="Standalone att-engine JAR used for member/hash coverage evidence",
    )
    parser.add_argument(
        "--local-archive",
        type=Path,
        help="Local distribution archive path for footprint evidence",
    )
    parser.add_argument(
        "--server-archive",
        type=Path,
        help="Server distribution archive path for footprint evidence",
    )
    parser.add_argument(
        "--dependency-tree",
        type=Path,
        help="Maven dependency:tree output captured for Server runtime evidence",
    )
    args = parser.parse_args(argv)
    if not args.war.is_file():
        print(f"WAR not found: {args.war}", file=sys.stderr)
        return 2
    if not args.exceptions.is_file():
        print(f"Exceptions file not found: {args.exceptions}", file=sys.stderr)
        return 2
    report = inventory_war(
        args.war,
        load_exceptions(args.exceptions),
        args.max_bytes,
        engine_jar=args.engine_jar,
        local_archive=args.local_archive,
        server_archive=args.server_archive,
        dependency_tree=args.dependency_tree,
    )
    print_summary(report)
    if args.report:
        args.report.parent.mkdir(parents=True, exist_ok=True)
        serializable = dict(report)
        if args.omit_entries:
            serializable.pop("entries", None)
        args.report.write_text(json.dumps(serializable, indent=2) + "\n", encoding="utf-8")
        print(f"  wrote report: {args.report}")
    return 0 if report["ok"] else 1


if __name__ == "__main__":
    sys.exit(main())
