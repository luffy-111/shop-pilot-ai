# ShopPilot AI V004 Batch 01 工程交付与验收

本文保留 Batch 01 工程交付记录。当前测试库验收见 [Batch 02-B](V004_BATCH02_B2_MIGRATION.md#当前状态)，业务库与 V004 数据库迁移阶段的关闭证据见 [Batch 02-C](V004_BATCH02_C_BUSINESS.md#最终验收与关闭)。

## A. Git 基线

开发前分支 `main`，HEAD `41f42776880505030d59b09a1628a637f0d2cfd9`。工作区含 1 个已跟踪修改、8 个未跟踪文件，暂存区为空。开发前后比对这 9 个文件的 SHA-256，全部一致。已有改动包括 Phase 11 计划与设计、可信上下文 Python 实现、四个 Java 上下文类、TurnContextMapper 和 V004 SQL。

## B. V004 Schema Contract

[V001](../database/migrations/V001__initial_schema.sql) 建立十张核心表，[V002](../database/migrations/V002__add_execution_source.sql) 增加执行来源列，[V003](../database/migrations/V003__add_agent_tool_receipt.sql) 增加 12 列工具回执表。[V004](../database/migrations/V004__add_trusted_turn_context.sql) 是新增表、触发器和状态 CHECK 的结构依据。专项测试直接从这些原始迁移构建 [Schema 契约](../backend-java/src/test/java/com/shoppilot/backend/persistence/V004SchemaContract.java)。读入过程提取定义并检查每个版本文件唯一性。

| 新表 | 列 | 主键 | 显式唯一索引 | 显式普通索引 | 外键 | CHECK |
|---|---:|---|---|---|---:|---:|
| [session_clarification](../database/migrations/V004__add_trusted_turn_context.sql#L4) | 25 | `id` | scope、active、step、successor、message、claimant、consumer | `idx_clarification_expiry` | 8 | 5 |
| [execution_turn_binding](../database/migrations/V004__add_trusted_turn_context.sql#L85) | 24 | `execution_id` | owner_execution、user_message、user_seq、dispatch_attempt | 无 | 6 | 5 |
| [clarification_transition](../database/migrations/V004__add_trusted_turn_context.sql#L157) | 12 | `clarification_id, to_version` | 无 | `idx_clarification_transition_execution` | 3 | 2 |
| [execution_context_snapshot](../database/migrations/V004__add_trusted_turn_context.sql#L187) | 18 | `execution_id` | scope | `idx_context_history`，`source_user_seq DESC` | 6 | 2 |

契约逐列核对名称、顺序、类型、长度、精度、无符号、NULL、默认值、字符集、排序规则和额外属性。在新增表中，`invalid_answer_count` 显式默认 `0`，`active_conversation_id` 是 STORED 生成列，其 CASE 表达式也参与比较。索引校验包含列顺序、升降序、唯一性、可见性和 BTREE。InnoDB 自动生成的普通索引必须与某个已声明外键的本地列组一致。外键核对本地和目标列的顺序、目标表所在库及删除、更新动作。V004 外键未显式声明删除或更新动作，按 InnoDB 的 RESTRICT／NO ACTION 等价行为校验。

CHECK 校验包含名称、启用状态和表达式。归一化处理 MySQL 的引用和冗余括号格式，保留字面值和表达式优先级。`agent_execution.ck_execution_status` 使用 V004 中完整的 `status IN ('RUNNING', 'SUCCEEDED', 'PARTIAL', 'FAILED', 'INTERRUPTED', 'CLARIFY_REQUIRED', 'CLARIFY_CLOSED')`。其他执行约束继承 V001。

新增表共有 79 列，V004 完整库预期 15 表、214 列。结构检查按定义逐项验证。

## C. 文件清单

| 变更 | 文件 |
|---|---|
| 新增 | `AuthV004IT.java`、`V004SchemaContract.java`、`SchemaExpression.java`、`V004SchemaContractTests.java` |
| 新增 | `AuthIntegrationTarget.java`、`P01IntegrationPreflight.java` |
| 修改 | `AuthLoginIT.java`、`AuthP01EnvironmentIT.java`、`AuthP01HttpIT.java`、`AuthRedisIT.java`、`LegacySchema.java`、`MySqlConnectionIT.java` |
| 新增 | 本文 |

Java 文件均在 `backend-java/src/test/java/com/shoppilot/backend/persistence`。Maven POM、生产源代码和迁移 SQL 保持原样。

## D. 专项覆盖

| 用例 | 验证 |
|---|---|
| `exposesTheFullV004ContractInMySql` | 库、专用账号、UTC、基线、四张新表、列、索引、外键、CHECK 和完整触发器 |
| `clarificationTransitionRejectsUpdateAndRetainsOriginalRow` | 审计记录更新被数据库拒绝，重读完整记录 |
| `executionContextSnapshotRejectsUpdateAndRetainsOriginalRow` | 快照更新被数据库拒绝，重读完整记录 |
| `storesEveryDeclaredExecutionStatusAndRejectsUnknownStatusWithoutResidue` | DDL 声明的所有状态成功写入，非法状态拒绝且无行残留 |
| `storesAnOwnedGraphAndEnforcesScopeUniquenessAndRequiredFields` | 四表关系、生成列、默认值、活动澄清唯一性、跨会话 FK、非空、绑定 CHECK |

## E. 不可变触发器

两个定义均为 `BEFORE UPDATE FOR EACH ROW`。审计触发器执行 `SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Clarification transition is immutable'`。快照触发器执行 `SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Execution context snapshot is immutable'`。元数据校验比对各自的事件、时机、作用表、行级和完整正文。

两项真实行为用例分别插入合法夹具，更新原本允许的新理由或策略值，断言 JDBC 底层 `SQLException` 的 SQLState `45000`、MySQL 编号 `1644` 和对应消息。再按归属及主键重查整条记录，与原始列值对比。

## F. CHECK 与关系

状态用例从迁移获得允许集合，逐个插入和重查。非法状态符合其他执行约束，用例要求 SQLState `HY000`、MySQL `3819`，且错误指明 `ck_execution_status`。通过专属 request ID 和商家 ID 验证没有遗留非法记录。关系用例区分重复键 `1062`、跨会话外键 `1452`、非空 `1048` 和绑定 CHECK `3819`，逐项检查实际 SQLException 和诊断。

## G. 夹具与清理

用例先核验连接身份与 Schema，再在单个 InnoDB JDBC 事务中创建 UUID 专属商家、用户、会话、执行、消息、澄清、绑定、审计与快照。绑定可引用澄清，审计引用绑定与澄清，快照引用绑定与澄清。澄清父记录和继承快照的自引用未在本批夹具创建。若将来加入自引用夹具，须先删子记录再删父记录。

清理顺序为快照 → 审计 → 绑定 → 澄清 → 消息 → 执行 → 会话 → 用户 → 商家。删除前核对已登记商家 ID 与专属 UUID。事务始终回滚，再按 UUID 和内部商家 ID 检查残留。用例开始时报告 UUID，清理失败时附该标识和已知 ID。专项夹具仅使用 MySQL，Redis 仍由现有隔离测试独立验收。

## H. 历史 P01 和认证兼容

核心十表的全字段、索引、外键和 CHECK 仍逐项比较，核心 `agent_execution` 的状态表达式随版本选择。历史 P01 实库前置精确接受 V002、V003、V004 的完整表集合，部分应用、缺失核心表或意外表都会失败。V003 回执与 V004 扩展对象由专项结构验收检查。其他历史消费者的核心查询只排除已声明的迁移扩展表。AuthLogin 和 AuthRedis 在写 Redis 键前读取服务端连接信息并核实 DB 15。

## I. Failsafe 执行顺序

`AuthP01EnvironmentIT` 从专用配置独立建立只读预检，输出 `target/b1-phase2/preflight.json`。`AuthP01HttpIT` 使用自己的已批准 JDBC、Redis 连接，在写夹具前调用相同预检。HTTP 证据包含该次调用的结果，输出到 `http-results.json`。两个文件都是产物，运行路径没有文件存在性门槛或跨类排序要求。HTTP 夹具创建前检查本地 Python Runner 路径。

## J. Batch 01 运行结果

离线 Maven `test-compile` 通过。定向 `V004SchemaContractTests` 3 项通过。全量普通回归 `2295` 项通过，失败、错误及跳过均为 `0`，比基线增加 3 项。定向结果已包含在全量总数中。真实 MySQL、Redis、迁移、Failsafe 执行结果均待下一阶段。

## K. Batch 01 交接时待核验

Batch 01 交接时，MySQL 8.0.46 元数据格式、触发器可见性、真实拒绝错误及事务回滚仍需实库取证。专用账号必须能读取目标触发器定义。完整 `auth-integration` 会选中 `AuthV004IT`，因此在 V003 上使用历史类的显式选择器。后续实库验收结论见本文开头的 Batch 02 链接。

## L. Batch 01 交接命令（历史）

待独立授权后，在普通 Windows PowerShell 执行。第一步先核实当前库和 DDL 状态，只有确认 V004 未应用且无冲突才按仓库已有的手工流程应用原始 SQL。完整应用后再运行以下命令。发生断言、约束或清理失败时命令立即停止。

```powershell
& {
    $ErrorActionPreference = 'Stop'
    $root = 'D:\Project\shop-pilot-ai'
    $mvn = 'D:\maven_box\apache-maven-3.9.15\bin\mvn.cmd'
    $required = @('AUTH_TEST_DB_PASSWORD','AUTH_TEST_REDIS_PASSWORD')
    $previous = @{}
    foreach ($key in ($required + @('AUTH_TEST_REDIS_USERNAME','JAVA_HOME'))) {
        $previous[$key] = [Environment]::GetEnvironmentVariable($key,'Process')
    }

    Push-Location -LiteralPath (Join-Path $root 'backend-java')
    try {
        $values = @{}
        $lines = [IO.File]::ReadAllLines((Join-Path $root '.env.java.local'))
        foreach ($key in $required) {
            $pattern = '^\s*(?:export\s+)?' + [regex]::Escape($key) + '\s*=(.*)$'
            $entries = @(foreach ($line in $lines) {
                $match = [regex]::Match($line, $pattern)
                if ($match.Success) { $match.Groups[1].Value }
            })
            if ($entries.Count -ne 1) { throw "$key missing or duplicated" }
            $value = $entries[0].Trim()
            if ($value.Length -gt 0 -and $value[0] -in @([char]34,[char]39)) {
                if ($value.Length -lt 2 -or $value[-1] -ne $value[0]) {
                    throw "$key invalid quotes"
                }
                $value = $value.Substring(1,$value.Length-2)
            } elseif ($value.StartsWith('#') -or $value -match '\s#') {
                throw "$key invalid syntax"
            }
            if ([string]::IsNullOrWhiteSpace($value) -or $value.IndexOf([char]0) -ge 0) {
                throw "$key invalid or empty"
            }
            $values[$key] = $value
        }
        foreach ($key in $required) {
            [Environment]::SetEnvironmentVariable($key,$values[$key],'Process')
        }
        [Environment]::SetEnvironmentVariable('AUTH_TEST_REDIS_USERNAME',$null,'Process')
        $env:JAVA_HOME = 'D:\Java\jdk-17'

        $common = @('-o','-B','-ntp','-Pauth-integration',
            '-Djunit.jupiter.execution.parallel.enabled=false',
            '-DargLine=-Djdk.httpclient.disableRetryConnect=true -Djdk.httpclient.enableAllMethodRetry=false')
        $integration = @('test-compile','failsafe:integration-test','failsafe:verify')

        & $mvn @common '-Dit.test=AuthV004IT' @integration
        if ($LASTEXITCODE -ne 0) { throw "AuthV004IT failed: $LASTEXITCODE" }

        & $mvn @common '-Dit.test=AgentToolEvidenceIT' @integration
        if ($LASTEXITCODE -ne 0) { throw "V003 regression failed: $LASTEXITCODE" }

        & $mvn @common verify
        if ($LASTEXITCODE -ne 0) { throw "auth-integration failed: $LASTEXITCODE" }
    } finally {
        foreach ($key in $previous.Keys) {
            [Environment]::SetEnvironmentVariable($key,$previous[$key],'Process')
        }
        Pop-Location
    }
}
```

仅在 V003 上验证历史兼容时，在相同凭据注入范围内改为以下 Maven 调用，暂不运行 V004 专项。

```powershell
& $mvn @common '-Dit.test=AuthLoginIT,AuthP01EnvironmentIT,AuthP01HttpIT,AuthRedisIT,AgentToolEvidenceIT' @integration
```
