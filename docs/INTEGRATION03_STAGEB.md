# Integration 03 Stage B 真实 Provider 联验报告

**验收日期：2026-12-06**
**Git 基线：`main` / `2b2082225c8c5e8984958c85af866d7a68f378d7`**
**最终判定：Integration 03 Stage B PASS（授权范围内）**

## A. 实际执行环境

| 项目 | 实际值 |
|---|---|
| 主机 | Windows 11 Pro，本机运行 Vue、Java、Python |
| JDK | 17.0.18 |
| Node | 24.15.0 |
| Python | 3.11（`agent-python/.venv`） |
| Java 框架 | Spring Boot 4.1.2 |
| MySQL | 8.0.46，`192.168.82.100:3306/shop_pilot_auth_test`，会话 `+00:00` |
| Redis | `192.168.82.100:6379`，DB 15 |
| Qdrant | v1.20.2，`http://127.0.0.1:6333`，SSH 隧道 |
| 专用集合 | `shoppilot_i03b_it_9f6269a403f34e9280b8615b55f8bd94` |
| 知识配置 | `knowledge-hybrid-v1`、`zh-lexical-v1`、dense 1024、sparse 启用 |
| 凭据注入 | 负责人通过本机隐藏输入写入用户级环境变量；本报告不记录任何凭据 |

执行顺序：

1. 只读预检：Git、MySQL、Redis、Qdrant、端口与依赖。
2. 零付费 dry-run：使用同一 Java、浏览器、Qdrant 和存储链路，Provider 为 fixture；通过。
3. 唯一一次 live-run：真实 Qwen、Embedding、Rerank；通过。
4. 清理与基线恢复。

Stage A 未重跑。Integration 02 未重跑。

## B. 真实文档索引结果

通过浏览器上传单分块合成 Markdown：

- 文件名：`int03b-memberday.md`
- 大小：129 字节
- 内容：北辰门店会员日为每月 17 日，会员日全场八八折；该规则仅适用于北辰门店。

| 检查 | 结果 |
|---|---|
| V17 上传 | HTTP 201，`document_id=61`，`READY`，`index_attempt=1`，`chunk_count=1` |
| Java 原件 | 已保存为 32 位十六进制 `.md`，验收后删除 |
| J02 索引 | 真实 Embedding 1 次；J02 INDEX P01 计数 1 |
| Qdrant 写入 | 1 个点，dense 1024，sparse 存在 |
| V19 详情 | 与上传响应一致，`READY` |
| 浏览器状态 | 列表与详情均显示“索引就绪” |

Qdrant 点证据：

```text
chunk_id=8a776774-7c81-5854-b61f-d1ab94769907
document_id=61
merchant_id=7071
index_attempt=1
heading=null
page=null
source_proof=present
```

## C. 真实知识检索与问答结果

浏览器问题：

```text
知识库：北辰会员日规则是什么？
```

实际链路：

1. 真实 Qwen 工具调用，`finish_reason=tool_calls`，工具 `search_store_knowledge`。
2. 真实查询 Embedding 1 次。
3. Qdrant hybrid 检索，返回本轮专属文档。
4. 真实 Rerank 1 次，候选 1 条。
5. P05 来源核验 8 次请求、8 次 HTTP 200。
6. 真实 Qwen 最终引用，`finish_reason=stop`。
7. Java Finish 锁定并复核文档，提交助手消息与来源快照。
8. 公开 SSE 顺序：`status → sources → delta → done`。

最终证据：

| 字段 | 值 |
|---|---|
| Conversation ID | `8799` |
| Execution ID | `4964` |
| Assistant Message ID | `7891` |
| Execution 状态 | `SUCCEEDED` |
| `persisted` | `true` |
| 耗时 | 8619 ms |
| Token | prompt 720 / completion 291 |
| 来源 | `document_id=61`，`int03b-memberday.md`，`page=null`，`heading=null` |
| 浏览器刷新 | 参考来源仍显示同一文档 |

回答由 Java 从已提交原文摘录构造，内容与文档事实一致：

```text
以下为门店知识库原文摘录，仅供规则参考，不代表当前经营数据。
[1] # 北辰会员日规则

北辰门店会员日为每月 17 日，会员日全场八八折；该规则仅适用于北辰门店。
```

## D. Provider 实际请求次数

独立账本：

```text
backend-java/target/v1-integration03/20261206-195517-014-stageb/provider-ledger.jsonl
```

| # | Provider | Model | 阶段 | 请求数 | HTTP | 结果 |
|---:|---|---|---|---:|---|---|
| 1 | Embedding | `text-embedding-v4` | 文档索引 | 1 | 200 | 1 个输入、1 个向量 |
| 2 | Qwen | `qwen3.7-plus` | 工具调用 | 1 | 200 | `tool_calls`，`search_store_knowledge` |
| 3 | Embedding | `text-embedding-v4` | 查询 | 1 | 200 | 1 个输入、1 个向量 |
| 4 | Rerank | `qwen3-rerank` | 重排 | 1 | 200 | 1 个候选、1 个排序结果 |
| 5 | Qwen | `qwen3.7-plus` | 最终引用 | 1 | 200 | `stop`，`{"citations":[1]}` |

汇总：

- Qwen：**2 次**（授权上限 2）
- Embedding：**2 次**（授权上限 2）
- Rerank：**1 次**（授权上限 1）
- 合计：**5 次**（授权上限 5）
- `refused=0`，`failed=0`，`stopped=false`
- 无自动重试；账本未出现额外 `reserved`
- 未修改 Phase 11 Stage 3 预算账本

## E. Token 与其他 Provider 用量

Qwen 两次调用的实际用量：

| 调用 | prompt tokens | completion tokens | finish_reason |
|---|---:|---:|---|
| 工具调用 | 334 | 245 | `tool_calls` |
| 最终引用 | 386 | 46 | `stop` |
| 合计 | **720** | **291** | — |

总 Token：**1011**。

Embedding 与 Rerank 的当前生产客户端不暴露 `usage` 字段，本轮只按实际请求计数，不虚构 Token 用量。未为获取账单用量追加任何 Provider 请求。

## F. Qdrant、P05、Finish、SSE、V14/V16 与浏览器证据

### Qdrant

- 服务版本 1.20.2；集合 dense=1024、sparse=true。
- 本轮点数 1；payload 的 `merchant_id`、`document_id`、`index_attempt`、`index_config_id` 与 MySQL 一致。
- `source_proof` 存在且为 64 位十六进制。
- 无旧尝试残留。
- 验收后专用集合已删除；Qdrant 仅保留验收前已有的 `shoppilot_knowledge_hybrid_v1`。

### P05 与 Java Finish

- P05：8 次请求，8 次 HTTP 200。
- J02 INDEX P01：1 次。
- Java Finish 提交后：
  - `agent_execution` 4964：`SUCCEEDED`，`model_name=qwen3.7-plus`，工具 `search_store_knowledge`，工具状态 `SUCCEEDED`。
  - `chat_message` 7891：`ASSISTANT`，正文为原文摘录，来源快照包含文档 61。
  - 来源未混入其他商家或其他文档。

### 公开 SSE

```text
seq=1 status   execution=4964 conversation=8799 stage=accepted
seq=2 sources  document=61 chunk=8a776774-7c81-5854-b61f-d1ab94769907
seq=3 delta    北辰门店会员日为每月 17 日，会员日全场八八折……
seq=4 done     SUCCEEDED persisted=true assistant_message_id=7891
```

- 四帧 `execution_id`、`conversation_id`、`requestId` 一致，`seq` 连续。
- `done` 的 Token 与 `agent_execution` 一致（720/291）。
- `assistant_message_id=7891` 与 V14、V16 一致。

### V14/V16 与浏览器

- V14 执行详情：`SUCCEEDED`、`conversation_id=8799`、`assistant_message_id=7891`。
- V16 消息：`USER` → `ASSISTANT`，助手正文与 SSE `delta` 一致，来源与 `sources` 帧一致。
- 浏览器参考来源显示 `int03b-memberday.md`；刷新后仍一致。
- 证据文件：
  - `browser-evidence.json`
  - `browser.log`
  - `java.out.log`
  - `python.log`

SSE 证据使用 Vite 代理旁路采集，未使用 Chrome 调试接口。

## G. 环境清理结果

| 项目 | 结果 |
|---|---|
| MySQL 15 张测试表 | 全部恢复 0 行 |
| Redis DB 15 | 0 键 |
| 本轮 Grant | 无残留（`registry=0/0/0`，`shared_pool=CLOSED`） |
| 本轮 Qdrant 集合 | 已删除并确认不存在 |
| 合成文档 | 已删除 |
| 临时 Java / Python / Vite / 浏览器 | 已退出；无本轮残留进程 |
| SSH 隧道 | 3306 与 6333 保持原样 |
| 其他 Qdrant 集合 | 未修改 |
| `shop_pilot` | 未连接、未写入 |
| Redis DB 14/0 | 未操作 |
| V003/V004 | 未修改 |

说明：第一次 dry-run 因 PowerShell 把 Qdrant 客户端警告当作终止错误，Java 收尾被中断，留下 1 个商家、1 个用户、1 个会话、1 次执行、2 条消息、1 个文档、1 个 Redis 登录键和 1 个原件。已按精确 ID 与精确前缀清理，随后重新 dry-run 与 live-run 均自动恢复基线。该问题属于验收脚本的 PowerShell 原生标准错误处理，不是业务缺陷；启动脚本已改为 `Start-Process` 分离 stdout/stderr。

## H. Git 状态

- 验收开始前：工作区干净，HEAD `2b2082225c8c5e8984958c85af866d7a68f378d7`。
- 验收结束后：`git status` 干净；联验脚本、账本、日志和证据均位于被忽略的 `backend-java/target/` 与 `frontend/node_modules/.cache/`。
- 本报告为新增未跟踪文档；未 Commit、未 Push。
- V003/V004 哈希与 HEAD 一致。
- 未修改 Phase 11 Stage 3 预算账本。

## I. Integration 03 最终验收状态

| 项目 | 状态 |
|---|---|
| Integration 03 Stage A | PASS（沿用负责人交接结论，本轮未重跑） |
| Integration 03 Stage B | **PASS** |
| Integration 03 总体 | **PASS（本轮授权范围）** |
| Integration 02 | PARTIAL，保持原状，未重跑 |
| Phase 11 Stage 3 | **OPEN**，未改变 |
| Phase 10 生产启用 | **NOT_READY**，未改变 |

本轮证明的是“单文档、单问题、全部真实 Provider”的联合链路，不等同于生产就绪，也不关闭 Phase 11 Stage 3。

## J. Integration 04 需要处理的具体问题

1. **验收脚本收敛**：Stage A 与 Stage B 各有一套 `target/` 内脚本；建议合并为一个可参数化的验收入口，避免路径和副本分叉。Stage A 启动脚本仍使用 `*>`，可能重现 PowerShell 原生 stderr 终止问题；其浏览器脚本还有 `sources: null` 与 `[]` 的历史断言差异。
2. **真实 Provider 覆盖扩展**：本轮只覆盖 1 个 Markdown 文档、1 个问题。Integration 04 应在获得新授权后覆盖 PDF、真实 Embedding、无命中拒答、跨商家隔离、重索引/旧尝试、并发与超时。
3. **用量可观测性**：Embedding/Rerank 生产客户端未暴露 `usage`；如 V1 需要成本看板，应增加不改变业务语义的观测钩子。
4. **检索质量与拒答阈值**：单文档命中不能证明多文档召回、排序和拒答质量；需要独立评测集与阈值评估。
5. **延迟与体验**：单问题 8.6 秒；需要加载阶段提示、超时文案和可取消体验。
6. **Qdrant 本地 HTTP 警告**：验收使用 loopback + API key，客户端会告警；生产必须使用 HTTPS 或明确的本地部署策略。
7. **Phase 11 Stage 3**：真实 Qwen 语义验收仍为 OPEN，A3/A4 尚无完整真实证据；不得因本轮知识链路通过而关闭。
8. **证据归档**：当前证据位于 `target/`，会被清理；Integration 04 应把脱敏账本、日志和摘要归档到持久目录。

## K. V1 Final 待优化事项

1. 知识回答从“固定原文摘录 + 免责声明”升级为带引用的自然语言回答，同时保持 Java 原文复核与来源快照。
2. 知识库上传、索引进度、失败重试、文档详情与引用展示的统一体验。
3. Provider 调用次数、Token 与耗时在开发/验收视图中的可见性。
4. 多轮上下文、主动澄清和自然语言知识意图路由的产品化（受 Phase 11 状态约束）。
5. 移动端布局、无障碍、错误态和长回答滚动体验。
6. 生产化准备：Dockerfile、Docker Compose、环境分离、数据库迁移、ARM64 兼容、日志与指标、容量评估、安全复核。
7. 统一 E2E 验收与 CI，避免依赖人工 PowerShell 会话和 `target/` 临时脚本。

## 最终结论

Integration 03 Stage B 在负责人授权的 5 次真实 Provider 预算内一次通过：Qwen 2 次、Embedding 2 次、Rerank 1 次，无重试、无超限、无失败请求。文档索引、真实检索、重排、P05、Java Finish、SSE、V14/V16 与浏览器引用一致，环境已恢复到基线。

Phase 11 Stage 3 仍为 **OPEN**；Phase 10 生产启用仍为 **NOT_READY**；Integration 02 仍为 **PARTIAL**。本轮完成后停止，不自动启动 Integration 04。