"""Prepare a business V003 backup and verify V004 from the MySQL Docker host."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import tempfile
import uuid

import v003_recovery as recovery


MIGRATIONS = {
    "V001__initial_schema.sql": "2c9e45dc92b12970a6deaa26bd0e98b77e69ba7d8eb3ef642ff7ab38b579c9d0",
    "V002__add_execution_source.sql": "4b72bf6906ab35cee73197badcae8df1bb25ec8bc83183b71a98c6f2129ff2f3",
    "V003__add_agent_tool_receipt.sql": "5986e2fb510c15f10d9b41ba6dc64ffd3e4e6a1e4fbcff95339e352b91eb83ff",
    "V004__add_trusted_turn_context.sql": "3d9d6121b2df71156651a57529496172a5a95fc9f5eb1213446aa2a5d9bfe62b",
}
NEW_TABLES = {"clarification_transition": 12, "execution_context_snapshot": 18,
              "execution_turn_binding": 24, "session_clarification": 25}


def validate_target(database, server_uuid, source_account):
    if (not re.fullmatch(r"[a-z][a-z0-9_]{0,63}", database)
            or database in {recovery.DATABASE, "mysql", "sys", "information_schema", "performance_schema"}
            or not re.fullmatch(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", server_uuid)
            or not re.fullmatch(r"root@[^@\s]+", source_account)):
        raise ValueError("An explicit business schema, server UUID and exact local root account are required")


def migration_bytes(migrations):
    result = []
    for name, expected in MIGRATIONS.items():
        ddl = (migrations / name).read_bytes()
        if hashlib.sha256(ddl).hexdigest() != expected:
            raise ValueError(f"Migration SHA-256 mismatch: {name}")
        result.append(ddl)
    return result


def canonical_table(table, output):
    prefix = table.encode("ascii") + b"\t"
    lines = output.rstrip(b"\n").split(b"\n")
    if len(lines) < 2 or not lines[0].startswith(prefix) or not lines[-1].startswith(b") ENGINE=InnoDB "):
        raise RuntimeError(f"Unexpected SHOW CREATE TABLE format: {table}")
    lines[0] = lines[0][len(prefix):]
    lines[-1] = re.sub(rb"^(\) ENGINE=InnoDB) AUTO_INCREMENT=[0-9]+(?= )", rb"\1", lines[-1])
    return b"\n".join(lines)


def schema_hashes(container, database, tables, password=None):
    fingerprints = {}
    for table in sorted(tables):
        query = f"SET SESSION sql_quote_show_create=1; SHOW CREATE TABLE `{table}`;"
        output = recovery.client(container, (*recovery.MYSQL, "--database", database, "-e", query),
                                 password=password).stdout
        fingerprints[table] = hashlib.sha256(canonical_table(table, output)).hexdigest()
    return fingerprints


def compare_schema(expected, actual):
    changed = sorted(table for table in expected.keys() | actual.keys() if expected.get(table) != actual.get(table))
    if changed:
        raise RuntimeError(f"Schema differs from the frozen contract: {', '.join(changed)}")


def legacy_data_hash(container, database, output, password=None):
    command = (*recovery.DUMP[:-2], "--no-create-info", "--skip-triggers", "--skip-routines", "--skip-events",
               database, *sorted(recovery.TABLE_COLUMNS))
    digest = hashlib.sha256()
    with tempfile.TemporaryFile(dir=output) as stream:
        recovery.client(container, command, password=password, stdout=stream)
        if stream.tell() == 0:
            raise RuntimeError("Empty legacy table data export")
        stream.seek(0)
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def install_reference(container, database, migrations, post=False):
    # 仅调用于通过隔离校验的新容器。V001 的固定 USE 在内存中改用该参考库。
    initial, second, third, fourth = migrations
    create = f"CREATE DATABASE `{database}` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;\n".encode("ascii")
    old_use = b"USE `shop_pilot`;"
    if initial.count(old_use) != 1:
        raise RuntimeError("Unexpected V001 database selector")
    script = b"SET SESSION time_zone='+00:00';\n" + create
    script += initial.replace(old_use, f"USE `{database}`;".encode("ascii"), 1)
    script += b"\n" + second + b"\n" + third + b"\n"
    if post:
        script += fourth + b"\n"
    recovery.client(container, recovery.MYSQL, input_bytes=script)


def verify_restored_contract(container, database, inventory, output, migrations):
    # 额外业务对象须单独评审，避免把偏离冻结 V003 的基线用于 Apply。
    if any(inventory["objects"][kind] for kind in ("views", "routines", "events", "triggers")):
        raise RuntimeError("V003 contains views, routines, events or triggers outside the frozen contract")
    reference = f"sp_v003_reference_{uuid.uuid4().hex}"
    install_reference(container, reference, migrations)
    expected = schema_hashes(container, reference, recovery.TABLE_COLUMNS)
    compare_schema(expected, schema_hashes(container, database, recovery.TABLE_COLUMNS))
    return {"business_v003_contract_verified": True, "v003_schema_sha256": expected,
            "legacy_data_sha256": legacy_data_hash(container, database, output)}


def assert_evidence_matches(evidence, manifest):
    bound = ("backup_file", "backup_sha256", "source_database", "source_server_uuid", "source_mysql_version")
    if (any(evidence.get(key) != manifest[key] for key in bound)
            or evidence.get("restore_success") is not True or evidence.get("business_v003_contract_verified") is not True
            or evidence.get("data_validation", {}).get("restored_dump_sha256") != manifest["backup_sha256"]
            or evidence.get("restored_counts") != manifest["source_inventory"]["counts"]
            or set(evidence.get("v003_schema_sha256", {})) != set(recovery.TABLE_COLUMNS)
            or not re.fullmatch(r"[0-9a-f]{64}", evidence.get("legacy_data_sha256", ""))):
        raise RuntimeError("Recovery evidence is missing or does not match the approved business backup")


def check_source(args, migrations, post):
    _, manifest = recovery.verified_backup(args.output, args.database, args.server_uuid)
    evidence = json.loads((args.output / recovery.EVIDENCE_NAME).read_text(encoding="utf-8"))
    assert_evidence_matches(evidence, manifest)
    source, _, _ = recovery.source_instance()
    password = recovery.source_password()
    _, version = recovery.check_source_identity(source, password, args.database, args.server_uuid, args.source_account)
    if version != manifest["source_mysql_version"]:
        raise RuntimeError("The source MySQL version changed since backup")

    tables = {**recovery.TABLE_COLUMNS, **NEW_TABLES} if post else recovery.TABLE_COLUMNS
    inventory = recovery.inventory(source, password, args.database, tables)
    expected = evidence["v003_schema_sha256"]
    if post:
        with recovery.isolated_instance(manifest) as (container, _):
            install_reference(container, args.database, migrations, post=True)
            expected = schema_hashes(container, args.database, tables)
            if inventory["objects"] != recovery.inventory(container, database=args.database,
                                                           expected_tables=tables)["objects"]:
                raise RuntimeError("V004 live and reference object inventories differ")
    elif inventory != manifest["source_inventory"]:
        raise RuntimeError("V003 tables, row counts or object inventory changed since backup")
    compare_schema(expected, schema_hashes(source, args.database, tables, password))

    counts = inventory["counts"]
    expected_counts = dict(evidence["restored_counts"])
    if post:
        expected_counts.update(dict.fromkeys(NEW_TABLES, 0))
    if counts != expected_counts or legacy_data_hash(source, args.database, args.output, password) != evidence["legacy_data_sha256"]:
        raise RuntimeError("Business data differs from the verified V003 backup or new tables are not empty")
    report = {"result": "PASS", "schema": "V004" if post else "V003", "database": args.database,
              "server_uuid": args.server_uuid, "source_account": args.source_account, "mysql_version": version,
              "backup_sha256": evidence["backup_sha256"], "legacy_data_sha256": evidence["legacy_data_sha256"],
              "verification_timestamp": recovery.utc_now(), "table_count": len(tables),
              "column_count": sum(tables.values()), "table_counts": counts, "objects": inventory["objects"]}
    if post:
        deltas = {key: inventory["objects"][key] - manifest["source_inventory"]["objects"][key]
                  for key in ("foreign_keys", "checks", "triggers")}
        if deltas != {"foreign_keys": 23, "checks": 14, "triggers": 2}:
            raise RuntimeError("Unexpected V004 increments in foreign keys, CHECKs or triggers")
        report["object_deltas"] = deltas
    recovery.write_json(args.output / ("business_postflight.json" if post else "business_preapply.json"), report)
    print(json.dumps(report))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--database", required=True)
    parser.add_argument("--server-uuid", required=True)
    parser.add_argument("--source-account", required=True)
    parser.add_argument("--migrations", required=True, type=Path)
    commands = parser.add_subparsers(dest="command", required=True)
    prepare = commands.add_parser("prepare")
    prepare.add_argument("output", type=Path)
    prepare.add_argument("--verified-by", required=True)
    prepare.add_argument("--isolated-restore-approved", required=True, action="store_true")
    prepare.add_argument("--writers-stopped", required=True, action="store_true")
    commands.add_parser("check-source").add_argument("output", type=Path)
    verify = commands.add_parser("verify")
    verify.add_argument("output", type=Path)
    verify.add_argument("--business-apply-complete", required=True, action="store_true")
    verify.add_argument("--isolated-reference-approved", required=True, action="store_true")
    args = parser.parse_args()
    os.umask(0o077)
    try:
        validate_target(args.database, args.server_uuid, args.source_account)
        migrations = migration_bytes(args.migrations)
        if args.command == "prepare":
            source, _, _ = recovery.source_instance()
            recovery.check_resources()
            recovery.check_client_options(source)
            recovery.backup(args.output, args.database, args.server_uuid, args.source_account)
            recovery.restore(args.output, args.verified_by, args.database, args.server_uuid,
                             lambda *values: verify_restored_contract(*values, migrations))
        else:
            check_source(args, migrations, post=args.command == "verify")
    except (OSError, RuntimeError, ValueError, KeyError) as error:
        parser.exit(1, f"STOP: {error}\n")


if __name__ == "__main__":
    main()
