#!/usr/bin/env python3
"""Create a deterministic, read-only manifest of source-related filesystem state."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import stat
from pathlib import Path
from typing import Iterable


def _kind(mode: int) -> str:
    if stat.S_ISLNK(mode):
        return "symlink"
    if stat.S_ISDIR(mode):
        return "directory"
    if stat.S_ISREG(mode):
        return "file"
    return "other"


def _absolute(path: Path) -> Path:
    # Normalize dot segments without resolving symlinks.
    return Path(os.path.abspath(os.fspath(path)))


def _record(path: Path, root: Path) -> dict[str, object]:
    relative = "." if path == root else path.relative_to(root).as_posix()
    try:
        metadata = path.lstat()
    except FileNotFoundError:
        return {"path": relative, "kind": "missing"}

    mode = metadata.st_mode
    record: dict[str, object] = {
        "path": relative,
        "kind": _kind(mode),
        "mode": f"{stat.S_IMODE(mode):04o}",
        "executable_bits": f"{stat.S_IMODE(mode) & 0o111:03o}",
    }
    if stat.S_ISLNK(mode):
        record["target"] = os.readlink(path)
    elif stat.S_ISREG(mode):
        digest = hashlib.sha256()
        with path.open("rb") as source:
            for block in iter(lambda: source.read(1024 * 1024), b""):
                digest.update(block)
        after = path.lstat()
        if (metadata.st_dev, metadata.st_ino, metadata.st_size, metadata.st_mtime_ns,
                stat.S_IMODE(metadata.st_mode)) != (
                after.st_dev, after.st_ino, after.st_size, after.st_mtime_ns,
                stat.S_IMODE(after.st_mode)):
            raise RuntimeError(f"file changed while hashing: {path}")
        record["bytes"] = metadata.st_size
        record["sha256"] = digest.hexdigest()
    return record


def snapshot_tree(root: Path) -> list[dict[str, object]]:
    """List one tree without following symlinks, recording lstat modes and targets."""
    root = _absolute(root)
    if root.is_symlink():
        raise ValueError(f"Refusing symbolic link as a scan root: {root}")
    records: list[dict[str, object]] = []
    pending = [root]
    while pending:
        current = pending.pop()
        record = _record(current, root)
        records.append(record)
        if record["kind"] != "directory":
            continue
        try:
            children = sorted(current.iterdir(), key=lambda item: item.name)
        except FileNotFoundError:
            continue
        for child in reversed(children):
            # lstat determines whether a child is a directory; links are recorded only.
            child_mode = child.lstat().st_mode
            if stat.S_ISDIR(child_mode):
                pending.append(child)
            else:
                records.append(_record(child, root))
    records.sort(key=lambda entry: str(entry["path"]))
    return records


def build_manifest(categories: dict[str, Iterable[Path]]) -> dict[str, object]:
    result: dict[str, object] = {"format": 1, "categories": {}}
    category_result: dict[str, object] = {}
    for name, roots in sorted(categories.items()):
        unique = sorted({_absolute(Path(root)) for root in roots}, key=os.fspath)
        root_results = []
        for root in unique:
            entries = snapshot_tree(root)
            files = [entry for entry in entries if entry["kind"] == "file"]
            root_results.append({
                "root": os.fspath(root),
                "entries": entries,
                "entry_count": len(entries),
                "directory_count": sum(entry["kind"] == "directory" for entry in entries),
                "file_count": len(files),
                "file_bytes": sum(int(entry["bytes"]) for entry in files),
            })
        category_result[name] = root_results
    result["categories"] = category_result
    return result


def diff_manifests(before: dict[str, object], after: dict[str, object]) -> list[dict[str, str]]:
    """Return added, removed, or changed entries keyed by category/root/path."""
    def index(manifest: dict[str, object]) -> dict[tuple[str, str, str], str]:
        indexed: dict[tuple[str, str, str], str] = {}
        categories = manifest.get("categories", {})
        if not isinstance(categories, dict):
            return indexed
        for category, roots in categories.items():
            if not isinstance(roots, list):
                continue
            for root_data in roots:
                if not isinstance(root_data, dict):
                    continue
                root = str(root_data.get("root", ""))
                entries = root_data.get("entries", [])
                if not isinstance(entries, list):
                    continue
                for entry in entries:
                    if isinstance(entry, dict):
                        key = (str(category), root, str(entry.get("path", "")))
                        indexed[key] = json.dumps(entry, sort_keys=True)
        return indexed

    old, new = index(before), index(after)
    changes = []
    for key in sorted(old.keys() | new.keys()):
        state = "added" if key not in old else "removed" if key not in new else "changed"
        if key not in old or key not in new or old[key] != new[key]:
            changes.append({"change": state, "category": key[0], "root": key[1], "path": key[2]})
    return changes


def _source_revision_roots(root: Path) -> list[Path]:
    root = _absolute(root)
    prefix = f".{root.name}.att-source-revisions-"
    return sorted((entry for entry in root.parent.iterdir() if entry.name.startswith(prefix)), key=os.fspath)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--package-root", type=Path, required=True)
    parser.add_argument("--registered-config-root", type=Path, required=True,
                        help="Exact Config root reported by the running candidate's registry")
    parser.add_argument("--data-dir", type=Path, required=True)
    parser.add_argument("--managed-source-root", type=Path, required=True,
                        help="Resolved managed-source root from candidate runtime configuration")
    parser.add_argument("--managed-staging-root", type=Path, required=True,
                        help="Resolved managed staging root from candidate runtime configuration")
    parser.add_argument("--managed-metadata-root", type=Path, required=True,
                        help="Resolved manifest/ownership metadata root from candidate runtime configuration")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()

    package = _absolute(args.package_root)
    config = _absolute(args.registered_config_root)
    data = _absolute(args.data_dir)
    output = _absolute(args.output)
    scanned_roots = [package, config, data, _absolute(args.managed_source_root),
                     _absolute(args.managed_staging_root), _absolute(args.managed_metadata_root)]
    if not package.is_dir() or not config.is_dir():
        parser.error("Package and registered Config directories must exist")
    if any(root.is_symlink() for root in scanned_roots):
        parser.error("A scan root cannot be a symbolic link")
    revisions = _source_revision_roots(package) + _source_revision_roots(config)
    destination = output.resolve()
    if any(_is_within(output, root) or _is_within(destination, root.resolve())
           for root in scanned_roots + revisions):
        parser.error("--output must be outside every source/data root being scanned")

    categories = {
        "package_live": [package],
        "registered_config_live": [config],
        "source_revision_store": revisions,
        "publication_history": [data / "package-source-history"],
        "source_transactions": [data / "source-transactions"],
        "legacy_job_source": [data / "job-source-closures"],
        "managed_source": [_absolute(args.managed_source_root)],
        "managed_staging": [_absolute(args.managed_staging_root)],
        "managed_metadata": [_absolute(args.managed_metadata_root)],
    }
    try:
        manifest = build_manifest(categories)
    except ValueError as error:
        parser.error(str(error))
    output.parent.mkdir(parents=True, exist_ok=True)
    try:
        with output.open("x", encoding="utf-8") as stream:
            json.dump(manifest, stream, indent=2, sort_keys=True)
            stream.write("\n")
    except FileExistsError:
        parser.error("--output must be a new evidence file")
    print(json.dumps({
        "output": os.fspath(output),
        "categories": {
            name: [{"root": item["root"], "entries": item["entry_count"],
                    "directories": item["directory_count"], "files": item["file_count"],
                    "bytes": item["file_bytes"]} for item in roots]
            for name, roots in manifest["categories"].items()
        },
    }, sort_keys=True))
    return 0


def _is_within(path: Path, root: Path) -> bool:
    try:
        path.relative_to(root)
        return True
    except ValueError:
        return False


if __name__ == "__main__":
    raise SystemExit(main())
