#!/usr/bin/env python3
"""Run a bounded, loopback-only smoke through the existing Run/Load benchmark."""

import argparse
import json
import os
import platform
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path


ROOT = Path(__file__).resolve().parents[3]
BENCHMARK = ROOT / "tools" / "benchmark_run_load_workloads.py"
SCHEMA = "att-phase5-local-load-smoke/v1"
TOTAL_TIMEOUT_SECONDS = 360


class PreflightError(ValueError):
    pass


def checked_runtime_root(raw_path):
    try:
        runtime = Path(raw_path).expanduser().resolve(strict=True)
    except OSError as failure:
        raise PreflightError("--runtime-root must be an existing extracted local ATT distribution") from failure
    launcher = runtime / ("att.bat" if os.name == "nt" else "att.sh")
    if not launcher.is_file() or not (runtime / "lib").is_dir():
        raise PreflightError("runtime-root must contain the platform launcher and lib/ directory")
    if not list((runtime / "lib").glob("att-*.jar")):
        raise PreflightError("runtime-root/lib must contain an ATT runtime JAR")
    if not (runtime / "schemas").is_dir() and not (runtime / "packages" / "default" / "schemas").is_dir():
        raise PreflightError("runtime-root must contain the repository schemas/ tree")
    return runtime


def checked_output(raw_path):
    requested = Path(raw_path).expanduser()
    if not requested.is_absolute():
        raise PreflightError("--output must be an absolute path outside the checkout")
    output = requested.resolve()
    if output == ROOT or ROOT in output.parents:
        raise PreflightError("--output must not be inside the repository checkout")
    if requested.exists() or requested.is_symlink() or output.exists():
        raise PreflightError("--output must be a new, nonexistent directory; no evidence will be overwritten")
    if not output.parent.is_dir():
        raise PreflightError("--output parent must already exist")
    return output


def available_memory_bytes():
    if platform.system() == "Linux":
        try:
            for line in Path("/proc/meminfo").read_text(encoding="ascii").splitlines():
                if line.startswith("MemAvailable:"):
                    return int(line.split()[1]) * 1024
        except (OSError, ValueError, IndexError):
            pass
    if platform.system() == "Darwin":
        try:
            result = subprocess.run(["vm_stat"], capture_output=True, text=True,
                                    timeout=3, check=True)
            page_size = re.search(r"page size of (\d+) bytes", result.stdout)
            page_counts = {}
            for name in ("Pages free", "Pages inactive", "Pages speculative"):
                match = re.search(r"^" + re.escape(name) + r":\s*(\d+)\.",
                                  result.stdout, re.MULTILINE)
                if match:
                    page_counts[name] = int(match.group(1))
            if page_size and len(page_counts) == 3:
                return int(page_size.group(1)) * sum(page_counts.values())
        except (OSError, subprocess.SubprocessError, ValueError):
            pass
    try:
        page_size = int(os.sysconf("SC_PAGE_SIZE"))
        page_count = int(os.sysconf("SC_AVPHYS_PAGES"))
        if page_size > 0 and page_count > 0:
            return page_size * page_count
    except (AttributeError, OSError, ValueError):
        pass
    return None


def resource_preflight(output_parent, minimum_free_mib, minimum_available_memory_mib):
    temporary_root = Path(tempfile.gettempdir()).resolve()
    output_disk = shutil.disk_usage(output_parent)
    temp_disk = shutil.disk_usage(temporary_root)
    memory = available_memory_bytes()
    try:
        import resource
        open_file_soft_limit = resource.getrlimit(resource.RLIMIT_NOFILE)[0]
    except (ImportError, AttributeError, OSError, ValueError):
        open_file_soft_limit = None
    snapshot = {
        "logicalCpuCount": os.cpu_count(),
        "availableMemoryBytes": memory,
        "outputFilesystemFreeBytes": output_disk.free,
        "temporaryFilesystemFreeBytes": temp_disk.free,
        "openFileSoftLimit": open_file_soft_limit,
        "minimumFreeMiB": minimum_free_mib,
        "minimumAvailableMemoryMiB": minimum_available_memory_mib,
    }
    minimum_bytes = minimum_free_mib * 1024 * 1024
    if min(output_disk.free, temp_disk.free) < minimum_bytes:
        raise PreflightError("scratch or temporary filesystem is below the configured free-space floor")
    if minimum_available_memory_mib > 0:
        memory_floor = minimum_available_memory_mib * 1024 * 1024
        if memory is None:
            raise PreflightError("available-memory preflight was requested but this host does not expose it")
        if memory < memory_floor:
            raise PreflightError("available memory is below the configured floor")
    if not snapshot["logicalCpuCount"]:
        raise PreflightError("host did not report an available CPU")
    return snapshot


def benchmark_command(runtime_root, runtime_revision, output_file):
    return [
        sys.executable, str(BENCHMARK),
        "--runtime-root", str(runtime_root),
        "--runtime-revision", runtime_revision,
        "--rates", "1",
        "--evidence-modes", "metrics",
        "--duration", "1s",
        "--load-warmup", "0s",
        "--max-concurrent", "2",
        "--max-samples", "2",
        "--runs", "2",
        "--warmups", "0",
        "--timeout-seconds", "60",
        "--case-count", "20",
        "--output", str(output_file),
    ]


def _write_json(path, value):
    path.write_text(json.dumps(value, indent=2, sort_keys=True) + "\n", encoding="utf-8")


def run_smoke(runtime_root, output, runtime_revision, minimum_free_mib,
              minimum_available_memory_mib):
    output.mkdir(mode=0o700)
    evidence = {
        "schemaVersion": SCHEMA,
        "status": "PREFLIGHT_FAILED",
        "scope": "bounded local harness smoke; not an acceptance soak or baseline comparison",
        "runtimeRevision": runtime_revision,
        "networkBoundary": "synthetic workload; benchmark helper binds 127.0.0.1 only",
        "soakStatus": "NOT_RUN",
    }
    evidence_path = output / "phase5-smoke-evidence.json"
    try:
        resources = resource_preflight(output.parent, minimum_free_mib, minimum_available_memory_mib)
        evidence["resourcePreflight"] = resources
        evidence["runtimeRoot"] = str(runtime_root)
        evidence["benchmarkCommand"] = benchmark_command(
            runtime_root, runtime_revision, output / "run-load-benchmark.json")
        _write_json(output / "preflight.json", {
            "schemaVersion": "att-phase5-resource-preflight/v1",
            "runtimeRevision": runtime_revision,
            "runtimeTreeSha256": _tree_sha256(runtime_root),
            "resourcePreflight": resources,
            "networkBoundary": evidence["networkBoundary"],
        })
        environment = os.environ.copy()
        for name in ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy"):
            environment.pop(name, None)
        environment["NO_PROXY"] = "127.0.0.1,localhost,::1"
        environment["no_proxy"] = environment["NO_PROXY"]
        result = subprocess.run(
            evidence["benchmarkCommand"], cwd=str(ROOT), env=environment,
            capture_output=True, text=True, timeout=TOTAL_TIMEOUT_SECONDS, check=False)
        evidence["exitCode"] = result.returncode
        evidence["stdoutTail"] = result.stdout[-4000:]
        evidence["stderrTail"] = result.stderr[-4000:]
        evidence["status"] = "SMOKE_PASS" if result.returncode == 0 else "SMOKE_FAILED"
        evidence["limitations"] = [
            "Two short synthetic runs exercise the local launcher, 20-case Run harness and loopback HTTP Load helper.",
            "This does not compare 4.6.2 with the candidate, verify Phase 3 isolation, or satisfy the 24-hour LOAD gate.",
            "On macOS, available memory is estimated from free, inactive, and speculative VM pages.",
        ]
        benchmark_file = output / "run-load-benchmark.json"
        if benchmark_file.is_file():
            report = json.loads(benchmark_file.read_text(encoding="utf-8"))
            host = report.get("measurement", {}).get("localHttpServer", {}).get("host")
            if host != "127.0.0.1":
                evidence["status"] = "SMOKE_FAILED"
                evidence["networkBoundaryViolation"] = "benchmark did not report the required loopback bind"
        if result.returncode != 0:
            raise RuntimeError("benchmark smoke failed; inspect the retained output tails")
        if evidence["status"] != "SMOKE_PASS":
            raise RuntimeError("benchmark smoke did not confirm its loopback-only boundary")
    except (PreflightError, OSError, RuntimeError, subprocess.TimeoutExpired, ValueError) as failure:
        evidence["failure"] = str(failure)[:2000]
        if evidence["status"] == "PREFLIGHT_FAILED":
            try:
                evidence["resourcePreflight"] = resource_preflight(
                    output.parent, 0, 0)
            except Exception:
                pass
        _write_json(evidence_path, evidence)
        raise
    _write_json(evidence_path, evidence)
    return evidence


def _tree_sha256(root):
    import hashlib
    digest = hashlib.sha256()
    for path in sorted(item for item in root.rglob("*") if item.is_file() and not item.is_symlink()):
        digest.update(path.relative_to(root).as_posix().encode("utf-8"))
        digest.update(b"\0")
        with path.open("rb") as source:
            for block in iter(lambda: source.read(1024 * 1024), b""):
                digest.update(block)
    return digest.hexdigest()


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runtime-root", required=True, help="extracted local test distribution; read-only")
    parser.add_argument("--runtime-revision", required=True, help="exact source commit for this distribution")
    parser.add_argument("--output", required=True, help="new absolute evidence directory outside this checkout")
    parser.add_argument("--minimum-free-mib", type=int, default=512,
                        help="required free bytes on both evidence and temporary filesystems")
    parser.add_argument("--minimum-available-memory-mib", type=int, default=0,
                        help="optional memory floor; 0 records available memory without gating")
    args = parser.parse_args(argv)
    if args.minimum_free_mib < 0 or args.minimum_available_memory_mib < 0:
        parser.error("resource floors must be non-negative")
    try:
        runtime = checked_runtime_root(args.runtime_root)
        output = checked_output(args.output)
        result = run_smoke(runtime, output, args.runtime_revision,
                           args.minimum_free_mib, args.minimum_available_memory_mib)
    except (PreflightError, OSError, RuntimeError, subprocess.TimeoutExpired, ValueError) as failure:
        parser.error(str(failure))
    print(json.dumps({"status": result["status"], "evidence": str(output),
                      "soakStatus": result["soakStatus"]}, indent=2))


if __name__ == "__main__":
    main()
