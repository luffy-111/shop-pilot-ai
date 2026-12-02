# ShopPilot AI V004 Batch 02-C 业务库迁移

## 最终验收与关闭

2026-12-03（北京时间）冻结 Batch 02-C 验收。业务库 `shop_pilot` 已完成 V004 迁移，Java 和 Python 服务已恢复。

| 验收项 | 最终状态 | 证据 |
| --- | --- | --- |
| `TEST_DATABASE_MIGRATION` | `CLOSED` | [Batch 02-B](V004_BATCH02_B2_MIGRATION.md)。普通自动化测试 2327 项通过。真实集成去重 46 项，共执行 51 次，失败、错误、跳过均为 0。 |
| 业务 V003 备份与隔离恢复 | `PASS` | 本轮读取 Windows 恢复证明与源库复核 JSON，并重新计算备份 SHA-256。 |
| 业务 V004 Apply 与 Verify | `PASS` | 本轮读取 Windows Apply 与 Verify JSON。Apply 含 `SP_V004_DDL_FINISHED`，两个报告的失败门禁列表均为空。 |
| Linux VM 完整结构和数据后验 | `PASS` | 用户报告 `business_postflight.json` 的结果。Windows 证据目录未包含该文件。 |
| `APPLICATION_COMPATIBILITY_SMOKE` | `PASS` | `USER_VERIFIED_MANUAL_SMOKE`。用户确认两项服务健康及七项业务检查通过。 |
| `BUSINESS_DATABASE_MIGRATION` | `CLOSED` | 业务备份、Apply、Verify、VM 后验及兼容性冒烟通过。 |
| `V004_DATABASE_MIGRATION` | `CLOSED` | 测试库与业务库迁移均已关闭。Phase 11 应用层实施仍按独立门禁推进。 |

### 目标与证据位置

| 项目 | 值 | 来源 |
| --- | --- | --- |
| Host / Port / Database | `192.168.82.100:3306/shop_pilot` | Windows Apply、Verify |
| MySQL / 源库 Server UUID | `8.0.46` / `9ca7fd2e-d98e-11f1-852c-9ea753048977` | Windows Apply、Verify 及恢复证明 |
| 应用账号 | `shop_pilot@%` | 用户提供的 Identify 结果 |
| 迁移账号 | `root@%` | Windows Apply、Verify |
| VM 备份目录 | `/home/luffy/shoppilot-business-v003-20261202T160443Z` | 用户提供的位置 |
| Windows 证据目录 | `$env:USERPROFILE/shoppilot-backups/shoppilot-business-v003-20261202T160443Z` | 本轮只读检查 |

Windows 目录中有 `shop_pilot_v003.sql`、`v003_recovery_evidence.json`、`business_preapply.json`、`business_apply.json` 和 `business_verify.json`。用户确认 Linux VM 另存 `business_postflight.json`。仓库仅登记脱敏摘要和路径，原始备份与现场报告留在受限目录。

### 备份、恢复与 Apply

| 检查 | 结果 |
| --- | --- |
| V003 备份 SHA-256 | `1b1295473bb96befef5848d46b4e8923e034d07cce09ebe4ccf3f08fe3286abb`。本地实算值、恢复证明中重复 dump 的哈希、源库复核与 Apply 记录一致。 |
| 隔离恢复 | 恢复实例 UUID 为 `1c4b7868-ee6a-11f1-9b46-d14f1788635a`，与源实例不同。网络模式为 `none`，`restore_success=true`，V003 Schema Contract 通过。 |
| 恢复验证时间 / 源库复核时间 | `2026-12-02T16:05:02Z` / `2026-12-02T16:05:11Z`。 |
| Apply 前实时门禁 | `running_executions=0`，`writer_sessions=0`，全部门禁通过。 |
| Apply / Verify | 均为 `PASS`，Apply 完成标记为 `SP_V004_DDL_FINISHED`。 |
| 冻结 V004 SQL SHA-256 | `3d9d6121b2df71156651a57529496172a5a95fc9f5eb1213446aa2a5d9bfe62b`，与仓库当前文件及两份迁移报告一致。 |

### 结构与历史数据完整性

用户报告 Linux VM 的 `business_v004.py verify` 返回 `result=PASS`、`schema=V004`，验证时间为 `2026-12-02T16:08:15Z`（北京时间 2026-12-03 00:08:15）。V003 计数来自本轮读取的 Windows 源库复核文件。V004 完整对象计数来自用户报告的 VM 后验，Windows Verify 也直接核对了 15 张表、214 列、七种执行状态和两个触发器。

| 对象 | V003 | V004 |
| --- | ---: | ---: |
| 表 | 11 | 15 |
| 列 | 135 | 214 |
| 约束 | 81 | 134 |
| CHECK | 41 | 55 |
| 外键 | 11 | 34 |
| 索引 | 42 | 79 |
| 触发器 | 0 | 2 |

Windows Verify 核对的两个不可变触发器为 `trg_clarification_transition_immutable` 和 `trg_execution_context_snapshot_immutable`，DEFINER 均为 `root@%`。`ck_execution_status` 核对通过，允许 `RUNNING`、`SUCCEEDED`、`PARTIAL`、`FAILED`、`INTERRUPTED`、`CLARIFY_REQUIRED`、`CLARIFY_CLOSED`。用户报告 VM 全量结构比对通过，四张新表 `session_clarification`、`execution_turn_binding`、`clarification_transition`、`execution_context_snapshot` 均为空。

Windows 恢复证明与源库复核中的历史数据 SHA-256 均为 `f073449152b17314ad8eda2a5c1fca09253664dfb9374a1fa1b2e51ae261cef4`。用户报告 VM 迁移后摘要与此前完全一致，11 张历史表的 55 条记录全部保留。

| 历史表 | 迁移前后行数 |
| --- | ---: |
| `agent_execution` | 14 |
| `agent_tool_receipt` | 2 |
| `chat_message` | 21 |
| `conversation` | 10 |
| `knowledge_document` | 1 |
| `merchant` | 1 |
| `order_item` | 1 |
| `orders` | 1 |
| `product` | 1 |
| `refund` | 1 |
| `sys_user` | 2 |
| **合计** | **55** |

### 应用兼容性

`USER_VERIFIED_MANUAL_SMOKE`。用户报告 Java `/actuator/health` 和 Python `/health` 最终均为 `UP`。Python 曾因 Qdrant 连接失败未能启动，重启后通过健康检查。连接故障的进一步根因未核实。

| 人工检查 | 结果 |
| --- | --- |
| 用户登录 | PASS |
| 当前用户信息查询 | PASS |
| 历史会话列表 | PASS |
| 历史聊天消息 | PASS |
| 历史 Agent Execution | PASS |
| 订单列表 | PASS |
| 历史工具执行回执 | PASS |

### 已知历史缺陷

Execution ID 1 原为长期超时的 `RUNNING`，用户在业务备份前手工改为 `SUCCEEDED`。据用户报告，`execution_source=NULL`，无 `ASSISTANT` 消息及工具执行回执，`finished_at` 存在 UTC 语义异常。后续修正事务未满足执行来源及现场其他会话门禁，更新 0 行，未提交修正。该条登记为历史数据缺陷，恢复状态为未完成，排除在 Agent 成功执行证据之外。该记录已包含在备份基线中，V004 原样保留了它，迁移前后历史数据摘要一致。

## 历史执行手册

以下保留已完成迁移的操作记录，供审计和复现核对。

### 目标识别与 DBA Review

准备阶段，本地 `.env.java.local` 的 `DB_HOST`、`DB_PORT`、`DB_NAME`、`DB_USERNAME` 指向 `192.168.82.100:3306/shop_pilot`，应用登录用户名为 `shop_pilot`。主资源只有 `application.properties`。Spring 从环境变量绑定 JDBC 配置，仓库的主应用配置没有自动导入 `.env.java.local`。最终生效账号和服务健康状态见上节。

Java 本地配置的 Agent 入口为 `http://127.0.0.1:8000`。Python 使用启动环境中的 `JAVA_INTERNAL_BASE_URL` 调用 Java P01/P02 等内部接口，业务 MySQL 连接由 Java 管理。仓库的 Qdrant Compose 不定义 MySQL 服务。VM 的 `mysql8` 只有在 Unix socket 返回的实例 UUID 与 Windows 应用连接一致时才可作为备份源。测试实例历史 UUID 为 `9ca7fd2e-d98e-11f1-852c-9ea753048977`，用它做对照。

在可达 MySQL 的 Windows PowerShell 执行。先使用现有应用凭据取得实际数据库、`CURRENT_USER()`、版本与 UUID，再用经批准的独立 DBA 执行 Review。以下保留同一终端的非敏感目标变量供后续使用。

```powershell
Set-Location 'D:\Project\shop-pilot-ai'
$tool = (Resolve-Path .\database\tools\Invoke-V004.ps1).Path
$endpoint = @{ BusinessHost='192.168.82.100'; BusinessPort=3306; BusinessDatabase='shop_pilot' }
$app = Get-Credential -UserName 'shop_pilot' -Message 'Business MySQL application login'
try {
    $identified = & $tool -Mode Identify @endpoint -ApplicationCredential $app | ConvertFrom-Json
    $identified | ConvertTo-Json -Depth 12
    if ($identified.result -ne 'PASS') { throw 'Business identify stopped.' }
} finally {
    Remove-Variable app -ErrorAction SilentlyContinue
}
$identity = $identified.gates.target
$dbaAccount = Read-Host 'Approved DBA CURRENT_USER() e.g. root@%'
$business = $endpoint.Clone()
$business.ExpectedServerUuid = $identity.server_uuid
$business.ExpectedApplicationAccount = $identity.account
$business.ExpectedAccount = $dbaAccount
$dba = Get-Credential -UserName (($dbaAccount -split '@')[0]) -Message 'Approved business MySQL DBA'
try {
    $review = & $tool -Mode Review @business -MigrationCredential $dba | ConvertFrom-Json
    $review | ConvertTo-Json -Depth 12
    if ($review.result -ne 'PASS') { throw 'Business DBA Review stopped.' }
} finally {
    Remove-Variable dba -ErrorAction SilentlyContinue
}
```

Review 复用 V003 数量、父列和索引、检查表达式、DDL 权限、冲突、Binlog 和 TRIGGER 门禁。还记录 RUNNING 数量和应用或活跃会话数量。停写窗口要求两个值均为 0。DBA 须具备原迁移手册中的直接权限，并具有全局 `PROCESS` 以查看其他会话。Binlog 实际开启且信任函数创建者关闭时，复用全局 `SUPER` 门禁。两个触发器沿用创建会话为 DEFINER，迁移后须保留该 MySQL principal 和触发器主体表上的执行所需授权。DBA 登录凭据仅用于运维会话。

### 停写、备份、独立恢复

从实际入口暂停接收写请求和新 Agent 执行，等在途执行结束，然后按正常方式停止 Java 和 Python，暂停该库的批处理、定时任务及其他写入方。用现有运维方式确认服务与负载入口状态。发现残留 RUNNING、未知写入方或异常 Schema 就停止，保留证据。若暂停变更并恢复写入，重新安排窗口并生成一份新的业务库备份。

在 VM 准备下述目录。通过已有的共享目录或 SCP 原字节放入 `~/shoppilot-v004-tools/` 的 `v003_recovery.py`、`business_v004.py`，以及该目录下 `migrations/` 的 V001 至 V004 四个原始 SQL。使用已有 Docker 操作权限及 `mysql8` 的本机 root 账号。准备步骤会在允许的资源范围内启动无网络、无发布端口、带新命名卷的隔离 MySQL。

使用现有 SSH 连接传送时，可在 Windows 仓库根目录执行。

```powershell
$vm = Read-Host 'Existing VM SSH destination (user@host)'
ssh $vm 'mkdir -p "$HOME/shoppilot-v004-tools/migrations"'
if ($LASTEXITCODE -ne 0) { throw 'Cannot prepare VM tool directory.' }
scp .\database\tools\v003_recovery.py .\database\tools\business_v004.py "${vm}:shoppilot-v004-tools/"
if ($LASTEXITCODE -ne 0) { throw 'Cannot transfer recovery tools.' }
$migrations = Get-ChildItem .\database\migrations -File -Filter '*.sql' |
    Where-Object Name -Match '^V00[1-4]__' | Select-Object -ExpandProperty FullName
scp @migrations "${vm}:shoppilot-v004-tools/migrations/"
if ($LASTEXITCODE -ne 0) { throw 'Cannot transfer frozen migrations.' }
```

```bash
tool="$HOME/shoppilot-v004-tools"
read -r -p 'Windows Identify server UUID: ' source_uuid
read -r -p 'Existing VM socket CURRENT_USER() (e.g. root@localhost): ' source_account
work="$HOME/shoppilot-business-v003-$(date -u +%Y%m%dT%H%M%SZ)"
args=(--database shop_pilot --server-uuid "$source_uuid" --source-account "$source_account" --migrations "$tool/migrations")
python3 "$tool/business_v004.py" "${args[@]}" prepare "$work" \
  --verified-by "$USER" --writers-stopped --isolated-restore-approved &&
python3 "$tool/business_v004.py" "${args[@]}" check-source "$work"
```

首次连接采用 MySQL Unix socket 和隐藏输入。若 `mysql8` 的实例、账号或版本与审核目标不匹配，停止并确认真实部署。工具生成 `shop_pilot_v003.sql`、`v003_backup_manifest.json`、`v003_recovery_evidence.json` 和 `business_preapply.json`。准备流程使用 InnoDB 一致性快照备份完整数据，恢复后核对重复导出的 SHA-256、行数和对象清单。隔离容器从冻结 V001–V003 建立参考库，对照 11 张表的完整 `SHOW CREATE TABLE`。结构比较只去掉表级当前 `AUTO_INCREMENT` 计数，保留字段、生成表达式、索引、外键和 CHECK。额外或偏离冻结定义的业务对象需要差异评审。该阶段只在隔离实例运行 V001–V003。

`check-source` 复核业务源库与恢复证明的结构、业务表行数和独立数据摘要。真实 SQL 文件可能含敏感业务数据和密码哈希，只通过受控通道保存和传输原字节。提交审批时提供 Identify、DBA Review、恢复 JSON 和 pre-Apply JSON，以及备份路径和 SHA-256。持续保持停写。恢复 JSON 是执行证据，由批准的操作者生成与保管。

### 批准后 Apply 与验收

以下命令仅在用户确认**业务目标、停写、DBA 身份、备份 SHA-256 和恢复证据**之后执行。在同一 Windows 会话把三件所需文件放到受限目录，输入确认过的 SHA-256。脚本会把实际文件 SHA-256 与输入值及证据互相核对，并在执行 DDL 的同一 DBA 会话重新核对实例 UUID、账户、V003 结构指纹、实时行数、执行及会话状态和迁移门禁。

```powershell
$evidenceDir = Read-Host 'Restricted Windows folder with the business dump and JSON evidence'
$backupSha = Read-Host 'User-approved business backup SHA-256'
$dba = Get-Credential -UserName (($dbaAccount -split '@')[0]) -Message 'Approved business MySQL DBA'
try {
    $apply = & $tool -Mode Apply @business -MigrationCredential $dba -WritersStopped -MigrationApproved `
        -ExpectedBackupSha256 $backupSha -BackupFile (Join-Path $evidenceDir 'shop_pilot_v003.sql') `
        -RecoveryEvidence (Join-Path $evidenceDir 'v003_recovery_evidence.json') `
        -BusinessPreflight (Join-Path $evidenceDir 'business_preapply.json') | ConvertFrom-Json
    $apply | ConvertTo-Json -Depth 12
    if ($apply.result -ne 'PASS' -or $apply.mysql_output -notmatch 'SP_V004_DDL_FINISHED') {
        throw 'Apply completion not proven. Keep writers stopped and inspect the schema before further action.'
    }
    $verify = & $tool -Mode Verify @business -MigrationCredential $dba -ExpectedDefiner $dbaAccount | ConvertFrom-Json
    $verify | ConvertTo-Json -Depth 12
    if ($verify.result -ne 'PASS') { throw 'Business Verify stopped.' }
} finally {
    Remove-Variable dba -ErrorAction SilentlyContinue
}
```

V004 各条 DDL 会隐式提交。中途失败、超时或缺少完成标记时保留停写和备份，先核对已提交对象及当前数据，再单独评估修复或恢复。恢复应先在隔离实例验证，并另行批准后再指定业务目标。

Windows Apply 和 Verify 均 PASS 后，仍保持停写。在原 VM 会话运行最终结构和数据核验。该命令只在全新隔离实例创建空的 V004 参考结构，业务源库会话执行只读查询和数据导出。

```bash
python3 "$tool/business_v004.py" "${args[@]}" verify "$work" \
  --business-apply-complete --isolated-reference-approved
```

最终证据为 `business_postflight.json`。必须有 15 张表、214 列，四张新增表的完整结构匹配，23 个新增外键、14 个新增 CHECK、七种合法执行状态、两个不可变触发器及审核过的 DEFINER。全部 11 张历史表的行数和逻辑数据 SHA-256 必须与隔离恢复一致，四张新表在恢复应用前应为空。

### 恢复服务与业务冒烟

结构及数据证据通过后，用原运行配置恢复 Java 和 Python，保留迁移前已批准的功能开关。用真实既有账号和已知历史记录执行受控读取。若无有效 Bearer，先走现有登录界面。以下命令只输出 API 状态，凭据在本机隐藏输入。

```powershell
$base = 'http://127.0.0.1:8080'
$health = Invoke-RestMethod "$base/actuator/health" -ErrorAction Stop
if ($health.status -cne 'UP') { throw 'Business Health is not UP.' }
$token = Read-Host 'Existing business Bearer token' -AsSecureString
$conversation = [long](Read-Host 'Existing conversation ID')
$execution = [long](Read-Host 'Existing execution ID')
$paths = @('/api/v1/users/me', '/api/v1/conversations', "/api/v1/conversations/$conversation/messages",
           "/api/v1/agent-executions/$execution", '/api/v1/orders')
try {
    $headers = @{ Authorization = 'Bearer ' + [Net.NetworkCredential]::new('', $token).Password }
    foreach ($path in $paths) {
        $result = Invoke-RestMethod "$base$path" -Headers $headers -ErrorAction Stop
        if ($result.code -cne 'OK') { throw "Business smoke failed: $path" }
        "$path OK"
    }
} finally {
    Remove-Variable token,headers -ErrorAction SilentlyContinue
}
```

Health 须为 `UP`，并通过实际认证读取确认 MySQL 与 Redis 可用。当前 API 没有对外暴露工具回执查询。对有回执的历史执行，用 DBA 在已核对的业务库执行只读的 `SELECT tool_seq, tool_name, tool_status FROM agent_tool_receipt WHERE execution_id = <既有执行 ID> ORDER BY tool_seq;`，仅核对返回状态与顺序。VM 后验也已逐行读取并校验回执数据。完成后记录批准信息、Apply 完成标记、Windows Verify、VM 后验及真实业务冒烟结果，再关闭业务迁移事项。
