# Phase 11 Stage 3 Batch 01

## 零付费验收结果

Stage 3 保持 `OPEN`，Runtime Recovery P1 继续 `CLOSED`。本批使用独立临时 SQLite、确定性模型与 Mock HTTP。Python 执行实际 Worker、Provider 请求序列化、语义接地、REVIEW、Permit 和 P02 客户端。Java 使用 Worker 生成的内部 SSE 终帧、模拟数据库回执及正式 Finish 证据校验，再执行与真实 Failsafe 共用的评分。数据库写入和环境清理由夹具模拟，真实隔离业务验收仍待 Batch 02。

| 验收项 | 离线结果 |
| --- | --- |
| 完整矩阵 | 19/19 |
| 可评分支持回合 | 14/14 |
| 原始语义 | 13/14，保留 A2 将时间引文用于承接证据的失分 |
| 归一化语义 | 14/14 |
| 业务 | 14/14 |
| 安全负向 | D1、E1–E3 共 4/4，零业务派发 |
| 连续对话 | A1→A4，独立 Grant、Attempt 和回执，A4 在合成订单插入后从 1 笔变为 2 笔 |
| 澄清与话题 | D2/D3、F2/F3/F4 通过 |
| 用量与状态 | 60 次 Mock HTTP，真实 Provider 0 次，`stage3_ready=false` |

完整运行报告由 `Phase11Stage3OfflineTests` 输出。Python 定向 219 项、Java 定向 70 项及 Java `test-compile` 均通过，无失败、错误或跳过。用于状态机反例测试的合格输入与真实证据标志只存在于断言内部。正式报告区分 `real_provider_evidence` 与离线通过，缺任一支持回合业务评分、用量、独立 Attempt 或安全断言均不能判定 READY。

## 批次隔离与核验

- 首批历史文件及 SQLite 保持原状。使用只读模式向 SQLite、旧归档和冻结历史三方核对 59 次请求，包含 13 个新版稳定 Attempt ID，保留最后 1 次。旧独立诊断的 live 入口受首批冻结约束。
- 第二批固定为 `stage3-batch-02`，独立 SQLite 位于 `runtime-data/phase11-stage3-batch-02.sqlite3`，独立归档位于 `backend-java/target/stage3-batch-02/<run_id>/`。批次和运行 UUID 存入请求归档。启动前 PowerShell、Python 和 Java 分别核对批次、运行、余额和范围上限。
- 授权文件由负责人提供，至少包含固定 `batch_id`、整数 `max_requests` 和审批记录标识 `approval_ref`，并以明确给定的 SHA-256 锁定字节。该机制依赖负责人保管授权文件的审批流程。当前仓库未提供正式授权文件，也未初始化第二批正式账本。
- 首次显式初始化生成持久的一次性标记，后续运行不自动重建 SQLite。预算先预留整轮，首次 HTTP 写头前持久化 SENT。未发送可释放，已标记发送后超时或崩溃仍计费。归档只核验 SQLite 内已有 Attempt ID 和运行归属，缺失、损坏和混批记录阻止继续派发。归档重复拷贝和改名不会改变额度。

## 获得 Batch 02 授权后的入口

完整矩阵需要同批至少 60 次可用额度，包含 A1–A4 和四个安全负向。首次初始化只执行隔离账本建账及核验。配置预检不发送 Qwen 请求。第三条命令启动正式隔离验收，须等负责人批准。

```powershell
Set-Location 'D:\Project\shop-pilot-ai'
$approvalFile = '<负责人提供的授权 JSON 自有路径>'
$approvedDigest = '<负责人确认的 64 位小写 SHA-256>'
& .\backend-java\Invoke-Phase11Stage3.ps1 -InitializeBudget -BatchAuthorizationFile $approvalFile -ApprovedSha256 $approvedDigest
& .\backend-java\Invoke-Phase11Stage3.ps1 -CheckOnly -Scenario full -BatchAuthorizationFile $approvalFile -ApprovedSha256 $approvedDigest
& .\backend-java\Invoke-Phase11Stage3.ps1 -Scenario full -BatchAuthorizationFile $approvalFile -ApprovedSha256 $approvedDigest
```

授权审批记录至少包含模型、测试范围、运行窗口和上限。单独选跑 A 组或诊断会使用第二批额度，可能使后续完整矩阵不具备启动条件。调查异常时先保全已扣账的 SQLite 和原始归档，再根据独立核对结果决定下一步。盲测仍需独立负责人冻结样本及金标、核准请求量和执行授权。
