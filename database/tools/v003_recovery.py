"""Backup and verify the ShopPilot V003 auth-test schema on its Docker host."""

import argparse
from contextlib import contextmanager
import datetime as dt
import getpass
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
import uuid


DATABASE = "shop_pilot_auth_test"
SOURCE = "mysql8"
SOURCE_UUID = "9ca7fd2e-d98e-11f1-852c-9ea753048977"
DOCKER = ("docker", "--host", "unix:///var/run/docker.sock")
BACKUP_NAME = "shop_pilot_auth_test_v003.sql"
MANIFEST_NAME = "v003_backup_manifest.json"
EVIDENCE_NAME = "v003_recovery_evidence.json"
TABLE_COLUMNS = {
    "agent_execution": 23, "agent_tool_receipt": 12, "chat_message": 11,
    "conversation": 7, "knowledge_document": 23, "merchant": 6,
    "order_item": 11, "orders": 12, "product": 8, "refund": 12, "sys_user": 10,
}
CONNECTION = ("--no-defaults", "--protocol=socket", "--user=root")
# MySQL 8.0 仍会读取 login path，使用不可打开的路径避免读取容器内的凭据配置。
MYSQL_LOGIN_ENV = ("--env", "MYSQL_TEST_LOGIN_FILE=/dev/null/.mylogin.cnf")
PREFLIGHT_SOCKET = "/dev/null/shoppilot-v003-preflight.sock"
MYSQL = ("mysql", *CONNECTION, "--batch", "--raw", "--skip-column-names", "--binary-mode",
         "--default-character-set=utf8mb4", "--local-infile=0", "--skip-reconnect")
DUMP = ("mysqldump", *CONNECTION, "--single-transaction", "--quick", "--skip-lock-tables", "--skip-add-drop-table",
        "--no-tablespaces", "--set-gtid-purged=OFF", "--triggers", "--routines", "--events",
        "--default-character-set=utf8mb4", "--tz-utc", "--hex-blob", "--order-by-primary",
        "--skip-comments", "--skip-dump-date", "--databases", DATABASE)
# 口令只通过标准输入交给容器中的客户端，不加入 Docker 参数或持久配置。
WITH_PASSWORD = (
    'IFS= read -r MYSQL_PWD && [ -n "$MYSQL_PWD" ] || '
    '{ printf "%s\n" "shoppilot: credential input unavailable" >&2; exit 1; }; '
    'export MYSQL_PWD; exec "$@"'
)
OBJECT_KEYS = ("triggers", "constraints", "checks", "foreign_keys", "indexes", "views", "routines", "events")
GIB = 1024**3
LABEL = "com.shoppilot.v003.recovery"


def docker_error_detail(stderr):
    # 错误输出可能包含口令或 SQL。只输出固定分类、已知选项名和数字错误码。
    option = re.search(rb"(?mi)^(?:mysql|mysqldump):[ \t]+(?:\[ERROR\][ \t]+)?"
                       rb"unknown (?:option|variable)[ \t]+['\"]([^'\"\r\n]+)", stderr)
    if option:
        if option[1] == b"--no-login-paths":
            return "MySQL client rejected --no-login-paths"
        return "MySQL client rejected a startup option"
    mysql = re.search(rb"(?m)^ERROR (\d{4}) \(([A-Z0-9]{5})\)", stderr)
    dump = re.search(rb"(?m)^mysqldump: Got error: (\d{4}):", stderr)
    if mysql or dump:
        code = (mysql or dump)[1].decode("ascii")
        state = mysql[2].decode("ascii") if mysql else None
        number = f"{code}/{state}" if state else code
        if code in ("1045", "1698") or state == "28000":
            return f"MySQL authentication failed ({number})"
        if code in ("2002", "2003", "2005"):
            return f"MySQL connection failed ({number})"
        return f"MySQL client/server error ({number})"
    if re.search(rb"(?m)^shoppilot: credential input unavailable\r?$", stderr):
        return "credential input did not reach the client"
    if re.search(rb"(?mi)^(?:docker: )?(?:unknown flag:|error response from daemon:|"
                 rb"OCI runtime exec failed:|the input device is not a TTY|permission denied while trying to connect)", stderr):
        return "Docker CLI or daemon failed to start the command"
    return "no recognized diagnostic in stderr"


def docker(*args, input_bytes=None, stdin=None, stdout=subprocess.PIPE, check=True):
    result = subprocess.run([*DOCKER, *args], input=input_bytes, stdin=stdin, stdout=stdout,
                            stderr=subprocess.PIPE, check=False)
    if check and result.returncode:
        raise RuntimeError(f"Docker {args[0]} failed (exit {result.returncode}): {docker_error_detail(result.stderr)}")
    return result


def client(container, command, *, password=None, input_bytes=None, stdin=None, stdout=subprocess.PIPE, check=True):
    if password is not None:
        command = ("sh", "-c", WITH_PASSWORD, "sh", *command)
        input_bytes = password + b"\n" + (input_bytes or b"")
    stream_flags = ("-i",) if input_bytes is not None or stdin is not None else ()
    return docker("exec", *stream_flags, *MYSQL_LOGIN_ENV, container, *command,
                  input_bytes=input_bytes, stdin=stdin, stdout=stdout, check=check)


def utc_now():
    return dt.datetime.now(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def write_json(path, value):
    with path.open("x", encoding="utf-8") as stream:
        json.dump(value, stream, indent=2)
        stream.write("\n")


def source_instance():
    running, container, image, ref = docker("inspect", "--type", "container", "--format",
                                           "{{.State.Running}} {{.Id}} {{.Image}} {{.Config.Image}}",
                                           SOURCE).stdout.decode().split()
    if (running != "true" or not re.fullmatch(r"[0-9a-f]{64}", container) or
            not re.fullmatch(r"sha256:[0-9a-f]{64}", image)):
        raise RuntimeError("The existing mysql8 container is not running with a local image ID")
    return container, image, ref


def check_resources(backup_size=0):
    memory = re.search(r"^MemAvailable:\s+(\d+) kB", Path("/proc/meminfo").read_text(), re.MULTILINE)
    if memory is None:
        raise RuntimeError("Cannot determine VM available memory")
    docker_root = docker("info", "--format", "{{.DockerRootDir}}").stdout.decode().strip()
    free = shutil.disk_usage(docker_root).free
    required = max(2 * GIB, 4 * backup_size)
    result = {"available_memory_bytes": int(memory[1]) * 1024, "docker_free_bytes": free,
              "required_memory_bytes": GIB, "required_docker_free_bytes": required}
    print(json.dumps(result), flush=True)
    if result["available_memory_bytes"] < GIB or free < required:
        raise RuntimeError("Insufficient VM headroom for the isolated restore")


def dump_client_version(container):
    version = client(container, (*DUMP[:-1], "--version")).stdout.decode().strip()
    if not re.search(r"\b8\.0\.46(?:[-+\s]|$)", version):
        raise RuntimeError("An 8.0.46 mysqldump client is required")
    return version


def check_client_options(container):
    # mysql --version 可能在报告未知选项前退出。用不可达的 Socket 检查是否已经完成参数解析。
    probe = client(container, (*MYSQL, f"--socket={PREFLIGHT_SOCKET}", "--execute", "SELECT 1"), check=False)
    if not probe.returncode or not re.search(rb"(?m)^ERROR 2002 \(HY000\)[^\r\n]*" +
                                             re.escape(PREFLIGHT_SOCKET.encode()), probe.stderr):
        detail = docker_error_detail(probe.stderr) if probe.returncode else "unexpected socket connection"
        raise RuntimeError(f"MySQL client option check failed (exit {probe.returncode}): {detail}")
    dump_client_version(container)
    print(json.dumps({"mysql_client_options": "PASS", "mysqldump_client_options": "PASS"}), flush=True)


def identity(container, password=None):
    sql = "SELECT @@server_uuid, VERSION(), @@global.event_scheduler;"
    values = client(container, (*MYSQL, "--execute", sql), password=password).stdout.decode().strip().split("\t")
    server_uuid, version, scheduler = values
    if not re.fullmatch(r"8\.0\.46(?:[-+].+)?", version):
        raise RuntimeError(f"Unexpected MySQL version: {version}")
    return str(uuid.UUID(server_uuid)), version, scheduler


def inventory(container, password=None, database=DATABASE, expected_tables=TABLE_COLUMNS):
    sql = [
        "SET SESSION time_zone='+00:00'; START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY;",
        "SELECT 'TABLE', t.TABLE_NAME, t.ENGINE, COUNT(*) FROM information_schema.TABLES t "
        "JOIN information_schema.COLUMNS c ON c.TABLE_SCHEMA=t.TABLE_SCHEMA AND c.TABLE_NAME=t.TABLE_NAME "
        "WHERE t.TABLE_SCHEMA=DATABASE() AND t.TABLE_TYPE='BASE TABLE' GROUP BY t.TABLE_NAME,t.ENGINE;",
        "SELECT 'OBJECT', 'triggers', COUNT(*) FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA=DATABASE();",
        "SELECT 'OBJECT', 'constraints', COUNT(*) FROM information_schema.TABLE_CONSTRAINTS WHERE TABLE_SCHEMA=DATABASE();",
        "SELECT 'OBJECT', 'checks', COUNT(*) FROM information_schema.TABLE_CONSTRAINTS "
        "WHERE TABLE_SCHEMA=DATABASE() AND CONSTRAINT_TYPE='CHECK';",
        "SELECT 'OBJECT', 'foreign_keys', COUNT(*) FROM information_schema.REFERENTIAL_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=DATABASE();",
        "SELECT 'OBJECT', 'indexes', COUNT(DISTINCT TABLE_NAME, INDEX_NAME) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE();",
        "SELECT 'OBJECT', 'views', COUNT(*) FROM information_schema.VIEWS WHERE TABLE_SCHEMA=DATABASE();",
        "SELECT 'OBJECT', 'routines', COUNT(*) FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA=DATABASE();",
        "SELECT 'OBJECT', 'events', COUNT(*) FROM information_schema.EVENTS WHERE EVENT_SCHEMA=DATABASE();",
        f"SELECT 'DATABASE', DATABASE();",
    ]
    sql.extend(f"SELECT 'COUNT', '{table}', COUNT(*) FROM `{table}`;" for table in expected_tables)
    sql.append("COMMIT;")
    rows = client(container, (*MYSQL, "--database", database), password=password,
                  input_bytes="\n".join(sql).encode()).stdout.decode().splitlines()
    tables, counts, objects, databases = {}, {}, {}, []
    for line in rows:
        tag, *values = line.split("\t")
        if tag == "TABLE" and values[1] == "InnoDB":
            tables[values[0]] = int(values[2])
        elif tag == "COUNT":
            counts[values[0]] = int(values[1])
        elif tag == "OBJECT":
            objects[values[0]] = int(values[1])
        elif tag == "DATABASE":
            databases.append(values[0])
        else:
            raise RuntimeError("Unexpected inventory row or non-InnoDB table")
    if (tables != expected_tables or counts.keys() != expected_tables.keys() or
            set(objects) != set(OBJECT_KEYS) or databases != [database]):
        raise RuntimeError(f"Inventory differs from the expected schema; observed table columns: {tables}")
    return {"tables": tables, "counts": counts, "objects": objects}


def source_password():
    if not sys.stdin.isatty():
        raise RuntimeError("Use an interactive VM terminal for the masked password prompt")
    password = getpass.getpass("MySQL root password in mysql8: ").encode()
    if not password or b"\0" in password or b"\n" in password:
        raise RuntimeError("Invalid password input")
    return password


def check_source_identity(source, password, database, expected_uuid, expected_account=None):
    server_uuid, version, _ = identity(source, password)
    if server_uuid != expected_uuid:
        raise RuntimeError("mysql8 UUID differs from the approved source server")
    if expected_account is not None:
        selected = client(source, (*MYSQL, "--database", database, "--execute", "SELECT DATABASE(), CURRENT_USER();"),
                          password=password).stdout.decode().rstrip("\n").split("\t")
        if selected != [database, expected_account]:
            raise RuntimeError("Source database or local DBA account differs from the approved target")
    return server_uuid, version


def backup(output, database=DATABASE, expected_uuid=SOURCE_UUID, expected_account=None):
    source, image, ref = source_instance()
    password = source_password()
    server_uuid, version = check_source_identity(source, password, database, expected_uuid, expected_account)
    dump_version = dump_client_version(source)
    output.mkdir(mode=0o700)
    initial = inventory(source, password, database)
    timestamp = utc_now()
    path = output / f"{database}_v003.sql"
    with path.open("xb") as stream:
        client(source, (*DUMP[:-1], database), password=password, stdout=stream)
    if path.stat().st_size == 0 or inventory(source, password, database) != initial:
        raise RuntimeError("Empty backup or source inventory changed during the dump")
    manifest = {"backup_file": path.name, "backup_sha256": sha256(path), "backup_timestamp": timestamp,
                "source_database": database, "source_mysql_version": version, "source_server_uuid": server_uuid,
                "source_image": image, "source_image_reference": ref, "mysqldump_version": dump_version,
                "source_inventory": initial}
    write_json(output / MANIFEST_NAME, manifest)
    print(f"{manifest['backup_sha256']}  {path}")


def build_evidence(manifest, restored, restored_hash, target, verified_by, timestamp):
    if restored != manifest["source_inventory"] or restored_hash != manifest["backup_sha256"]:
        raise RuntimeError("Restored inventory or deterministic SQL digest differs from the source")
    tables, objects = restored["tables"], restored["objects"]
    return {
        **{key: manifest[key] for key in ("backup_file", "backup_sha256", "backup_timestamp", "source_database",
                                          "source_mysql_version", "source_server_uuid")},
        "restore_target": target, "restore_database": target["database"], "restore_server_uuid": target["server_uuid"],
        "restore_mysql_version": target["mysql_version"], "mysql_version": target["mysql_version"],
        "table_count": len(tables), "restored_table_count": len(tables),
        "column_count": sum(tables.values()), "restored_column_count": sum(tables.values()),
        "receipt_columns": tables["agent_tool_receipt"], "restored_trigger_count": objects["triggers"],
        "restored_constraint_count": objects["constraints"], "restored_counts": restored["counts"],
        "data_validation": {"method": "mysql80_repeat_dump_sha256", "restored_dump_sha256": restored_hash,
                            "source_counts": manifest["source_inventory"]["counts"],
                            "source_object_counts": manifest["source_inventory"]["objects"],
                            "restored_object_counts": objects, "count_queries_passed": True},
        "restore_success": True, "schema_verified": True, "restore_exit_code": 0,
        "verification_timestamp": timestamp, "verified_by": verified_by,
    }


def verified_backup(output, database, expected_uuid):
    path = output / f"{database}_v003.sql"
    manifest = json.loads((output / MANIFEST_NAME).read_text(encoding="utf-8"))
    _, image, _ = source_instance()
    if (manifest["backup_file"] != path.name or manifest["source_database"] != database or
            manifest["source_server_uuid"] != expected_uuid or manifest["source_image"] != image or
            path.stat().st_size == 0 or manifest["backup_sha256"] != sha256(path)):
        raise RuntimeError("Backup manifest, bytes or source image identity disagree")
    return path, manifest


@contextmanager
def isolated_instance(manifest, backup_size=0):
    check_resources(backup_size)
    image = manifest["source_image"]
    run_id = uuid.uuid4().hex
    name = f"shoppilot-v003-restore-{run_id}"
    volume = f"{name}-data"
    if docker("volume", "inspect", volume, check=False).returncode == 0:
        raise RuntimeError("The isolated volume name already exists")
    docker("volume", "create", "--label", f"{LABEL}={run_id}", volume)
    container = None
    try:
        container = docker(
            "create", "--pull=never", "--name", name, "--network", "none", "--memory", "768m", "--cpus", "1",
            "--mount", f"type=volume,source={volume},target=/var/lib/mysql,volume-nocopy", "--env", "MYSQL_ALLOW_EMPTY_PASSWORD=1",
            "--env", "MYSQL_ROOT_HOST=localhost", image, "--event-scheduler=DISABLED",
            "--innodb-buffer-pool-size=128M",
        ).stdout.decode().strip()
        state = json.loads(docker("inspect", "--type", "container", container).stdout)[0]
        mounts = [(mount["Type"], mount.get("Name"), mount["Destination"]) for mount in state["Mounts"]]
        if (state["Name"] != f"/{name}" or state["Image"] != image or state["Args"][:1] != ["--event-scheduler=DISABLED"] or
                state["HostConfig"]["NetworkMode"] != "none" or state["HostConfig"]["PortBindings"] or
                mounts != [("volume", volume, "/var/lib/mysql")]):
            raise RuntimeError("The target Docker configuration is not isolated")
        docker("start", container)
        deadline = time.monotonic() + 120
        # 等待初始化结束并由最终的 mysqld 接管 PID 1，避免接上临时初始化进程。
        while docker("exec", container, "sh", "-c", 'test "$(cat /proc/1/comm)" = mysqld', check=False).returncode:
            if time.monotonic() >= deadline:
                raise RuntimeError("Isolated MySQL did not finish initialization")
            time.sleep(2)
        while client(container, (*MYSQL, "--execute", "SELECT 1"), check=False).returncode:
            if time.monotonic() >= deadline:
                raise RuntimeError("Isolated MySQL socket did not become ready")
            time.sleep(2)
        server_uuid, version, scheduler = identity(container)
        if (server_uuid == manifest["source_server_uuid"] or version != manifest["source_mysql_version"] or
                scheduler != "DISABLED"):
            raise RuntimeError("Unexpected isolated MySQL identity or event scheduler state")
        target = {"container": name, "server_uuid": server_uuid, "database": manifest["source_database"],
                  "mysql_version": version, "network_mode": "none", "volume": volume}
        yield container, target
    finally:
        if container:
            docker("rm", "-f", container)
        owner = docker("volume", "inspect", "--format", f'{{{{index .Labels "{LABEL}"}}}}', volume).stdout.decode().strip()
        if owner != run_id:
            raise RuntimeError("Cannot verify ownership of the temporary recovery volume")
        docker("volume", "rm", volume)


def restore(output, verified_by, database=DATABASE, expected_uuid=SOURCE_UUID, verify_contract=None):
    if not verified_by.strip() or (output / EVIDENCE_NAME).exists():
        raise RuntimeError("Provide a verifier name and an output without existing recovery evidence")
    path, manifest = verified_backup(output, database, expected_uuid)
    with isolated_instance(manifest, path.stat().st_size) as (container, target):
        existing = client(container, (*MYSQL, "--execute", "SELECT COUNT(*) FROM information_schema.SCHEMATA "
                                    f"WHERE SCHEMA_NAME='{database}'")).stdout.strip()
        if existing != b"0":
            raise RuntimeError("The restore target database already exists")
        with path.open("rb") as stream:
            client(container, MYSQL, stdin=stream)
        restored = inventory(container, database=database)
        restored_path = output / f".{uuid.uuid4().hex}.restore.sql"
        try:
            with restored_path.open("xb") as stream:
                client(container, (*DUMP[:-1], database), stdout=stream)
            restored_hash = sha256(restored_path)
        finally:
            restored_path.unlink(missing_ok=True)
        if manifest["backup_sha256"] != sha256(path):
            raise RuntimeError("Backup bytes changed during restore")
        evidence = build_evidence(manifest, restored, restored_hash, target, verified_by, utc_now())
        if verify_contract is not None:
            evidence.update(verify_contract(container, database, restored, output))
    write_json(output / EVIDENCE_NAME, evidence)
    print(f"Verified recovery evidence: {output / EVIDENCE_NAME}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("preflight")
    commands.add_parser("backup").add_argument("output", type=Path)
    replay = commands.add_parser("restore")
    replay.add_argument("output", type=Path)
    replay.add_argument("--verified-by", required=True)
    replay.add_argument("--isolated-restore-approved", action="store_true", required=True)
    args = parser.parse_args()
    os.umask(0o077)
    try:
        if args.command == "preflight":
            source, image, ref = source_instance()
            print(json.dumps({"source_container": SOURCE, "image_id": image, "image_reference": ref}), flush=True)
            check_resources()
            check_client_options(source)
        elif args.command == "backup":
            backup(args.output)
        else:
            restore(args.output, args.verified_by)
    except (OSError, RuntimeError, ValueError, KeyError) as error:
        parser.exit(1, f"STOP: {error}\n")


if __name__ == "__main__":
    main()
