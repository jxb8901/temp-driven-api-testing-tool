import base64
import hashlib
import importlib.machinery
import json
import pathlib
import shutil
import tarfile
import tempfile
import unittest
import zipfile

HERE = pathlib.Path(__file__).resolve().parent
upgrade = importlib.machinery.SourceFileLoader(
    "upgrade_harness", str(HERE / "prepare-existing-upgrade.py")).load_module()


def encode(value):
    return base64.urlsafe_b64encode(value.encode()).decode().rstrip("=")


def tree_digest(path):
    digest = hashlib.sha256()
    for item in sorted(path.rglob("*")):
        if item.is_file() and not item.is_symlink():
            digest.update(item.relative_to(path).as_posix().encode())
            digest.update(item.read_bytes())
    return digest.hexdigest()


class AllowTestBind:
    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False

    def bind(self, _address):
        return None


class UpgradeHarnessTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="att466-upgrade-harness-")
        self.root = pathlib.Path(self.temp.name).resolve()
        self.m0 = self.root / "m0"
        self.candidate = self.root / "candidate"
        self.state = self.root / "fixture-state"
        self.evidence = self.root / "evidence"
        self.tomcat = self.root / "tomcat-home"
        for path in (self.m0, self.candidate, self.state, self.tomcat):
            path.mkdir()
        (self.m0 / ".git").mkdir()
        (self.candidate / ".git").mkdir()
        (self.tomcat / "bin").mkdir()
        (self.tomcat / "bin/catalina.sh").write_text("#!/bin/sh\n")
        self.port = 24688
        self.original_socket_factory = upgrade.socket.socket
        upgrade.socket.socket = lambda *args, **kwargs: AllowTestBind()
        self._write_candidate_artifacts()
        self._write_fixture()
        self.original_git = upgrade.git
        self.original_check_call = upgrade.subprocess.check_call
        def fake_git(repo, *args):
            if args[:1] == ("status",):
                return ""
            if args[:2] == ("rev-parse", "HEAD"):
                return upgrade.M0 if pathlib.Path(repo).resolve() == self.m0.resolve() else "candidate-head"
            return ""
        upgrade.git = fake_git
        upgrade.subprocess.check_call = lambda *args, **kwargs: 0

    def tearDown(self):
        upgrade.git = self.original_git
        upgrade.subprocess.check_call = self.original_check_call
        upgrade.socket.socket = self.original_socket_factory
        self.temp.cleanup()

    def _write_candidate_artifacts(self, valid=True):
        war = self.candidate / upgrade.WAR_REL
        war.parent.mkdir(parents=True, exist_ok=True)
        if valid:
            with zipfile.ZipFile(war, "w") as archive:
                archive.writestr("WEB-INF/web.xml", "<web-app/>")
        else:
            war.write_bytes(b"not a zip")
        local = self.candidate / upgrade.LOCAL_REL
        local.parent.mkdir(parents=True, exist_ok=True)
        with tarfile.open(local, "w:gz") as archive:
            jar = self.root / "runtime.jar"
            jar.write_bytes(b"fixture jar")
            info = archive.gettarinfo(str(jar), arcname="att-4.6.2-local/lib/att-local-4.6.2.jar")
            with jar.open("rb") as contents:
                archive.addfile(info, contents)

    def _write_fixture(self):
        for relative in (
            "data/db", "packages/default/.default.att-source-revisions-fixture/revisions",
            ".att.att-source-revisions-fixture/revisions",
            "tomcat/conf", "tomcat/webapps", "att/lib", "att/config",
        ):
            (self.state / relative).mkdir(parents=True, exist_ok=True)
        (self.state / "data/db/att-server.mv.db").write_bytes(b"db")
        (self.state / "studio.jsonl").write_text("{}\n")
        (self.state / "tomcat.log").write_text("stopped\n")
        history_record = {
            "transactionId": "T" + "1" * 32,
            "action": "SOURCE_PUBLISH",
            "outcome": "COMMITTED",
            "beforeRevision": "a" * 64,
            "afterRevision": "b" * 64,
            "beforeSnapshotId": "S" + "1" * 32,
            "afterSnapshotId": "S" + "2" * 32,
            "changedResources": ["tools/demo/att466-publication-history.md"],
        }
        (self.state / "source-history-before.json").write_text(json.dumps({"items": [history_record]}))
        (self.state / "pending-record.json").write_text(json.dumps({
            "schema": "att-466-pending-source-record/v1",
            "fixtureId": "fixture-123",
            "changeSetId": "C" + "3" * 32,
            "operationPath": "tools/demo/att466-unpublished-draft.md",
            "contentSha256": "c" * 64,
            "publishedHistoryRecord": history_record,
        }))
        (self.state / "server.yaml").write_text(
            f"dataDir: {self.state / 'data'}\npackages: {self.state / 'packages'}\nruntimeConfigPath: {self.state / 'att/config/config.yaml'}\n")
        (self.state / "att/config/config.yaml").write_text("fixture: true\n")
        (self.state / upgrade.SERVER_XML_REL).write_text(
            f'<Server port="-1"><Service><Connector protocol="HTTP/1.1" address="127.0.0.1" port="{self.port}"/></Service></Server>')
        (self.state / upgrade.FIXTURE_WAR_REL).write_bytes(b"baseline war")
        (self.state / upgrade.FIXTURE_LOCAL_REL).write_bytes(b"baseline jar")
        for relative, root, logical in (
            ("packages/default/.default.att-source-revisions-fixture/identity", self.state / "packages/default", "null"),
            (".att.att-source-revisions-fixture/identity", self.state / "att", "config/config.yaml"),
        ):
            fields = ["att-source-revision-store-v1", "fixture", "fixture", encode(str(root)), encode(logical)]
            (self.state / relative).write_text("\t".join(fields) + "\n")
        for store_relative, revision_id, source_revision, transaction_id, payload in (
            ("packages/default/.default.att-source-revisions-fixture", "R" + "1" * 32, "-", "-", "package fixture\n"),
            (".att.att-source-revisions-fixture", "R" + "2" * 32, "a" * 64, "-", "central fixture\n"),
        ):
            store = self.state / store_relative
            revision = store / "revisions" / revision_id
            revision.mkdir(parents=True)
            (revision / "fixture.txt").write_text(payload)
            tree_digest_value = "b" * 64
            pointer = ["att-source-revision-pointer-v2", revision_id, source_revision, transaction_id, tree_digest_value]
            (store / "active").write_text("\t".join(pointer) + "\n")
        (self.state / upgrade.fixture_safety.MARKER).write_text(json.dumps({
            "schema": upgrade.fixture_safety.SCHEMA,
            "disposable": True,
            "fixtureId": "fixture-123",
            "baselineCommit": upgrade.M0,
            "tomcat": {"status": "stopped"},
        }))

    def args(self):
        return (self.candidate, self.m0, self.state, str(self.port), self.evidence, self.tomcat)

    def test_valid_preflight_is_read_only_until_prepare(self):
        before = tree_digest(self.state)
        values = upgrade.validate_inputs(*self.args())
        self.assertEqual(before, tree_digest(self.state))
        self.assertFalse(self.evidence.exists())
        self.assertEqual("candidate-head", values["candidateHead"])

    def test_overlap_rejected_before_fixture_or_evidence_mutation(self):
        before = tree_digest(self.state)
        with self.assertRaisesRegex(ValueError, "must not overlap"):
            upgrade.validate_inputs(self.candidate, self.m0, self.state, str(self.port),
                                    self.state / "evidence", self.tomcat)
        self.assertEqual(before, tree_digest(self.state))

    def test_running_fixture_rejected_without_creating_evidence(self):
        marker_path = self.state / upgrade.fixture_safety.MARKER
        marker = json.loads(marker_path.read_text())
        marker["tomcat"] = {"status": "running", "pid": 999999}
        marker_path.write_text(json.dumps(marker))
        before = tree_digest(self.state)
        with self.assertRaisesRegex(ValueError, "Tomcat may still be running"):
            upgrade.validate_inputs(*self.args())
        self.assertEqual(before, tree_digest(self.state))
        self.assertFalse(self.evidence.exists())

    def test_bad_candidate_war_rejected_before_fixture_or_evidence_mutation(self):
        self._write_candidate_artifacts(valid=False)
        before = tree_digest(self.state)
        with self.assertRaisesRegex(ValueError, "WAR or Local archive is unreadable"):
            upgrade.validate_inputs(*self.args())
        self.assertEqual(before, tree_digest(self.state))
        self.assertFalse(self.evidence.exists())

    def test_missing_disposable_marker_rejected_without_mutation(self):
        (self.state / upgrade.fixture_safety.MARKER).unlink()
        before = tree_digest(self.state)
        with self.assertRaisesRegex(SystemExit, "marker is missing"):
            upgrade.validate_inputs(*self.args())
        self.assertEqual(before, tree_digest(self.state))
        self.assertFalse(self.evidence.exists())

    def test_malformed_active_pointer_rejected_without_mutation(self):
        pointer = self.state / "packages/default/.default.att-source-revisions-fixture/active"
        pointer.write_text("not-a-source-revision-pointer\n")
        before = tree_digest(self.state)
        with self.assertRaisesRegex(ValueError, "active source revision pointer is malformed"):
            upgrade.validate_inputs(*self.args())
        self.assertEqual(before, tree_digest(self.state))
        self.assertFalse(self.evidence.exists())

    def test_staged_artifacts_have_full_state_recovery(self):
        before_war = (self.state / upgrade.FIXTURE_WAR_REL).read_bytes()
        before_jar = (self.state / upgrade.FIXTURE_LOCAL_REL).read_bytes()
        before_xml = (self.state / upgrade.SERVER_XML_REL).read_bytes()
        values = upgrade.validate_inputs(*self.args())
        upgrade.prepare(values)
        self.assertNotEqual(before_war, (self.state / upgrade.FIXTURE_WAR_REL).read_bytes())
        self.assertNotEqual(before_jar, (self.state / upgrade.FIXTURE_LOCAL_REL).read_bytes())
        failed = upgrade.restore_state(self.state, self.evidence / "m0-before-upgrade", "fixture-123")
        self.assertEqual(before_war, (self.state / upgrade.FIXTURE_WAR_REL).read_bytes())
        self.assertEqual(before_jar, (self.state / upgrade.FIXTURE_LOCAL_REL).read_bytes())
        self.assertEqual(before_xml, (self.state / upgrade.SERVER_XML_REL).read_bytes())
        self.assertTrue(failed.is_dir())


if __name__ == "__main__":
    unittest.main(verbosity=2)
