from contextlib import redirect_stdout
from io import BytesIO, StringIO
import json
from pathlib import Path
from subprocess import CompletedProcess
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
from uuid import UUID

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import v003_recovery as recovery


class RecoveryClientTests(unittest.TestCase):
    def test_error_classification_never_echoes_raw_stderr(self):
        cases = (
            (2, b"mysql: [ERROR] unknown option '--no-login-paths'.", "MySQL client rejected --no-login-paths"),
            (2, b"mysqldump: [ERROR] unknown variable 'fixture-secret'.", "MySQL client rejected a startup option"),
            (1, b"ERROR 1045 (28000): Access denied for 'fixture-secret'", "MySQL authentication failed (1045/28000)"),
            (2, b"mysqldump: Got error: 1045: Access denied for 'fixture-secret'", "MySQL authentication failed (1045)"),
            (1, b"ERROR 2002 (HY000): Can't connect to socket 'fixture-secret'", "MySQL connection failed (2002/HY000)"),
            (1, b"ERROR 1064 (42000) at line 3: near 'fixture-secret'", "MySQL client/server error (1064/42000)"),
            (1, b"OCI runtime exec failed: exec failed: fixture-secret", "Docker CLI or daemon failed to start the command"),
            (2, b"unknown flag: fixture-secret", "Docker CLI or daemon failed to start the command"),
            (1, b"the input device is not a TTY", "Docker CLI or daemon failed to start the command"),
            (1, b"shoppilot: credential input unavailable", "credential input did not reach the client"),
            (1, b"fixture-secret", "no recognized diagnostic in stderr"),
        )
        for code, stderr, detail in cases:
            with self.subTest(detail=detail), patch.object(
                recovery.subprocess, "run", return_value=CompletedProcess([], code, b"fixture-secret", stderr)
            ):
                with self.assertRaises(RuntimeError) as caught:
                    recovery.docker("exec", "test-container", "mysql")
                self.assertEqual(str(caught.exception), f"Docker exec failed (exit {code}): {detail}")

    def test_authenticated_client_sends_password_and_sql_only_over_stdin(self):
        password = b" leading spaces;\\quote'! "
        sql = b"SELECT 1;\n"
        with patch.object(recovery.subprocess, "run", return_value=CompletedProcess([], 0, b"1\n", b"")) as run:
            response = recovery.client("test-container", recovery.MYSQL, password=password, input_bytes=sql)
        argv = run.call_args.args[0]
        self.assertEqual(argv, [*recovery.DOCKER, "exec", "-i", *recovery.MYSQL_LOGIN_ENV,
                                "test-container", "sh", "-c", recovery.WITH_PASSWORD, "sh", *recovery.MYSQL])
        self.assertNotIn("-t", argv)
        self.assertNotIn("--no-login-paths", argv)
        self.assertNotIn(password.decode(), " ".join(argv))
        self.assertEqual(run.call_args.kwargs["input"], password + b"\n" + sql)
        self.assertIsNone(run.call_args.kwargs["stdin"])
        self.assertEqual(response.stdout, b"1\n")

    def test_file_stream_is_passed_through_without_a_shell_or_tty(self):
        stream = BytesIO(b"fixture SQL")
        with patch.object(recovery.subprocess, "run", return_value=CompletedProcess([], 0, b"", b"")) as run:
            recovery.client("test-container", recovery.MYSQL, stdin=stream)
        self.assertEqual(run.call_args.args[0], [*recovery.DOCKER, "exec", "-i", *recovery.MYSQL_LOGIN_ENV,
                                                "test-container", *recovery.MYSQL])
        self.assertIs(run.call_args.kwargs["stdin"], stream)
        self.assertIsNone(run.call_args.kwargs["input"])

    def test_preflight_only_probes_client_options_without_password_or_backup(self):
        socket_error = b"ERROR 2002 (HY000): Can't connect through socket '" + recovery.PREFLIGHT_SOCKET.encode() + b"'"
        responses = [CompletedProcess([], 1, b"", socket_error),
                     CompletedProcess([], 0, b"mysqldump  Ver 8.0.46 for Linux\n", b"")]
        output = StringIO()
        with patch.object(sys, "argv", ["v003_recovery.py", "preflight"]), patch.object(recovery.os, "umask"), \
             patch.object(recovery, "source_instance", return_value=("test-container", "image", "mysql:8.0")), \
             patch.object(recovery, "check_resources") as resources, patch.object(recovery, "backup") as backup, \
             patch.object(recovery, "restore") as restore, patch.object(recovery.getpass, "getpass") as getpass, \
             patch.object(recovery.subprocess, "run", side_effect=responses) as run, redirect_stdout(output):
            recovery.main()
        resources.assert_called_once_with()
        backup.assert_not_called()
        restore.assert_not_called()
        getpass.assert_not_called()
        prefix = [*recovery.DOCKER, "exec", *recovery.MYSQL_LOGIN_ENV, "test-container"]
        self.assertEqual([call.args[0] for call in run.call_args_list], [
            [*prefix, *recovery.MYSQL, f"--socket={recovery.PREFLIGHT_SOCKET}", "--execute", "SELECT 1"],
            [*prefix, *recovery.DUMP[:-1], "--version"],
        ])
        self.assertTrue(all(call.kwargs["input"] is None and call.kwargs["stdin"] is None for call in run.call_args_list))
        self.assertEqual(json.loads(output.getvalue().splitlines()[-1]),
                         {"mysql_client_options": "PASS", "mysqldump_client_options": "PASS"})

    def test_preflight_rejects_a_connection_error_on_any_other_socket(self):
        response = CompletedProcess([], 1, b"", b"ERROR 2002 (HY000): Can't connect to socket '/actual.sock'")
        with patch.object(recovery.subprocess, "run", return_value=response) as run:
            with self.assertRaisesRegex(RuntimeError, "option check failed.*MySQL connection failed"):
                recovery.check_client_options("test-container")
        run.assert_called_once()

    def test_preflight_rejects_unknown_options_before_running_the_dump_version_check(self):
        response = CompletedProcess([], 2, b"", b"mysql: [ERROR] unknown option '--no-login-paths'.")
        with patch.object(recovery.subprocess, "run", return_value=response) as run:
            with self.assertRaisesRegex(RuntimeError, "option check failed.*MySQL client rejected --no-login-paths"):
                recovery.check_client_options("test-container")
        run.assert_called_once()


class V003RecoveryTests(unittest.TestCase):
    def setUp(self):
        temporary = TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.output = Path(temporary.name)
        self.dump = self.output / recovery.BACKUP_NAME
        self.dump.write_bytes(b"offline fixture SQL\n")
        self.image = "sha256:" + "a" * 64
        self.run_id = UUID(int=1)
        self.name = f"shoppilot-v003-restore-{self.run_id.hex}"
        self.volume = self.name + "-data"
        self.target_uuid = "01111111-1111-1111-1111-111111111111"
        self.counts = {name: n for n, name in enumerate(recovery.TABLE_COLUMNS)}
        self.inventory = {
            "tables": recovery.TABLE_COLUMNS, "counts": self.counts,
            "objects": {"triggers": 0, "constraints": 60, "checks": 38, "foreign_keys": 11,
                        "indexes": 26, "views": 0, "routines": 0, "events": 0},
        }
        self.manifest = {
            "backup_file": recovery.BACKUP_NAME, "backup_sha256": recovery.sha256(self.dump),
            "source_server_uuid": recovery.SOURCE_UUID, "source_mysql_version": "8.0.46",
            "source_database": recovery.DATABASE, "source_image": self.image,
            "backup_timestamp": "2026-12-02T12:00:00Z", "source_inventory": self.inventory,
        }
        recovery.write_json(self.output / recovery.MANIFEST_NAME, self.manifest)

    def run_restore(self, *, ports=None, redump=None, restore_fails=False):
        docker_calls = []
        client_calls = []
        state = {"Name": f"/{self.name}", "Image": self.image, "Args": ["--event-scheduler=DISABLED"],
                 "HostConfig": {"NetworkMode": "none", "PortBindings": ports},
                 "Mounts": [{"Type": "volume", "Name": self.volume, "Destination": "/var/lib/mysql"}]}

        def docker(*args, **_):
            docker_calls.append(args)
            if args[0] == "create":
                self.assertEqual(args[args.index("--network") + 1], "none")
                self.assertEqual(args[args.index("--mount") + 1],
                                 f"type=volume,source={self.volume},target=/var/lib/mysql,volume-nocopy")
                return CompletedProcess(args, 0, ("b" * 64).encode())
            if args[0] == "inspect":
                return CompletedProcess(args, 0, json.dumps([state]).encode())
            if args[:2] == ("volume", "inspect"):
                return (CompletedProcess(args, 0, self.run_id.hex.encode()) if "--format" in args
                        else CompletedProcess(args, 1, b""))
            return CompletedProcess(args, 0, b"")

        def client(container, command, **kwargs):
            self.assertEqual(container, "b" * 64)
            client_calls.append(command)
            if command == recovery.MYSQL:
                self.assertEqual(kwargs["stdin"].read(), self.dump.read_bytes())
                if restore_fails:
                    raise RuntimeError("fixture restore exit 1")
            elif command == recovery.DUMP:
                kwargs["stdout"].write(self.dump.read_bytes() if redump is None else redump)
            return CompletedProcess(command, 0, b"0\n")

        self.docker_calls, self.client_calls = docker_calls, client_calls
        with patch.object(recovery, "source_instance", return_value=("source", self.image, "mysql:8.0")), \
             patch.object(recovery, "check_resources"), patch.object(recovery.uuid, "uuid4", return_value=self.run_id), \
             patch.object(recovery, "docker", side_effect=docker), patch.object(recovery, "client", side_effect=client), \
             patch.object(recovery, "identity", return_value=(self.target_uuid, "8.0.46", "DISABLED")), \
             patch.object(recovery, "inventory", return_value=self.inventory):
            recovery.restore(self.output, "offline-fixture")

    def test_matching_redump_writes_evidence_after_cleaning_the_owned_target(self):
        self.run_restore()
        evidence = json.loads((self.output / recovery.EVIDENCE_NAME).read_text())
        self.assertTrue(evidence["restore_success"])
        self.assertEqual(evidence["restored_column_count"], 135)
        self.assertEqual(evidence["restored_counts"], self.counts)
        self.assertEqual(evidence["data_validation"]["restored_dump_sha256"], self.manifest["backup_sha256"])
        self.assertEqual(self.docker_calls[-2][0:2], ("volume", "inspect"))
        self.assertEqual(self.docker_calls[-1], ("volume", "rm", self.volume))

    def test_digest_mismatch_is_rejected_even_with_the_same_counts(self):
        with self.assertRaisesRegex(RuntimeError, "digest differs"):
            self.run_restore(redump=b"one updated field\n")
        self.assertFalse((self.output / recovery.EVIDENCE_NAME).exists())
        self.assertEqual(self.docker_calls[-1], ("volume", "rm", self.volume))

    def test_nonzero_restore_exit_never_writes_evidence(self):
        with self.assertRaisesRegex(RuntimeError, "restore exit 1"):
            self.run_restore(restore_fails=True)
        self.assertFalse((self.output / recovery.EVIDENCE_NAME).exists())
        self.assertNotIn(recovery.DUMP, self.client_calls)

    def test_published_port_stops_before_start_or_restore(self):
        with self.assertRaisesRegex(RuntimeError, "not isolated"):
            self.run_restore(ports={"3306/tcp": [{"HostPort": "3307"}]})
        self.assertNotIn("start", [args[0] for args in self.docker_calls])
        self.assertFalse(self.client_calls)

    def test_changed_backup_bytes_stop_before_any_docker_writes(self):
        self.dump.write_bytes(b"changed during transfer")
        with self.assertRaisesRegex(RuntimeError, "bytes or source image"):
            self.run_restore()
        self.assertFalse(self.docker_calls)


if __name__ == "__main__":
    unittest.main()
