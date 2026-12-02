# ShopPilot AI V004 Batch 02-B-3 备份与隔离恢复

## 适用范围

已通过 DBA Review 的源库为 `192.168.82.100:3306/shop_pilot_auth_test`，MySQL `8.0.46`，实例 UUID `9ca7fd2e-d98e-11f1-852c-9ea753048977`。迁移会话使用 `root@%`。仓库维护 Qdrant Compose，MySQL 的实际容器和镜像以 VM 的 Docker 输出为准。工具在 VM 的本机 Docker socket 上检查 `mysql8`，通过该容器的 MySQL Unix socket 查询和备份，读取的 Schema 固定为 `shop_pilot_auth_test`。如果连接到错误实例或 V003 表结构不符，工具停止。

## Apply 恢复证明契约

Batch 02-B-2 的 `BackupFile` 是供 `Get-FileHash` 读取的文件路径，扩展名和内容格式没有限制。`RecoveryEvidence` 需要提供 `source_server_uuid`、`source_database`、`restore_server_uuid`、`restore_database`、`backup_sha256`、`mysql_version`、`table_count`、`column_count`、`receipt_columns`、`restore_exit_code`、`schema_verified`、`verified_by` 和 `restored_counts`。原校验会比较哈希、源实例和当前行数，也要求不同的恢复 UUID。恢复退出码、结构通过和恢复目标均由 JSON 声明，因此同样行数的错误数据或手写证明可能过门禁。

Batch 02-B-3 接受与本工具一同交付的非空 `.sql` 逻辑备份和 JSON 证据。路径可迁移，SQL 文件的 basename 须和 `backup_file` 一致。Apply 继续重算 SQL 文件哈希，并检查以下字段。旧格式 JSON 需要重新做隔离恢复后生成新版证明。

| JSON 字段 | 内容 |
| --- | --- |
| `backup_file`, `backup_sha256`, `backup_timestamp` | SQL 文件名、由 64 个十六进制字符表示的 SHA-256、UTC 备份时间 |
| `source_database`, `source_mysql_version`, `source_server_uuid` | 源库名、MySQL 完整版本、UUID。Apply 还与当前源连接核对 |
| `restore_target` | `container`、`volume`、`network_mode`、`server_uuid`、`database`、`mysql_version` |
| `restore_database`, `restore_server_uuid`, `restore_mysql_version`, `mysql_version` | 恢复库名、与源库不同的恢复 UUID 和完整 MySQL 版本。`mysql_version` 沿用旧字段 |
| `restored_table_count`, `restored_column_count`, `receipt_columns` | `11`、`135`、`12`。`table_count`、`column_count` 保留旧字段 |
| `restored_trigger_count`, `restored_constraint_count` | 实际触发器和表约束数 |
| `restored_counts` | V003 每张表的 `COUNT(*)`。与源备份核验和 Apply 当前源行数一致 |
| `data_validation` | `method`、`restored_dump_sha256`、`count_queries_passed`、`source_counts`、`source_object_counts`、`restored_object_counts` |
| `restore_success`, `schema_verified`, `restore_exit_code` | 布尔 `true`、布尔 `true`、整数 `0` |
| `verification_timestamp`, `verified_by` | UTC 验证时间与实际执行者 |

两份对象计数都含 `triggers`、`constraints`、`checks`、`foreign_keys`、`indexes`、`views`、`routines`、`events`。Apply 要求两份统计一致，且恢复库重导出 SHA-256 与原备份实测值一致。JSON 本身没有签名，可信度仍依赖获批执行者和工具的真实输出。工具只有在 MySQL 导入成功、库可查询、源与恢复清单一致、重导出哈希一致时才生成成功证明。

## 1. 在 Ubuntu VM 检查资源

把 `database/tools/v003_recovery.py` 复制为 VM 当前用户的 `~/v003_recovery.py`。需要 Python 3.8 或更高版本，以及该终端已有的 Docker 操作权限。可用 VMware 共享目录或已有的 SSH/SCP 连接传送脚本。执行只读预检。

```bash
python3 ~/v003_recovery.py preflight
```

工具报告 `mysql8` 的实际镜像、VM `MemAvailable`、Docker 数据目录余量和下限。默认隔离实例用 768 MiB 内存上限和 1 CPU，预检要求至少 1 GiB 可用内存和 2 GiB Docker 磁盘余量。实际恢复会按备份大小复核磁盘。若资源不足，保留预检输出，改在资源充足的隔离 Docker 主机评估恢复。

预检接着检查 `mysql` 与 `mysqldump` 的启动参数。`mysql` 使用刻意不可达的 Unix socket，`mysqldump` 仅显示版本。两项通过时输出 `mysql_client_options` 和 `mysqldump_client_options` 均为 `PASS`，全程无需 MySQL 口令。MySQL 8.0 通过进程级 `MYSQL_TEST_LOGIN_FILE` 隔离登录路径文件。故障输出仅保留安全的错误分类和错误码。旧版本预检只检查资源，MySQL 口令提示来自备份子命令。

## 2. 备份 V003

备份前停止向这个测试库写数据，直到获批 Apply 完成或本次变更暂停。这样可避免备份后发生行数相同的内容变更。MySQL `mysqldump` 由 `mysql8` 容器提供，工具先核对客户端和服务端版本。备份中的数据来自 InnoDB 一致性快照。导出包含结构、数据和 Schema 对象，表结构携带索引、外键、CHECK，另外显式保留触发器、视图、例程和事件。`--set-gtid-purged=OFF` 允许在隔离实例回放，`--no-tablespaces` 避免导出实例级表空间。账号、授权、其他 Schema 及实例级恢复由各自的备份流程处理。[mysqldump 8.0](https://dev.mysql.com/doc/refman/8.0/en/mysqldump.html)

```bash
work="$HOME/shoppilot-v003-$(date -u +%Y%m%dT%H%M%SZ)"
python3 ~/v003_recovery.py backup "$work"
```

在 VM 提示框输入 `mysql8` 容器内的 MySQL root 口令。口令以隐藏输入交给客户端进程，备份和运行日志只保存数据库证据。新目录的权限为 `0700`，备份文件为 `0600`。输出 `shop_pilot_auth_test_v003.sql` 和 `v003_backup_manifest.json`。备份失败可能留下部分 SQL，如缺少完成的 manifest，重新使用新的输出目录。保持文件为原字节，用二进制方式传输。

## 3. 在独立实例恢复与验证

```bash
python3 ~/v003_recovery.py restore "$work" --verified-by "$USER" --isolated-restore-approved
```

工具复用源镜像 ID 启动临时实例，使用 `--network none`、无发布端口和新命名数据卷。它在回放前检查配置、恢复 UUID、MySQL 版本、事件调度停用和目标库为空。回放和查询仅通过恢复实例的 Unix socket 运行。`mysql8` 和它的原有卷在恢复过程中只作为镜像信息来源。结束时工具按容器 ID 和卷的本次运行标签清理临时资源。[Docker none network driver](https://docs.docker.com/engine/network/drivers/none/)

实际核验包含以下项目。

- `11` 张 V003 InnoDB 表、`135` 列及 `agent_tool_receipt` 的 `12` 列，逐表检查列数和查询行数。
- 核对 CHECK、外键、索引、触发器等对象计数。对恢复库用同镜像、同参数、按主键排序并排除时间注释重导出，必须与备份文件的 SHA-256 一致。这也核对了建表定义和全部数据内容。
- 成功时生成 `$work/v003_recovery_evidence.json`。可回传该 JSON 和预检输出供核对。SQL 备份包含测试数据和可能存在的密码哈希，保存在受限目录。

重导出的字节比较有意严格。相同逻辑对象在实际部署参数下若产生格式差异，工具会返回 `STOP`，需核对差异再评估；恢复成功字段以实际回放结果为准。

## 4. 正式 Apply 命令草案

审批迁移后，将保持原字节的 SQL 和真实 JSON 放到 Windows 受限目录。使用已经通过 Review 的 `root@%`。Apply 会在发送 V004 原始 SQL 前继续执行同连接预检及备份核验，V004 原始 SQL 的 SHA-256 为 `3d9d6121b2df71156651a57529496172a5a95fc9f5eb1213446aa2a5d9bfe62b`。

```powershell
$v004 = 'D:\Project\shop-pilot-ai\database\tools\Invoke-V004.ps1'
$backupFile = Read-Host 'Verified shop_pilot_auth_test_v003.sql path'
$recoveryEvidence = Read-Host 'Verified v003_recovery_evidence.json path'
$dba = Get-Credential -UserName 'root' -Message 'Approved V004 MySQL DBA'
try {
    & $v004 -Mode Apply -MigrationCredential $dba -ExpectedAccount 'root@%' `
        -BackupFile $backupFile -RecoveryEvidence $recoveryEvidence -MigrationApproved
} finally {
    Remove-Variable dba -ErrorAction SilentlyContinue
}
```

若有写入、结构变化或源实例变化，待重新备份验证。Apply 的实时校验能识别行数变化；隔离验证阶段之后的等行数更新仍依赖停写。V004 DDL 在提交中断时可能留下部分对象，缺少完成标记先查现场。
