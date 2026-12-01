#!/usr/bin/env python3
"""Validate and compare the paired 4.6.1 / merged #436 release-gate evidence."""

import argparse
import json
import math
import re
import sys
from pathlib import Path


COMMITS = {
    "baseline": "428245caafb4e85d96b8fbf0d14da3852315cc80",
    "candidate": "758d65e83fa6597523ba758d846a78e3718f5c4d",
}
OPERATIONS = ("config_impact", "inspection", "admission")
ENVIRONMENT = (
    "hardware_profile", "os", "cpu_model", "vcpu_count", "memory_mib",
    "java_vendor", "java_version", "tomcat_version", "database_profile",
    "local_runtime_version", "local_runtime_sha256",
)
WORKLOAD = (
    "scenario", "package_set_sha256", "configuration_set_sha256",
    "package_ids", "environment_ids", "config_impact_concurrency",
    "inspection_concurrency", "admission_concurrency",
    "arrival_rate_per_second", "warmup_seconds", "measurement_seconds",
    "cancellation_rate_percent", "cancellation_timeout_seconds",
)
SHA256 = re.compile(r"^[0-9a-f]{64}$")


class EvidenceError(ValueError):
    pass


def require(obj, key, path):
    if not isinstance(obj, dict) or key not in obj:
        raise EvidenceError("Missing required field {}.{}".format(path, key))
    return obj[key]


def text(value, path):
    if not isinstance(value, str) or not value.strip():
        raise EvidenceError("{} must be a non-empty string".format(path))
    return value


def number(value, path, minimum=0):
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise EvidenceError("{} must be a number".format(path))
    if not math.isfinite(value) or value < minimum:
        raise EvidenceError("{} must be finite and at least {}".format(path, minimum))
    return float(value)


def integer(value, path, minimum=0):
    if isinstance(value, bool) or not isinstance(value, int) or value < minimum:
        raise EvidenceError("{} must be an integer at least {}".format(path, minimum))
    return value


def digest(value, path):
    text(value, path)
    if not SHA256.match(value):
        raise EvidenceError("{} must be a lowercase SHA-256 digest".format(path))


def samples(value, path, empty=False):
    if not isinstance(value, list) or (not value and not empty):
        raise EvidenceError("{} must be a non-empty numeric array".format(path))
    return [number(x, "{}[{}]".format(path, i)) for i, x in enumerate(value)]


def validate(report, role):
    if role not in COMMITS or not isinstance(report, dict):
        raise EvidenceError("Invalid {} report object".format(role))
    version = require(report, "schema_version", role)
    if isinstance(version, bool) or version != 1:
        raise EvidenceError("{}.schema_version must be 1".format(role))
    run = require(report, "run", role)
    text(require(run, "run_id", role + ".run"), role + ".run.run_id")
    text(require(run, "captured_at", role + ".run"), role + ".run.captured_at")

    software = require(report, "software", role)
    if text(require(software, "version", role + ".software"),
            role + ".software.version") != "4.6.1":
        raise EvidenceError("{}.software.version must remain 4.6.1 before acceptance".format(role))
    if text(require(software, "commit_sha", role + ".software"),
            role + ".software.commit_sha") != COMMITS[role]:
        raise EvidenceError("{}.software.commit_sha must be {}".format(role, COMMITS[role]))
    digest(require(software, "artifact_sha256", role + ".software"),
           role + ".software.artifact_sha256")

    env = require(report, "environment", role)
    for key in ENVIRONMENT:
        value = require(env, key, role + ".environment")
        path = role + ".environment." + key
        if key == "vcpu_count":
            integer(value, path, 1)
        elif key == "memory_mib":
            number(value, path, 1)
        elif key == "local_runtime_sha256":
            digest(value, path)
        else:
            text(value, path)

    workload = require(report, "workload", role)
    for key in WORKLOAD:
        value = require(workload, key, role + ".workload")
        path = role + ".workload." + key
        if key in ("package_set_sha256", "configuration_set_sha256"):
            digest(value, path)
        elif key in ("package_ids", "environment_ids"):
            if (not isinstance(value, list) or not value
                    or any(not isinstance(x, str) or not x for x in value)
                    or value != sorted(set(value))):
                raise EvidenceError("{} must be a sorted, unique string array".format(path))
            if len(value) < 2:
                raise EvidenceError("{} must contain at least two entries".format(path))
        elif key in ("config_impact_concurrency", "inspection_concurrency",
                     "admission_concurrency"):
            integer(value, path, 1)
        elif key == "warmup_seconds":
            number(value, path)
        elif key == "cancellation_rate_percent":
            rate = number(value, path, 0.000001)
            if rate > 100:
                raise EvidenceError(path + " must be at most 100")
        elif key == "scenario":
            if text(value, path) != "multi-package-multi-environment-config-impact":
                raise EvidenceError(
                    path + " must identify the #437 multi-package/multi-environment scenario"
                )
        else:
            number(value, path, 0.000001)

    operations = require(report, "operations", role)
    for name in OPERATIONS:
        op_path = role + ".operations." + name
        op = require(operations, name, role + ".operations")
        values = samples(require(op, "latency_ms", op_path), op_path + ".latency_ms")
        counts = {key: integer(require(op, key, op_path), op_path + "." + key)
                  for key in ("attempted", "successful", "errors", "rejected", "cancelled")}
        if counts["attempted"] < 1:
            raise EvidenceError(op_path + ".attempted must be at least 1")
        if sum(counts[k] for k in ("successful", "errors", "rejected", "cancelled")) != counts["attempted"]:
            raise EvidenceError(op_path + " outcome counts must sum to attempted")
        if len(values) != counts["attempted"]:
            raise EvidenceError(op_path + ".latency_ms needs one sample per attempt")

    resources = require(report, "resources", role)
    for key in ("cpu_percent", "rss_mib", "jvm_heap_used_mib"):
        samples(require(resources, key, role + ".resources"),
                role + ".resources." + key)

    sampling = require(report, "resource_sampling", role)
    spath = role + ".resource_sampling"
    for key in ("method", "process_scope", "cpu_definition", "rss_definition",
                "jvm_heap_definition"):
        text(require(sampling, key, spath), spath + "." + key)
    integer(require(sampling, "interval_ms", spath), spath + ".interval_ms", 1)

    cancel = require(report, "cancellation", role)
    cpath = role + ".cancellation"
    requested = integer(require(cancel, "requested", cpath), cpath + ".requested", 1)
    acknowledged = integer(require(cancel, "acknowledged", cpath), cpath + ".acknowledged")
    timed_out = integer(require(cancel, "timed_out", cpath), cpath + ".timed_out")
    unresolved = integer(require(cancel, "unresolved", cpath), cpath + ".unresolved")
    cancel_samples = samples(
        require(cancel, "latency_ms", cpath), cpath + ".latency_ms", empty=True
    )
    if acknowledged + timed_out + unresolved != requested:
        raise EvidenceError("cancellation outcomes must sum to requested")
    if len(cancel_samples) != acknowledged:
        raise EvidenceError("cancellation latency samples must match acknowledged count")

    cleanup = require(report, "temporary_directories", role)
    p = role + ".temporary_directories"
    created = integer(require(cleanup, "created", p), p + ".created", 1)
    removed = integer(require(cleanup, "removed", p), p + ".removed")
    remaining = integer(require(cleanup, "remaining", p), p + ".remaining")
    number(require(cleanup, "settle_seconds", p), p + ".settle_seconds", 0.000001)
    if created != removed + remaining:
        raise EvidenceError("temporary directory counts must satisfy created = removed + remaining")
    return report


def percentile(values, fraction):
    ordered = sorted(values)
    position = (len(ordered) - 1) * fraction
    low, high = int(math.floor(position)), int(math.ceil(position))
    return ordered[low] if low == high else (
        ordered[low] + (ordered[high] - ordered[low]) * (position - low)
    )


def delta(before, after):
    return {
        "absolute": after - before,
        "relative_percent": None if before == 0 else (after - before) / before * 100,
    }


def compare_metric(before, after):
    return {"baseline": before, "candidate": after, "delta": delta(before, after)}


def field_differences(left, right, prefix):
    if isinstance(left, dict) and isinstance(right, dict):
        out = []
        for key in sorted(set(left) | set(right)):
            path = prefix + "." + key
            if key not in left or key not in right:
                out.append(path)
            else:
                out.extend(field_differences(left[key], right[key], path))
        return out
    return [] if type(left) is type(right) and left == right else [prefix]


def compare_reports(baseline, candidate):
    baseline, candidate = validate(baseline, "baseline"), validate(candidate, "candidate")
    # The Local runtime must remain on the same release line, but its contents
    # change with the merged Worker/Engine implementation. Keep the digests as
    # provenance without treating them as environment mismatches.
    baseline_environment = {
        key: value for key, value in baseline["environment"].items()
        if key != "local_runtime_sha256"
    }
    candidate_environment = {
        key: value for key, value in candidate["environment"].items()
        if key != "local_runtime_sha256"
    }
    mismatches = (
        field_differences(baseline_environment, candidate_environment, "environment")
        + field_differences(baseline["workload"], candidate["workload"], "workload")
        + field_differences(baseline["resource_sampling"], candidate["resource_sampling"], "resource_sampling")
    )
    if mismatches:
        raise EvidenceError("Runs are not comparable; metadata differs: " + ", ".join(mismatches))

    duration = baseline["workload"]["measurement_seconds"]
    operations = {}
    for name in OPERATIONS:
        left, right = baseline["operations"][name], candidate["operations"][name]
        left_latency, right_latency = left["latency_ms"], right["latency_ms"]
        operations[name] = {
            "attempts": {
                "baseline": {k: left[k] for k in ("attempted", "successful", "errors", "rejected", "cancelled")},
                "candidate": {k: right[k] for k in ("attempted", "successful", "errors", "rejected", "cancelled")},
            },
            "latency_ms": {
                key: compare_metric(percentile(left_latency, p), percentile(right_latency, p))
                for key, p in (("p50", 0.50), ("p95", 0.95))
            },
            "successful_throughput_per_second": compare_metric(
                left["successful"] / duration, right["successful"] / duration
            ),
            "error_rate_percent": compare_metric(
                left["errors"] / left["attempted"] * 100,
                right["errors"] / right["attempted"] * 100,
            ),
            "rejected_rate_percent": compare_metric(
                left["rejected"] / left["attempted"] * 100,
                right["rejected"] / right["attempted"] * 100,
            ),
        }

    resources = {}
    for key in ("cpu_percent", "rss_mib", "jvm_heap_used_mib"):
        left = samples(baseline["resources"][key], "baseline.resources." + key)
        right = samples(candidate["resources"][key], "candidate.resources." + key)
        def summarize(values, metric):
            if metric == "mean":
                return sum(values) / len(values)
            if metric == "p95":
                return percentile(values, 0.95)
            return max(values)

        resources[key] = {
            "sample_count": {"baseline": len(left), "candidate": len(right)},
        }
        resources[key].update({
            metric: compare_metric(
                summarize(left, metric),
                summarize(right, metric),
            )
            for metric in ("mean", "p95", "max")
        })

    cancellations = {}
    for key in ("requested", "acknowledged", "timed_out", "unresolved"):
        cancellations[key] = {
            "baseline": baseline["cancellation"][key],
            "candidate": candidate["cancellation"][key],
        }
    left_cancel_latency = baseline["cancellation"]["latency_ms"]
    right_cancel_latency = candidate["cancellation"]["latency_ms"]
    cancellations["latency_ms"] = {
        "sample_count": {
            "baseline": len(left_cancel_latency),
            "candidate": len(right_cancel_latency),
        },
        "p50": (
            compare_metric(
                percentile(left_cancel_latency, 0.50),
                percentile(right_cancel_latency, 0.50),
            )
            if left_cancel_latency and right_cancel_latency else None
        ),
        "p95": (
            compare_metric(
                percentile(left_cancel_latency, 0.95),
                percentile(right_cancel_latency, 0.95),
            )
            if left_cancel_latency and right_cancel_latency else None
        ),
    }
    budget_ms = baseline["workload"]["cancellation_timeout_seconds"] * 1000
    cancellations["over_timeout_budget"] = {
        "budget_ms": budget_ms,
        "baseline": sum(x > budget_ms for x in baseline["cancellation"]["latency_ms"]),
        "candidate": sum(x > budget_ms for x in candidate["cancellation"]["latency_ms"]),
    }

    cleanup = {
        key: {
            "baseline": baseline["temporary_directories"][key],
            "candidate": candidate["temporary_directories"][key],
        }
        for key in ("created", "removed", "remaining", "settle_seconds")
    }
    cleanup["remaining_delta"] = (
        candidate["temporary_directories"]["remaining"]
        - baseline["temporary_directories"]["remaining"]
    )
    return {
        "schema_version": 1,
        "release_gate_decision": "REVIEW_REQUIRED",
        "decision_note": "A release owner must assess regressions and deployment smoke evidence.",
        "runs": {
            role: {
                "run_id": report["run"]["run_id"],
                "captured_at": report["run"]["captured_at"],
                "version": report["software"]["version"],
                "commit_sha": report["software"]["commit_sha"],
                "artifact_sha256": report["software"]["artifact_sha256"],
                "local_runtime_sha256": report["environment"]["local_runtime_sha256"],
            }
            for role, report in (("baseline", baseline), ("candidate", candidate))
        },
        "metadata_match": {
            "environment": True,
            "workload": True,
            "resource_sampling": True,
        },
        "matched_metadata": {
            "environment": baseline_environment,
            "workload": baseline["workload"],
            "resource_sampling": baseline["resource_sampling"],
        },
        "operations": operations,
        "resources": resources,
        "cancellation": cancellations,
        "temporary_directories": cleanup,
    }


def read_report(path):
    try:
        with Path(path).open("r", encoding="utf-8") as stream:
            return json.load(stream)
    except (OSError, ValueError) as exc:
        raise EvidenceError("Cannot read JSON evidence {}: {}".format(path, exc))


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", required=True, help="4.6.1 baseline JSON")
    parser.add_argument("--candidate", required=True, help="merged #436 candidate JSON")
    parser.add_argument("--output", help="write comparison JSON to this path")
    args = parser.parse_args(argv)
    try:
        result = compare_reports(read_report(args.baseline), read_report(args.candidate))
        rendered = json.dumps(result, indent=2, sort_keys=True) + "\n"
        if args.output:
            Path(args.output).write_text(rendered, encoding="utf-8")
        else:
            sys.stdout.write(rendered)
    except (EvidenceError, OSError) as exc:
        print("error: {}".format(exc), file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
