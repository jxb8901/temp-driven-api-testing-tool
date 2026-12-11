#!/usr/bin/env python3
"""Fail-closed preparation for an ATT #466 disposable M0-to-candidate upgrade."""

import base64
import hashlib
import json
import os
import pathlib
import re
import shutil
import socket
import subprocess
import sys
import tarfile
import tempfile
import zipfile
import xml.etree.ElementTree as ET

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from importlib.machinery import SourceFileLoader
fixture_safety = SourceFileLoader("fixture_safety", str(HERE / "fixture-safety.py")).load_module()

M0 = "780a422c1a2fa3399a790aa7f3de912312cb35c5"
WAR_REL = pathlib.Path("att-server/target/att-server-4.6.2.war")
LOCAL_REL = pathlib.Path("att-dist/target/att-4.6.2-local.tar.gz")
FIXTURE_WAR_REL = pathlib.Path("tomcat/webapps/tools#att.war")
FIXTURE_LOCAL_REL = pathlib.Path("att/lib/att-local-4.6.2.jar")
SERVER_XML_REL = pathlib.Path("tomcat/conf/server.xml")


def fail(message):
    raise ValueError(message)


def git(repo, *args):
    return subprocess.check_output(["git", "-C", str(repo), *args], text=True).strip()


def under_or_equal(parent, child):
    return parent == child or parent in child.parents


def validate_disjoint(paths):
    values = list(paths.items())
    for index, (left_name, left) in enumerate(values):
        for right_name, right in values[index + 1:]:
            if under_or_equal(left, right) or under_or_equal(right, left):
                fail(f"{left_name} and {right_name} must not overlap.")


def check_clean_checkout(path, label):
    if git(path, "status", "--porcelain", "--untracked-files=no"):
        fail(f"The {label} checkout has tracked changes; use a clean isolated checkout.")


def tomcat_ports_available(server_xml):
    try:
        server = ET.parse(server_xml)
        service = server.find("Service")
        if service is None:
            return False
        connectors = [item for item in service.findall("Connector")
                      if item.get("protocol") == "HTTP/1.1" and int(item.get("port", "0")) > 0]
        if not connectors:
            return False
        for connector in connectors:
            port = int(connector.get("port", "0"))
            address = connector.get("address") or "127.0.0.1"
            try:
                with socket.socket() as listener:
                    listener.bind(("127.0.0.1" if address in ("0.0.0.0", "*", "::") else address, port))
            except OSError:
                return False
        return True
    except (OSError, ValueError, ET.ParseError):
        return False


def require_stopped_fixture(state, marker):
    if marker.get("tomcat", {}).get("status") != "stopped" or marker.get("tomcat", {}).get("pid"):
        fail("Fixture marker says Tomcat may still be running.")
    if not tomcat_ports_available(state / SERVER_XML_REL):
        fail("A configured Tomcat connector is still bound; refusing to mutate this fixture.")


def identity_matches(item, expected_root, expected_relative):
    fields = item.read_text().strip().split("\t")
    if len(fields) != 5 or fields[0] != "att-source-revision-store-v1":
        return False

    def decode(value):
        value += "=" * (-len(value) % 4)
        return base64.urlsafe_b64decode(value).decode()

    return decode(fields[3]) == str(expected_root) and decode(fields[4]) == expected_relative


def revision_state(state):
    package_identities = list((state / "packages").rglob(".*.att-source-revisions-*/identity"))
    config_identities = list(state.glob(".att.att-source-revisions-*/identity"))
    package = any(identity_matches(item, state / "packages/default", "null") for item in package_identities)
    central = any(identity_matches(item, state / "att", "config/config.yaml") for item in config_identities)
    if not package or not central:
        fail("The disposable M0 fixture lacks the expected Package and Central Runtime Config revision identities.")
    active = []
    for identity in sorted(package_identities + config_identities):
        store = identity.parent
        pointer = store / "active"
        if pointer.is_symlink() or not pointer.is_file():
            fail("A disposable source revision store has no safe active pointer file.")
        fields = pointer.read_text().strip().split("\t")
        if len(fields) == 5 and fields[0] == "att-source-revision-pointer-v2":
            tree_digest = fields[4]
            if not re.fullmatch(r"[a-f0-9]{64}", tree_digest):
                fail("A disposable active source revision pointer has an invalid tree digest.")
        elif len(fields) == 4 and fields[0] == "att-source-revision-pointer-v1":
            tree_digest = None
        else:
            fail("A disposable active source revision pointer is malformed.")
        revision_id, source_revision, transaction_id = fields[1:4]
        if not re.fullmatch(r"R[A-F0-9]{32}", revision_id):
            fail("A disposable active source revision pointer has an invalid revision ID.")
        if source_revision != "-" and not re.fullmatch(r"[a-f0-9]{64}", source_revision):
            fail("A disposable active source revision pointer has an invalid source revision.")
        if transaction_id != "-" and not re.fullmatch(r"T[A-F0-9]{32}", transaction_id):
            fail("A disposable active source revision pointer has an invalid transaction ID.")
        revision = store / "revisions" / revision_id
        if revision.is_symlink() or not revision.is_dir():
            fail("A disposable active source revision snapshot is missing or unsafe.")
        active.append({
            "fixtureRelativePath": pointer.relative_to(state).as_posix(),
            "sha256": hashlib.sha256(pointer.read_bytes()).hexdigest(),
            "revisionId": revision_id,
            "sourceRevision": source_revision,
            "transactionId": transaction_id,
            "treeDigest": tree_digest,
        })
    if not active:
        fail("The disposable M0 fixture has no active source revision pointers.")
    identities = []
    for item in sorted(package_identities + config_identities):
        if item.is_file() and not item.is_symlink():
            identities.append({
                "fixtureRelativePath": item.relative_to(state).as_posix(),
                "sha256": hashlib.sha256(item.read_bytes()).hexdigest(),
            })
    return {"identityFiles": identities, "activePointers": active}


def load_candidate_artifacts(candidate):
    war = candidate / WAR_REL
    archive_path = candidate / LOCAL_REL
    if not war.is_file() or not archive_path.is_file():
        fail("Build the candidate WAR and matching Local archive before upgrade preparation.")
    try:
        with zipfile.ZipFile(war) as archive:
            if archive.testzip() is not None:
                fail("Candidate WAR failed ZIP integrity validation.")
            war_bytes = war.read_bytes()
        with tarfile.open(archive_path, "r:gz") as archive:
            matches = [entry for entry in archive.getmembers()
                       if entry.isfile() and pathlib.PurePosixPath(entry.name).parts
                       == ("att-4.6.2-local", "lib", "att-local-4.6.2.jar")]
            if len(matches) != 1 or matches[0].size > 256 * 1024 * 1024:
                fail("Candidate Local archive must have one bounded version-matched runtime JAR.")
            with archive.extractfile(matches[0]) as source:
                local_bytes = source.read()
    except (OSError, zipfile.BadZipFile, tarfile.TarError) as failure:
        fail("Candidate WAR or Local archive is unreadable.")
    return war_bytes, local_bytes


def validate_inputs(candidate_arg, m0_arg, state_arg, port_arg, evidence_arg, tomcat_arg):
    try:
        candidate = pathlib.Path(candidate_arg).resolve(strict=True)
        m0 = pathlib.Path(m0_arg).resolve(strict=True)
        state = pathlib.Path(state_arg).resolve(strict=True)
        tomcat_home = pathlib.Path(tomcat_arg).resolve(strict=True)
        evidence = pathlib.Path(evidence_arg).resolve()
        port = int(port_arg)
    except (OSError, ValueError) as failure:
        fail("Candidate, M0, fixture, Tomcat, evidence and port inputs are required.")
    if not (1024 <= port <= 65535):
        fail("Use a nonprivileged loopback port.")
    if evidence.exists() or not evidence.parent.is_dir():
        fail("Evidence must be a new, nonexistent directory under an existing parent.")
    paths = {"M0 checkout": m0, "candidate checkout": candidate, "fixture state": state,
             "evidence": evidence, "Tomcat installation": tomcat_home}
    validate_disjoint(paths)
    if not (candidate / ".git").exists() or not (m0 / ".git").exists():
        fail("Both revision inputs must be isolated Git checkouts.")
    if git(m0, "rev-parse", "HEAD") != M0:
        fail("M0 checkout is not the pinned 4.7.0 baseline.")
    check_clean_checkout(m0, "M0")
    check_clean_checkout(candidate, "candidate")
    candidate_head = git(candidate, "rev-parse", "HEAD")
    try:
        subprocess.check_call(["git", "-C", str(candidate), "merge-base", "--is-ancestor", M0, "HEAD"],
                              stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    except subprocess.CalledProcessError:
        fail("Candidate does not descend from the pinned M0 revision.")
    marker = fixture_safety.read_marker(state)
    if marker.get("baselineCommit") != M0:
        fail("Fixture marker does not name the exact M0 revision.")
    require_stopped_fixture(state, marker)
    required = [
        state / "data/db/att-server.mv.db", state / "studio.jsonl", state / "tomcat.log",
        state / "server.yaml", state / SERVER_XML_REL, state / FIXTURE_WAR_REL,
        state / FIXTURE_LOCAL_REL, state / "source-history-before.json", state / "pending-record.json",
        tomcat_home / "bin/catalina.sh",
    ]
    if not all(item.is_file() for item in required):
        fail("The stopped M0 fixture is incomplete; run the supported stock operational smoke first.")
    config_text = (state / "server.yaml").read_text()
    for expected in (str(state / "data"), str(state / "packages"), str(state / "att/config/config.yaml")):
        if expected not in config_text:
            fail("The fixture Server configuration does not point to this disposable state.")
    if not (state / "data/db/att-server.mv.db").is_file():
        fail("The fixture database is missing.")
    try:
        history = json.loads((state / "source-history-before.json").read_text())
        pending = json.loads((state / "pending-record.json").read_text())
    except (OSError, ValueError):
        fail("The M0 fixture lacks a valid synthetic source-history and pending-draft seed.")
    if (not isinstance(history.get("items"), list) or not history["items"]
            or pending.get("schema") != "att-466-pending-source-record/v1"
            or pending.get("fixtureId") != marker.get("fixtureId")
            or not isinstance(pending.get("changeSetId"), str)
            or not pending["changeSetId"].startswith("C")
            or not isinstance(pending.get("contentSha256"), str)
            or not any(item.get("transactionId") == pending.get("publishedHistoryRecord", {}).get("transactionId")
                       for item in history["items"])):
        fail("The populated M0 history/draft fixture does not match this disposable fixture marker.")
    pending_file = pending.get("operationPath")
    if (not isinstance(pending_file, str) or pending_file.startswith("/") or ".." in pathlib.PurePosixPath(pending_file).parts
            or (state / "packages/payments" / pending_file).exists()):
        fail("The pending synthetic draft is unsafe or already published in the M0 fixture.")
    try:
        server = ET.parse(state / SERVER_XML_REL)
    except (OSError, ET.ParseError):
        fail("The fixture Tomcat server.xml is invalid.")
    package_identity = revision_state(state)
    war_bytes, local_bytes = load_candidate_artifacts(candidate)
    try:
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", port))
    except OSError:
        fail("The selected loopback port is unavailable.")
    service = server.find("Service")
    if service is None:
        fail("Fixture Tomcat server.xml has no Service to stage.")
    for connector in list(service.findall("Connector")):
        if connector.get("protocol") != "HTTP/1.1":
            service.remove(connector)
        else:
            connector.set("address", "127.0.0.1")
            connector.set("port", str(port))
    staged_config = ET.tostring(server.getroot(), encoding="utf-8", xml_declaration=True)
    return {
        "candidate": candidate, "candidateHead": candidate_head, "m0": m0, "state": state,
        "evidence": evidence, "tomcatHome": tomcat_home, "port": port, "marker": marker,
        "warBytes": war_bytes, "localBytes": local_bytes, "stagedServerXml": staged_config,
        "sourceIdentityState": package_identity,
    }


def atomic_write(path, content):
    path = pathlib.Path(path)
    fd, temporary = tempfile.mkstemp(prefix="." + path.name + ".att466-", dir=path.parent)
    try:
        with os.fdopen(fd, "wb") as output:
            output.write(content)
            output.flush()
            os.fsync(output.fileno())
        os.replace(temporary, path)
    except BaseException:
        try:
            os.unlink(temporary)
        except FileNotFoundError:
            pass
        raise


def prepare(values):
    state, evidence = values["state"], values["evidence"]
    evidence.mkdir(mode=0o700)
    backup = evidence / "m0-before-upgrade"
    shutil.copytree(state, backup, symlinks=False)
    manifest = {
        "schema": "att-466-upgrade-input/v1",
        "fixtureId": values["marker"]["fixtureId"],
        "m0Commit": M0,
        "candidateCommit": values["candidateHead"],
        "candidateWarSha256": hashlib.sha256(values["warBytes"]).hexdigest(),
        "candidateLocalJarSha256": hashlib.sha256(values["localBytes"]).hexdigest(),
        "priorDatabaseSha256": hashlib.sha256((backup / "data/db/att-server.mv.db").read_bytes()).hexdigest(),
        "sourceRevisionStore": values["sourceIdentityState"],
        "fixtureStateBackedUp": True,
        "port": values["port"],
        "recoveryCommand": "python3 tools/ui-acceptance/issue-466/recover-existing-upgrade.py FIXTURE_STATE EVIDENCE_DIR",
    }
    (evidence / "upgrade-input.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n")
    target_war = state / FIXTURE_WAR_REL
    target_local = state / FIXTURE_LOCAL_REL
    target_xml = state / SERVER_XML_REL
    journal = {"schema": "att-466-upgrade-journal/v1", "fixtureId": values["marker"]["fixtureId"],
               "phase": "staged", "recovery": "available"}
    (evidence / "upgrade-journal.json").write_text(json.dumps(journal, indent=2, sort_keys=True) + "\n")
    try:
        atomic_write(target_war, values["warBytes"])
        atomic_write(target_local, values["localBytes"])
        atomic_write(target_xml, values["stagedServerXml"])
        marker = dict(values["marker"])
        marker["upgradedToCommit"] = values["candidateHead"]
        fixture_safety.write_marker(state, marker)
        journal["phase"] = "artifacts-replaced"
        (evidence / "upgrade-journal.json").write_text(json.dumps(journal, indent=2, sort_keys=True) + "\n")
    except BaseException:
        restore_state(state, backup, values["marker"]["fixtureId"])
        journal["phase"] = "automatic-recovery-completed"
        (evidence / "upgrade-journal.json").write_text(json.dumps(journal, indent=2, sort_keys=True) + "\n")
        raise
    return state


def restore_state(state, backup, fixture_id):
    marker = fixture_safety.read_marker(state)
    if marker.get("fixtureId") != fixture_id or marker.get("tomcat", {}).get("status") != "stopped":
        fail("Recovery requires the matching stopped disposable fixture.")
    require_stopped_fixture(state, marker)
    backup = pathlib.Path(backup).resolve(strict=True)
    if not (backup / fixture_safety.MARKER).is_file() or not (backup / "data/db/att-server.mv.db").is_file():
        fail("Recovery backup is incomplete.")
    incoming = state.parent / (state.name + ".att466-recovery-" + fixture_id)
    failed = state.parent / (state.name + ".att466-failed-" + fixture_id)
    if incoming.exists() or failed.exists():
        fail("Recovery staging path already exists; inspect the fixture before retrying.")
    shutil.copytree(backup, incoming, symlinks=False)
    try:
        os.replace(state, failed)
        try:
            os.replace(incoming, state)
        except BaseException:
            os.replace(failed, state)
            raise
    except BaseException:
        if incoming.exists():
            shutil.rmtree(incoming)
        raise
    return failed


def main():
    if len(sys.argv) != 7:
        raise SystemExit("Usage: prepare-existing-upgrade.py CANDIDATE M0_CHECKOUT FIXTURE_STATE PORT EVIDENCE_DIR TOMCAT_HOME")
    try:
        values = validate_inputs(*sys.argv[1:])
        print(prepare(values))
    except (ValueError, OSError, subprocess.CalledProcessError) as failure:
        raise SystemExit(str(failure))


if __name__ == "__main__":
    main()
