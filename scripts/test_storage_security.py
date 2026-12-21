"""Offline DG-013 regressions. No Docker daemon, real secrets or network required."""
import json
from pathlib import Path
from subprocess import CompletedProcess, TimeoutExpired
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock, patch

import provision_storage as p
import verify_storage as v


class Responses(unittest.TestCase):
    def setUp(self):
        self.reg = v.Regression(Mock(url="http://127.0.0.1",
                                     credential=Mock(return_value=("dummy-id", "dummy-key"))))

    def read(self, timeout):
        self.reg.request("worker", "GET", "/synthetic", 200, payload="expected", timeout=timeout)

    def test_correctness_failure_is_never_retried(self):
        for response in [(200, b"corrupt"), (403, b""), (404, b""), (503, b"")]:
            with self.subTest(response=response), patch.object(
                    v, "http", side_effect=[response, (200, b"expected")]) as request:
                with self.assertRaises(p.Failure):
                    p.readiness(self.read, "mock")
                self.assertEqual(request.call_count, 1)
                self.assertFalse(self.reg.passed)

    @patch.object(p.time, "sleep")
    def test_transport_attempts_separate_from_checks(self, sleep):
        with patch.object(p.subprocess, "run", side_effect=[
                CompletedProcess([], 52, b"000"), CompletedProcess([], 0, b"expected200")]) as call:
            p.readiness(self.read, "mock")
        self.assertEqual((self.reg.attempts, self.reg.passed["data"]), (2, 1))
        self.assertNotIn("dummy-key", str(call.call_args.args))
        self.assertIn(b"dummy-key", call.call_args.kwargs["input"])
        with self.assertRaises(p.Failure):
            self.read(1)
        self.assertEqual(self.reg.attempts, 2)

    @patch.object(p.time, "sleep")
    def test_retry_budget(self, sleep):
        request = Mock(side_effect=p.TransportFailure("no response"))
        with self.assertRaises(p.TransportFailure):
            p.readiness(request, "mock")
        self.assertEqual(request.call_count, 10)

    def test_partial_transfer_and_process_timeout_fail_closed(self):
        for result in [CompletedProcess([], 56, b"partial200"), TimeoutExpired("curl", 1)]:
            with patch.object(p.subprocess, "run", side_effect=[result]) as call:
                with self.assertRaises((p.Failure, TimeoutExpired)):
                    p.readiness(self.read, "mock")
                self.assertEqual(call.call_count, 1)

    def test_false_positive_envelopes(self):
        for data, status, action in [
            (b"<Other><Code>AccessDenied</Code></Other>", 403, "PUT"),
            (b"<Error><Code>AccessDenied</Code><Code>Denied</Code></Error>", 403, "GET"),
            (b"<Error><Code>SignatureDoesNotMatch</Code></Error>", 403, "PUT"),
            (b"<Error><Code>AccessDenied</Code></Error>", 403, "CreateUser"),
            (b"<Error><Code>AccessDenied</Code></Error>", 404, "GET"),
            (b"<Error><Code>InternalError</Code></Error>", 200, "PUT"),
            (b"unexpected", 204, "DELETE"),
            (b"<FakeListUsersResponse/>", 200, "ListUsers"),
            (b"<Fake><Bucket><Name>docgrid-results</Name></Bucket></Fake>", 200, "ListBuckets"),
            (b"<Other><Key>expected</Key></Other>", 200, "LIST"),
        ]:
            with self.subTest(data=data), self.assertRaises(p.Failure):
                v.validate(data, status, action)

    def test_exact_denials(self):
        v.validate(b"<Error><Code>AccessDenied</Code></Error>", 403, "GET")
        v.validate(b"<Error><Code>NoSuchKey</Code></Error>", 404, "GET")
        v.validate(b'<ErrorResponse xmlns="https://iam.amazonaws.com/doc/2010-05-08/">'
                   b'<Error><Code>AccessDenied</Code></Error></ErrorResponse>', 403, "ListUsers")

    def test_invalid_listing_never_counts(self):
        with patch.object(v, "http", return_value=(200, b"<Fake/>")), self.assertRaises(p.Failure):
            self.reg.request("admin", "GET", "/", 200)
        self.assertFalse(self.reg.passed)

    def test_missing_coverage_fails(self):
        with patch.object(self.reg, "exercise"), self.assertRaises(p.Failure):
            self.reg.matrix(False)


class Credentials(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.storage = p.Storage(Path(temp.name))
        self.storage.keys.mkdir()
        self.path = self.storage.keys / "docgrid-api.json"

    def test_interruption_then_resume(self):
        with patch.object(p.os, "fsync", side_effect=OSError), self.assertRaises(OSError):
            self.storage.credential("api", True)
        self.assertFalse(self.path.exists())
        self.assertFalse(list(self.storage.keys.iterdir()))
        pair = self.storage.credential("api", True)
        self.assertEqual(pair, self.storage.credential("api", True))

    def test_no_clobber(self):
        self.path.write_bytes(b"existing")
        with self.assertRaises(FileExistsError):
            p.publish(self.path, {"new": True})
        with self.assertRaises(p.Failure):
            self.storage.credential("api", True)
        self.assertEqual(self.path.read_bytes(), b"existing")

    def test_foreign_key_cannot_receive_grant(self):
        self.storage.shell = Mock(return_value=json.dumps(dict(
            name="docgrid-api", status="enabled",
            credentials=[dict(status="Active", access_key="foreign")])))
        with patch.object(p, "http") as http, self.assertRaises(p.Failure):
            self.storage.prove("docgrid-api", ("local", "secret"))
        http.assert_not_called()

    def test_wrong_secret_or_wrong_caller(self):
        self.storage.shell = Mock(return_value=json.dumps(dict(
            name="docgrid-api", status="enabled",
            credentials=[dict(status="Active", access_key="local")])))
        self.storage.identity_attempts = 0
        self.storage.url = "http://127.0.0.1"
        wrong = (b'<GetCallerIdentityResponse xmlns="https://sts.amazonaws.com/doc/2011-06-15/">'
                 b'<GetCallerIdentityResult><UserId>someone</UserId><Arn>other</Arn>'
                 b'</GetCallerIdentityResult></GetCallerIdentityResponse>')
        for response in [(403, b""), (200, wrong)]:
            with patch.object(p, "http", return_value=response), self.assertRaises(p.Failure):
                self.storage.prove("docgrid-api", ("local", "secret"))

    def existing(self):
        s = self.storage
        users = {}
        for role in ["admin", *p.ROLES]:
            s.credential(role, True)
            name = p.ADMIN if role == "admin" else "docgrid-" + role
            users[name] = dict(status="enabled", keys=1, policies=[] if role == "api" else [name])
        s.connect = s.users = Mock(return_value=users)
        s.compose, s.shell, s.policies, s.prove = Mock(), Mock(), Mock(), Mock()
        return users

    def test_no_grants_when_proof_fails(self):
        self.existing()
        self.storage.prove.side_effect = [None, p.Failure("foreign")]
        with self.assertRaises(p.Failure):
            self.storage.provision()
        self.storage.policies.assert_not_called()
        self.storage.shell.assert_not_called()

    def test_duplicate_before_grant(self):
        self.existing()
        self.storage.credential = Mock(return_value=("same", "same"))
        with self.assertRaises(p.Failure):
            self.storage.provision()
        self.storage.shell.assert_not_called()
        self.storage.policies.assert_not_called()

    def test_resume_proved_identity_only_once(self):
        users = self.existing()
        def attach(command):
            self.assertEqual(command, "s3.policy.attach -policy docgrid-api -user docgrid-api")
            self.assertEqual(self.storage.prove.call_args.args[0], "docgrid-api")
            users["docgrid-api"]["policies"] = ["docgrid-api"]
        self.storage.shell.side_effect = attach
        self.storage.provision()
        self.storage.provision()
        self.storage.shell.assert_called_once()


class Cleanup(unittest.TestCase):
    def setUp(self):
        self.lab = Mock(project="dg013-check-1234567890abcdef")
        self.volume = self.lab.project + "_storage-data"

    def test_existing_project_or_volume_refused(self):
        for project in ["docgrid-storage", self.lab.project]:
            self.lab.project = project
            with self.assertRaises(p.Failure):
                v.cleanup_lab(self.lab, "docgrid-storage_storage-data", "nonce")
        self.lab.compose.assert_not_called()

    @patch.object(v, "validate_lab")
    def test_volume_only_collision(self, validate):
        self.lab.compose.return_value = ""
        with patch.object(v, "run", return_value=self.volume) as docker, self.assertRaises(p.Failure):
            v.prepare_lab(self.lab, self.volume, "nonce")
        docker.assert_called_once_with("docker", "volume", "ls", "-q")

    @patch.object(v, "validate_lab")
    def test_wrong_owner_prevents_down(self, validate):
        foreign = json.dumps([dict(Name=self.volume, Labels={v.OWNER: "foreign"})])
        with patch.object(v, "run", return_value=foreign), self.assertRaises(p.Failure):
            v.cleanup_lab(self.lab, self.volume, "nonce")
        self.lab.compose.assert_not_called()


if __name__ == "__main__":
    unittest.main()
