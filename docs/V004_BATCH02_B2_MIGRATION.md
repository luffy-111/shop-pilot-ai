# ShopPilot AI V004 Batch 02-B-2 迁移手册

## 当前状态

验收基线时间为 2026-12-02 23:25:57（北京时间）。

- `TEST_DATABASE_MIGRATION = CLOSED`。`192.168.82.100:3306/shop_pilot_auth_test`，MySQL `8.0.46`。V003 备份和隔离恢复通过，V004 Apply、Verify、Test 均 PASS，最终 15 张表、214 列、两个不可变触发器。
- `BUSINESS_DATABASE_MIGRATION = CLOSED`、`V004_DATABASE_MIGRATION = CLOSED`。2026-12-03 业务库关闭证据见 [Batch 02-C 最终验收](V004_BATCH02_C_BUSINESS.md#最终验收与关闭)。

Java 普通测试 2327 项通过。真实 Failsafe 报告记录 `AuthV004IT` 5 项、`AgentToolEvidenceIT` 12 项，以及完整 `auth-integration` 34 项，合计执行 51 次。全套包含重复的 5 个 `AuthV004IT` 用例，去重后为 46 项，失败、错误和跳过均为 0。

| 原始迁移 | SHA-256 |
| --- | --- |
| V003 | `5986e2fb510c15f10d9b41ba6dc64ffd3e4e6a1e4fbcff95339e352b91eb83ff` |
| V004 | `3d9d6121b2df71156651a57529496172a5a95fc9f5eb1213446aa2a5d9bfe62b` |

以下保留测试库执行手册。恢复证据契约见 [Batch 02-B-3 恢复手册](V004_BATCH02_B3_RECOVERY.md)。

## 两个阻塞项

- **CHECK 解析。** 旧 `.psm1` 用无 BOM 的 UTF-8 保存。Windows PowerShell 5.1 在本机以 ANSI 解码，解析器把 `$literal` 的赋值合并进上一行中文注释。严格模式随后报变量未定义。真实 `clause_hex` 还包含单引号定界符前的字节 `5C`。两个含中文注释的 PowerShell 文件均保存为带 BOM 的 UTF-8。解析器保留原始 `clause` 与 `clause_hex`，支持 `_ascii` 等兼容字符集前缀，以及普通单引号或成对的 `\'`。只有 `status IN (...)`、单一启用约束和严格同值集合可通过。V003 沿用 V001 中 `ck_execution_status` 的定义。真实样例解析为 `FAILED, INTERRUPTED, PARTIAL, RUNNING, SUCCEEDED`。
- **Binlog。** `CREATE TRIGGER` 需要主体表的 `TRIGGER`。MySQL 8.0 在 `log_bin=1`、`log_bin_trust_function_creators=0` 时还要求创建会话具备全局 `SUPER`，对应错误 `1419`。专用测试账号的 Schema `ALL PRIVILEGES` 可覆盖 `TRIGGER`，其直接全局权限中缺少 `SUPER`。`SET_USER_ID` 和 `SYSTEM_VARIABLES_ADMIN` 无法满足此创建条件。[CREATE TRIGGER](https://dev.mysql.com/doc/refman/8.0/en/create-trigger.html) · [Stored Program Binary Logging](https://dev.mysql.com/doc/refman/8.0/en/stored-programs-logging.html)

## 独立 DBA 会话

使用已获准且可从执行机登录的独立 DBA 身份。权限以当前实际 `CURRENT_USER()`、`SHOW GRANTS FOR CURRENT_USER()` 及 `information_schema` 的直接授权证据为准。Review 会报告 `session_kind`、实际账号、固定测试账号和预期迁移账号。脚本的最低授权范围如下。

| 权限 | 范围 | 用途 |
| --- | --- | --- |
| `SUPER` | 全局 | 通过当前 binlog 下的触发器创建限制 |
| `CREATE` | `shop_pilot_auth_test` Schema | 创建四张表，并满足 `ALTER TABLE` 的权限要求 |
| `SELECT` | `shop_pilot_auth_test` Schema | 读取元数据、核对 V003 状态和备份行数 |
| `REFERENCES` | `shop_pilot_auth_test` Schema | 通过预检并允许对现有及同批新建父表创建外键 |
| `TRIGGER` | `shop_pilot_auth_test` Schema | 检查 Schema 内触发器名称冲突并创建两个触发器 |
| `ALTER`、`INSERT` | `shop_pilot_auth_test.agent_execution` | 执行末尾的 `ALTER TABLE`，替换状态 CHECK |

MySQL 可按父表授予 `REFERENCES`、按主体表授予 `TRIGGER`。上表使用现有预检要求的 Schema 范围，保证预检具备完整的冲突可见性。`DROP CHECK` 属于 `ALTER TABLE`。`Apply` 在同一连接里校验权限、目标、原始 SQL SHA-256 和恢复证明，再发送原始 SQL 字节。只有角色间接授权时，当前工具可能缺少直接授权证据并返回 `STOP`。缺少可用独立 DBA 时保持待审批状态。[ALTER TABLE](https://dev.mysql.com/doc/refman/8.0/en/alter-table.html) · [FOREIGN KEY Constraints](https://dev.mysql.com/doc/refman/8.0/en/create-table-foreign-keys.html)

## 触发器 DEFINER 与测试账号

原 V004 的两条 `CREATE TRIGGER` 省略 `DEFINER`，因此安装后两者均绑定创建会话的 `CURRENT_USER()`。两个触发器都是 `BEFORE UPDATE FOR EACH ROW`，主体分别为 `clarification_transition` 和 `execution_context_snapshot`，各自只执行 `SIGNAL SQLSTATE '45000'`，没有 `OLD`、`NEW` 引用或访问其他表。执行更新时，MySQL 用 DEFINER 的权限执行触发器体。该身份必须继续存在，并对两个主体表保留 `TRIGGER`。日常账号执行 UPDATE 时需要相应的 DML 权限，凭其现有 Schema 权限即可发起请求。`AuthV004IT` 验收更新以 `45000`、错误码 `1644` 和指定消息被拒绝，且原行保留。[CREATE TRIGGER](https://dev.mysql.com/doc/refman/8.0/en/create-trigger.html)

DBA 凭据只在迁移 PowerShell 会话临时输入，不写 `.env.java.local`、应用配置或 Maven 环境。若采用专用迁移账号，可以在另行批准的 DBA 账号维护中撤除迁移期权限、保留两个表的 `TRIGGER` 并锁定账号登录。锁定登录仍允许 MySQL 使用该 DEFINER。删除或重命名 DEFINER、移除其触发器权限前需单独处理现有触发器。[Stored Object Access Control](https://dev.mysql.com/doc/refman/8.0/en/stored-objects-security.html) · [Account Locking](https://dev.mysql.com/doc/refman/8.0/en/account-locking.html)

## 执行命令

### 1. 日常测试账号 Review（只读）

```powershell
$v004 = 'D:\Project\shop-pilot-ai\database\tools\Invoke-V004.ps1'
& $v004 -Mode Review
```

脚本从项目根目录的 `.env.java.local` 读取测试密码。按最近证据，预期 `status_check.passed=true`，整体 `result=STOP`，`failed` 包含 `binlog_trigger_policy`。实际结果以执行时的 JSON 为准。终止错误与 JSON 分别走错误流和输出流。

### 2. 独立 DBA Review（只读）

```powershell
$v004 = 'D:\Project\shop-pilot-ai\database\tools\Invoke-V004.ps1'
$dbaAccount = Read-Host 'DBA exact MySQL CURRENT_USER() value (user@host)'
$dbaLogin = $dbaAccount.Split('@')[0]
$dbaCredential = Get-Credential -UserName $dbaLogin -Message 'V004 DBA migration credential'
& $v004 -Mode Review -MigrationCredential $dbaCredential -ExpectedAccount $dbaAccount
```

核对 `result=PASS`、`failed=[]`、`target.account` 和 `binlog_trigger_policy.session_account` 均指向获批的独立 DBA。核对 `ordinary_ddl`、`trigger_privilege`、`name_conflicts` 和 `binlog_trigger_policy` 及其授权证据。确认 SQL 哈希为 `3d9d6121b2df71156651a57529496172a5a95fc9f5eb1213446aa2a5d9bfe62b`。

### 3. DBA Apply（仅在人工批准后执行）

在同一会话执行。先停写测试库，备好 V003 备份与在另一实例还原的验证 JSON。恢复证明需要匹配备份 SHA-256、源实例 UUID、不同的恢复实例 UUID、两个库名、MySQL 版本、表列清单、恢复成功状态及 11 张表的核对行数。以实际备份和复核结果填写。

```powershell
$backupFile = Read-Host 'Verified V003 backup file path'
$recoveryEvidence = Read-Host 'Verified isolated-restore JSON path'
try {
    & $v004 -Mode Apply -MigrationCredential $dbaCredential -ExpectedAccount $dbaAccount `
        -BackupFile $backupFile -RecoveryEvidence $recoveryEvidence -MigrationApproved
} finally {
    Remove-Variable dbaCredential -ErrorAction SilentlyContinue
}
```

成功输出必须含 `SP_V004_DDL_FINISHED`。如果 DDL 已送出但缺少完成标记，先核对现场 Schema。多条 MySQL DDL 分别提交，失败可能留下部分对象，需按已批准的恢复方案处置后才可重新评估。

### 4. 迁移后 Schema 核验（测试账号，只读）

```powershell
& $v004 -Mode Verify -ExpectedDefiner $dbaAccount
```

核对 15 张表、214 列、两条触发器同属获批的 DBA DEFINER、七个 `agent_execution.status` 状态、父表结构及日常测试权限。输出含 `SHOW CREATE TABLE` 和 `SHOW CREATE TRIGGER` 的证据。

### 5. AuthV004IT 与历史集成测试（专用测试环境，可写）

```powershell
& $v004 -Mode Test -ExpectedDefiner $dbaAccount
```

此模式先通过 Schema 和权限预检，再固定使用专用测试账号及 `.env.java.local`，按顺序运行 `AuthV004IT`、`AgentToolEvidenceIT` 和 `auth-integration` 全套。此步骤在迁移和测试写入均获批准后执行。运行时仍须实测触发器的拒绝行为与历史集成链路。

Batch 02-B-2.1 修复 `AuthV004IT` 在创建测试数据前读取 MySQL 8.0.46 `CHECK_CLAUSE` 时的分词错误。Java 比较器完整读取普通和带反斜杠定界符的字符串，支持 `_utf8mb4`、`_ascii` 等已有字符集前缀，并按解码后的字面值比较原始迁移与数据库元数据。真实 `orders` CHECK 回归、`SHOW CREATE TABLE` 兼容性和非法字面量由 `SchemaExpressionTests` 覆盖。

Batch 02-B-2.2 处理 MySQL 8.0.46 将迁移中的 `OCTET_LENGTH()` 输出为 `LENGTH()` 的情况。Schema Contract 只在单参数函数调用节点统一这两个别名，继续比较参数、操作符和逻辑结构。离线回归覆盖 V003 `ck_tool_receipt_seq` 和 V004 生成的嵌套 `CAST` 表达式。真实验收仍使用上面的 `-Mode Test` 命令。

Batch 02-B-2.3 为 `AgentToolEvidenceIT`、`AuthLoginIT` 和 `AuthP01HttpIT` 注入当前测试 JVM 生成的双向内部认证密钥。P01 Runner 在子进程环境中取得同一对测试密钥和 Java 回环地址，使用 `mock` Worker 和 `rules` 模式。专用 MySQL 与 Redis 凭据由脚本按既有方式加载。

完整集成验收需要空闲的专用 MySQL 测试库、Redis DB 15 和已有的 `agent-python/.venv/Scripts/python.exe`。脚本先执行 V004 行为测试，再执行 V003 回执回归，最后运行 `auth-integration` 中的全部 `Auth*IT`。各套件会核对测试数据或键的基线，验收期间避免其他测试并发写入这些目标。

## 本批离线验证

Windows PowerShell 5.1 与 PowerShell 7.6.9 各通过 57 项检查，覆盖真实 CHECK 与 HEX 样例、状态集合差异、JSON 诊断、独立身份、binlog 策略、DEFINER 核验和恢复证明。Maven `test-compile` 和普通测试通过，2295 项测试、0 失败、0 错误、0 跳过。V003 与 V004 原始文件的 SHA-256 均与开工时一致。

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\database\tools\tests\Test-V004Review.ps1
pwsh.exe -NoProfile -File .\database\tools\tests\Test-V004Review.ps1

Push-Location .\backend-java
try {
    mvn -o -B -ntp '-DargLine=-Djdk.httpclient.disableRetryConnect=true -Djdk.httpclient.enableAllMethodRetry=false' `
        '-Djunit.jupiter.execution.parallel.enabled=false' test-compile test
} finally {
    Pop-Location
}
```
