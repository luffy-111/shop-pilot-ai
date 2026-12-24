# Phase 12 Lite-04B 离线费用安全验收报告

2026-12-23 · 状态 OPEN · 仅供独立审查

## 基线

[PR #9](https://github.com/luffy-111/shop-pilot-ai/pull/9) 标准合并后，main、origin/main 同为 `08d492688160f5b8cd59620efa354102883c47dd`，[Offline #26](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51302856566) 成功。建分支前工作区干净，无开放 PR，无尚未合入 main 的远端跟踪分支。保留本地审计分支、保护点 70cd891 和 v1.1.0 指向的 cd6f2fb。开发分支 `fix/phase12-lite-04b-offline-cost-guard`。

## 问题、决策与证据

| 项目 | 修复前问题 | 本轮验证 |
| --- | --- | --- |
| P0-01 用量 | 缺失用量仍可能成功，上一调用与当前响应没有身份隔离 | PASS。校验当次响应 ID 和终止块。缺失、空、负数、布尔、非整数、矛盾总量、串流、重放、超限、503、超时和中断均拒绝。终止块后未收到 DONE 也失败，保留已验证用量 |
| P0-02 向量 | 检索共用可联网的普通客户端，未读用量 | PASS（模拟传输）。独立门禁和一次认领，校验 total_tokens、模型、维度和数量。未授权时没有普通客户端回退，故障无重试，拒绝后续认领。真实输入 Token 硬上界 BLOCKED |
| P1-03 身份 | 格式正确即可接受未知模型 | PASS（可见标识）。仅批准 deepseek-flash 到同名响应。每块检查，拒绝空、缺失、别名或版本变化。未验证不可见的后台换版 |
| P1-04 分词 | 缺固定本地参考 | PASS（独立预检）。模型仓官方配套模板及词表，固定 8 个样本。单轮、多轮、工具、结构化、Unicode、特殊标记、空、超长分别为 6、16、307、50、9、16、4、32773 Token，序列摘要与解码复跑一致 |
| 预算与失败 | 只验证 Worker 预算不足以证明实际派发与失败保留 | PASS（执行内）。共享 P01 私有状态限制 4 次 Chat、1 次查询。BILLING_UNKNOWN 后禁止新派发。J01 规划、复核、主模型故障各保留一次失败记录，不重新规划，不执行工具。Mockito 验证 8 次各 29 分累计 232 分，第 9 次拒绝 |

详见 [费用约束和 ADR](PHASE12_COST_SAFETY.md)。仅在普通模式保留原超时后回退的预算测试，Demo 新增更严格的派发后故障封锁断言。旧 Demo 流夹具独立返回用量，现按官方终止块格式生成。普通响应合同、索引策略和 Java 业务代码未改。

## 验证记录

- 修复前专项复现有 9 项失败（中断、异常、重复身份及第 5 次派发等），身份负例中另有 5 项失败。向量门禁测试初次缺少构造参数，随后缺失用量测试因正常夹具继承了 usage 而误放行，已明确移除该字段再验。
- 首次合并定向测试 305 通过，随后新增 J01 三种失败点单测 3 通过。Quick 为 Python 236、Java 36、前端 12，Contracts 为 Python 111、Java 14，均 PASS。
- 首轮 Offline 的 Python 收集早于最后 3 个用例，5212 通过。最终完整复跑 PASS，Python 5215、J01 TCP 15、Java 2532、前端 12、构建成功，耗时 220.32 秒。较基线新增 Python 49、Java 1，另有 8 个独立分词样本。
- 保留 KNOWN R01-on、R03-on、R06-off、R06-on、R09-on、R10-on 和 OBSERVE K06、K07。各套件存在重叠，不累加。完整执行命令为 `pwsh -NoProfile -File scripts/check.ps1 -Suite Offline`，可分别替换为 Quick、Contracts。预检命令和制品摘要见费用文档。仅校正被忽略的本地虚拟环境 home 到现有 Python 3.11.9。
- 远端 CI 在本报告提交时尚未运行。[分支 Actions](https://github.com/luffy-111/shop-pilot-ai/actions/workflows/offline.yml?query=branch%3Afix%2Fphase12-lite-04b-offline-cost-guard) 需按最终 Head 复核。PR 只运行 Quick 和 Contracts。完整 Offline CI 通过前不得关闭。独立分词预检不在 GitHub 默认套件内。

## 变更索引

- 1b17e94、99fdb58 涉及 `agent-python/app/clients/qwen_provider.py`、`app/schemas.py`、`app/workers/agent_worker.py` 和 Python 测试目录中的 demo_stream.py、lite02_peer.py、test_demo_cost.py、test_knowledge_answering.py、test_v1_1_batch02_catalog_tools.py。
- 2d84c43 涉及 `agent-python/app/knowledge/` 下的 http.py、indexing.py、retrieval.py，以及 test_knowledge_answering.py、test_knowledge_retrieval.py。
- 149eccb 新增 [分词预检](../scripts/check_lite04b_tokenizer.py)。02c1e95 补充 test_demo_cost.py 和 [DemoPolicyTests.java](../backend-java/src/test/java/com/shoppilot/backend/service/DemoPolicyTests.java)。
- 文档包括本报告、[专项交接](PHASE12_HANDOFF.md)、[费用约束](PHASE12_COST_SAFETY.md) 和 [统一交接](CURRENT_PROJECT_HANDOFF.md)。

## 未完成事项

未调用真实 Chat、Embedding、Rerank，未执行真实索引或数据库联验。未连接生产、未执行 V005、未开通账号或入口、未修改标签、未合并或部署。未证明供应商计费硬上界、跨进程派发幂等和持久化的逐次未知费用对账。Lite-04C 须先复核价格、模板、版本、输出语义、账户硬限额与取消后的账单行为，明确单独授权前不得真实出站。

## 后续审查与 R1 修订追踪（保留原始审计证据）

- 2026-12-23，Codex 对旧 HEAD `491115d`（[PR #10](https://github.com/luffy-111/shop-pilot-ai/pull/10)，[Offline #28](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51312867466)）执行独立代码审查，结论为 **`CHANGES_REQUIRED`**，指出两项缺陷：
  1. **P1**：`agent-python/app/knowledge/indexing.py` 对 Demo Embedding 响应使用默认 `json.loads`，未拒绝重复 JSON 字段与非标准数值，导致如 `{"usage":{"total_tokens":8193,"total_tokens":0}}` 可绕过用量上限并接受异常向量。
  2. **P2**：超长请求（>32768 字节）在进入 HTTP 传输层前被拒绝时，Worker 保守记入 `model_count=1` 与 1 条失败记录，但内部观测模型未区分逻辑调用尝试与实际 HTTP 传输派发尝试。
- 以上原始问题与 Run #28 历史记录均予完整保留。Gemini 接手实施的 R1 独立复现、最小修复、原始字节级专项测试及全量回归详见 [Lite-04B-R1 报告](PHASE12_LITE04B_R1_REPORT.md)。
