from contextlib import nullcontext
import hashlib
import json
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import business_v004 as business


class BusinessMigrationTests(unittest.TestCase):
    def test_target_rejects_test_or_system_schema_and_unsafe_identifiers(self):
        for name in ("shop_pilot_auth_test", "mysql", "performance_schema", "live;drop"):
            with self.subTest(name=name), self.assertRaises(ValueError):
                business.validate_target(name, business.recovery.SOURCE_UUID, "root@localhost")
        business.validate_target("shop_pilot", business.recovery.SOURCE_UUID, "root@localhost")

    def test_table_contract_retains_constraint_text_and_ignores_only_next_id(self):
        header = b"orders\tCREATE TABLE `orders` (\n CHECK (state = 'AUTO_INCREMENT=91')\n"
        ending = b" DEFAULT CHARSET=utf8mb4\n"
        expected = business.canonical_table("orders", header + b") ENGINE=InnoDB" + ending)
        actual = business.canonical_table("orders", header + b") ENGINE=InnoDB AUTO_INCREMENT=34" + ending)
        self.assertEqual(expected, actual)
        changed = business.canonical_table("orders", header.replace(b"91", b"92") + b") ENGINE=InnoDB" + ending)
        self.assertNotEqual(expected, changed)
        with self.assertRaisesRegex(RuntimeError, "orders"):
            business.compare_schema({"orders": expected}, {"orders": changed})

    def test_schema_digest_matches_windows_show_create_transport(self):
        wire = (b"merchant\tCREATE TABLE merchant (\n  id bigint NOT NULL\n"
                b") ENGINE=InnoDB AUTO_INCREMENT=5 DEFAULT CHARSET=utf8mb4\n")
        digest = hashlib.sha256(business.canonical_table("merchant", wire)).hexdigest()
        self.assertEqual(digest, "1707186b827029f44c2017ef3d3ca0f85680ab05a37dae68e01235107baaf1e1")

    def test_reference_v003_does_not_apply_v004_and_reference_post_uses_frozen_bytes(self):
        ddl = business.migration_bytes(Path(__file__).resolve().parents[2] / "migrations")
        with patch.object(business.recovery, "client") as client:
            business.install_reference("isolated-fixture", "reference_db", ddl)
            self.assertNotIn(ddl[3], client.call_args.kwargs["input_bytes"])
            self.assertIn(b"USE `reference_db`;", client.call_args.kwargs["input_bytes"])
            business.install_reference("isolated-fixture", "reference_db", ddl, post=True)
            self.assertTrue(client.call_args.kwargs["input_bytes"].endswith(ddl[3] + b"\n"))

    def test_legacy_data_digest_uses_the_same_ordered_tables_and_skip_ddl_options(self):
        def dump(_container, command, *, password, stdout):
            self.assertEqual(command[-11:], tuple(sorted(business.recovery.TABLE_COLUMNS)))
            self.assertIn("--no-create-info", command)
            self.assertIn("--single-transaction", command)
            self.assertIn("--order-by-primary", command)
            self.assertIn("--skip-triggers", command)
            self.assertNotIn("--databases", command)
            stdout.write(b"deterministic data")
            return subprocess.CompletedProcess([], 0)

        with TemporaryDirectory() as directory, patch.object(business.recovery, "client", side_effect=dump):
            self.assertEqual(len(business.legacy_data_hash("fixture", "shop_pilot", directory)), 64)

    def test_postflight_rejects_equal_row_counts_with_different_data(self):
        tables = business.recovery.TABLE_COLUMNS | business.NEW_TABLES
        counts = dict.fromkeys(tables, 0)
        inventory = {"counts": counts, "objects": {"foreign_keys": 23, "checks": 14, "triggers": 2}}
        manifest = {"source_mysql_version": "8.0.46", "source_inventory": {
            "objects": {"foreign_keys": 0, "checks": 0, "triggers": 0},
        }}
        evidence = {"restored_counts": dict.fromkeys(business.recovery.TABLE_COLUMNS, 0),
                    "v003_schema_sha256": {}, "legacy_data_sha256": "a" * 64, "backup_sha256": "b" * 64}
        with TemporaryDirectory() as directory:
            args = SimpleNamespace(output=Path(directory), database="shop_pilot",
                                   server_uuid=business.recovery.SOURCE_UUID, source_account="root@localhost")
            (args.output / business.recovery.EVIDENCE_NAME).write_text(json.dumps(evidence), encoding="utf-8")
            with (
                patch.object(business.recovery, "verified_backup", return_value=(None, manifest)),
                patch.object(business, "assert_evidence_matches"),
                patch.object(business.recovery, "source_instance", return_value=("source", None, None)),
                patch.object(business.recovery, "source_password", return_value=b"fixture"),
                patch.object(business.recovery, "check_source_identity", return_value=(args.server_uuid, "8.0.46")),
                patch.object(business.recovery, "inventory", return_value=inventory),
                patch.object(business.recovery, "isolated_instance", return_value=nullcontext(("isolated", {}))),
                patch.object(business, "install_reference"),
                patch.object(business, "schema_hashes", return_value=dict.fromkeys(tables, "c" * 64)),
                patch.object(business, "legacy_data_hash", return_value="d" * 64),
                self.assertRaisesRegex(RuntimeError, "Business data differs"),
            ):
                business.check_source(args, [], post=True)
            self.assertFalse((args.output / "business_postflight.json").exists())
