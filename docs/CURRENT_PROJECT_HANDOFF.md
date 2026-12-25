# ShopPilot AI 当前交接

## 2026-12-25 · Phase 12 Lite-04C-02 已合并并正式关闭（`CLOSED`）

[Lite-04C-02 报告](PHASE12_LITE04C_02_REPORT.md) · [Lite-05C 报告](PHASE12_LITE05C_REPORT.md) · [Lite-04C-01 报告](PHASE12_LITE04C_01_REPORT.md) · [Lite-04B-R1 报告](PHASE12_LITE04B_R1_REPORT.md) · [访客隐私与体验报告](PHASE12_LITE05B_REPORT.md) · [Phase 12 交接](PHASE12_HANDOFF.md)

**Lite-05C**（[PR #15](https://github.com/luffy-111/shop-pilot-ai/pull/15)，合并提交 `01cc30be5c8e96153452e8dd2cdfa0634a1d383a`，`main` 自动 Offline Run #60 PASS）与 **Lite-04C-02**（[PR #17](https://github.com/luffy-111/shop-pilot-ai/pull/17)，合并提交 [`f31c28b7a683c931d7c74dc3fb5614b3ef2c1e43`](https://github.com/luffy-111/shop-pilot-ai/commit/f31c28b7a683c931d7c74dc3fb5614b3ef2c1e43)）均已正式关闭（`CLOSED`）。本轮通过复用 [PR #16](https://github.com/luffy-111/shop-pilot-ai/pull/16) 完成两阶段统一纯文档归档；完整 `on: push` Offline 验收归属代码基线 `f31c28b7a683c931d7c74dc3fb5614b3ef2c1e43`，纯文档归档提交不改变任何业务、SQL 或测试代码。生产继续保持 `v1.1.0`，真实供应商调用为 `0`，未连接或修改生产环境。

1. **集成提交与七个开发提交完整保留**：PR #17 以标准 Merge Commit `f31c28b7a683c931d7c74dc3fb5614b3ef2c1e43` 合入 `main`（第一父提交原 `main` `01cc30be5c8e96153452e8dd2cdfa0634a1d383a`，第二父提交已审查开发 HEAD `19746c7c1e7a4be5f8e648a94a921090106384de`，业务代码验收提交 `237eb0ffc432b82dfbd93cac01c3aba17c79a863`），合并后完整 Git Tree 与审查版本一致（`d82da605c7e6413c2808ac77bf71ff1228683234`），开发分支 `feat/phase12-lite-04c-02-embedding-dispatch-guard` 及全部 7 个开发提交（`a632918`、`b90e8c2`、`caafacd`、`1e31c03`、`516c478`、`237eb0f`、`19746c7`）均完整保留。
2. **V007 Embedding 零号派发与 V008 `SUPPRESSED` 永久终态**：[V007](../database/migrations/V007__extend_model_dispatch_for_embedding.sql) 在原派发表为绑定 Demo 执行保留 `EMBEDDING` 专用零号（`call_seq=0`，`transport_dispatch_seq` 由 `NULL` 推进为 `0`，独立于 4 次 Chat 额度并与 Chat 共享 `DISPATCHED`/`BILLING_UNKNOWN` 阻塞，保持 V006 原内容不变）；[V008](../database/migrations/V008__add_suppressed_model_dispatch_state.sql) 引入 `SUPPRESSED` 永久终态（传输/用量确认/费用未知标志均为 0，传输序号与 Token 用量均为 `NULL`，保留原 `claim_token` 供审计且不可重领或回写完成）。
3. **B-01 历史失败保留、事务原子性与双 Worker 隔离复验**：完整保留初审补验阶段在 `516c478` / `1e31c03` 暴露的 B-01 跨阶段竞争败方旧凭据重放失败（当时结论 `BLOCKED`，独立 IT 4 项中 2 项失败）及首轮本地 Offline 中 GBK 子进程偶发失败记录；`237eb0f` 修复后在同一 `REQUIRES_NEW` + `REPEATABLE_READ` 事务与会话/执行行锁内完成「逐行抑制同执行其余 `NOT_DISPATCHED` 认领 + 推进胜方至 `DISPATCHED`」（胜方失败整事务回滚回 `NOT_DISPATCHED`；面对遗留 `DISPATCHED`/`BILLING_UNKNOWN` 先提交自身 `SUPPRESSED` 再返回 `EXECUTION_SCOPE_DENIED`）。一次性隔离 MySQL 8.0.46 + Redis DB 15 + 双独立 OS Worker 联验 12/12 PASS：Chat/Embedding 双向各 2 轮竞争与原 `claim_token` 重放命中均为 `1/0/0`（终态 `USAGE_VERIFIED` / `SUPPRESSED`）；成功提交后代理丢弃 HTTP 200 响应（0 字节返回 Python）不返回向量且重领拒斥、后续合法 Chat 正常完成；合法顺序 `Chat -> Embedding -> Chat`（派发号 `1 -> 0 -> 2`）与额度隔离（4 次 Chat + 1 次 Embedding、29 分预留、被抑制 Chat 占逻辑名额）全部通过。
4. **远端 CI 与 `main` 自动 Offline 证据**：合并前开发分支 [Run #62](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51726337298)（Job `159904752457`，Quick + Contracts PASS）与 [Run #63](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51726956080)（Job `159906747700`，`workflow_dispatch` Offline PASS，`241.34s`）均通过；合入 `main` 后自动触发的 `on: push` 完整 Offline [**Run #64**](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51728729358)（Job [`159912464670`](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51728729358/job/159912464670)，检出 SHA `f31c28b7a683c931d7c74dc3fb5614b3ef2c1e43`，`Offline elapsed: 216.82s`，Exit Code `0`）全绿通过：Python **`5295 passed, 6 known, 2 observed`**、Python TCP **`15 passed`**、Java **`2572 passed`**、Frontend Unit **`15 passed`**、Frontend Build **`PASS`**。

---

## 2026-12-24 · Phase 12 Lite-05C 已合并并完成验收（`CLOSED`）

[Lite-05C 报告](PHASE12_LITE05C_REPORT.md) · [Lite-04B-R1 报告](PHASE12_LITE04B_R1_REPORT.md) · [Lite-04C-01 报告](PHASE12_LITE04C_01_REPORT.md) · [访客隐私与体验报告](PHASE12_LITE05B_REPORT.md) · [Gemini 原始就绪审计](PHASE12_LITE05A_DEMO_READINESS_AUDIT.md)

[PR #15](https://github.com/luffy-111/shop-pilot-ai/pull/15) 已通过标准合并提交 [`01cc30be5c8e96153452e8dd2cdfa0634a1d383a`](https://github.com/luffy-111/shop-pilot-ai/commit/01cc30be5c8e96153452e8dd2cdfa0634a1d383a) 集成至 `main`。[main 自动 Offline #60](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51578016735/job/159412776914) 通过，A–D 及 P1-01、P1-02 均已关闭。该 SHA 是代码验收基线，后续交接文档另走 PR。生产仍沿用 `v1.1.0` 发布记录，本轮未部署或连接生产。

1. **任务 A（Demo 数据日期保鲜 CLI，含 PR #15 Review Fix P1-01/P1-02）**：新增独立非 Web 命令 `DemoSeed refresh`（默认 `--dry-run` 只读预览且强制事务回滚，显式 `--apply` 写入），要求通过独立环境变量 `DEMO_EXPECTED_DATABASE` 显式确认预期目标数据库名称（不允许从 `DEMO_JDBC_URL` 自动提取），干跑与写入均与 `SELECT DATABASE()` 精确比对，缺失或不匹配立即退出且零写入；保留 `DemoSeed seed` / `index` 原契约不变；以 `Asia/Shanghai` 当日零点回退 1 小时（昨日 `23:00 Asia/Shanghai` = 昨日 `15:00 UTC`）为固定周期锚点，在 `NOOP_UP_TO_DATE` 提前返回前拦截一切晚于当前可信时钟的异常未来订单与未来退款事件，同时保留合法同日幂等与当日刚 `seed` 新鲜数据（`<= now`）不回拨的 `NOOP_UP_TO_DATE` 语义；复用 `merchant FOR UPDATE` 行锁与 36/360/360/35 确定性数据完整性校验，拒绝活跃 `RUNNING` 执行及冲突数据，绝不触碰普通商家、V005/V006 预留/派发表、对话/执行/消息及知识文档。已在一次性隔离 MySQL 8.0.46 实例通过含 P1-01/P1-02 的 `DemoSeedRefreshIT` + `DemoSeedIT` 及真实 CLI 校验，并在 Osaka 隔离专库 `shop_pilot_lite02_test` 完成 `dry-run` / `apply` / 二次幂等复验。
2. **任务 B & D（Demo 工作台访客体验收口与推荐问法）**：延续黑白极简前端设计，将概览引导收口为四步可点击路径（经营概览 → 商品/订单与退款 → Agent 经营问答 → RAG 知识库问答），统一访客会话隔离与隐私文案（绝不使用旧版共享历史表述），补齐 0 会话空态下的 4 组推荐问法预填与 Demo 知识库只读空态提示，普通商家与系统管理员零影响。
3. **任务 C（今日共享提问额度只读展示）**：新增受 `LoginAuthFilter` + `DemoPolicy` 四重绑定保护的只读端点 `GET /api/v1/demo/quota`（同步登记于 [API 契约第 20 节](API.md#20-phase-12-lite-05c--demo-共享提问额度只读查询)），只读事务查询当日 `Asia/Shanghai` 预留快照且不加写锁、不产生预留、不暴露其他访客或内部计费明细；前端仅 `auth.isDemo` 按需拉取与手动刷新（无高频轮询），动态读取服务端上限并明确区分正常、耗尽与不可用状态。
4. **本地与隔离验收汇总**：一次性 MySQL 8 IT PASS（含 P1-01/P1-02）；Osaka 专库 `shop_pilot_lite02_test` + Redis DB 15 联验 PASS；本地 Quick（Python `259` + `6 known` + `2 observed`、Java `36`、Frontend Unit `15`）、Contracts（Python `111`、Java `14`）、完整 Offline（Python `5279 passed, 6 known, 2 observed`、TCP `15`、Java `2563`、Frontend Unit `15`、Frontend Build `PASS`）及 Playwright `114 passed` 全部通过；真实供应商调用为 `0`，生产环境（`v1.1.0`）未变更。四步推荐体验已明确区分浏览器预填、Mock 回答、真实隔离库统计与尚未执行的真实 Agent/RAG 验收（见 [Lite-05C 报告](PHASE12_LITE05C_REPORT.md)）。

---

## 2026-12-24 · Phase 12 Lite-05C-00 正式关闭（`CLOSED`）与 Lite-05C 准入（`READY_TO_START`）

[Lite-04B-R1 报告](PHASE12_LITE04B_R1_REPORT.md) · [Lite-04C-01 报告](PHASE12_LITE04C_01_REPORT.md) · [访客隐私与体验报告](PHASE12_LITE05B_REPORT.md) · [Gemini 原始就绪审计](PHASE12_LITE05A_DEMO_READINESS_AUDIT.md)

[PR #13](https://github.com/luffy-111/shop-pilot-ai/pull/13)（开发分支 `fix/phase12-lite-05c-00-stability` `1a9a766c0a72a3fc6bc9b67dad2618b465901ab1`，开发分支远端 [Run #50](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51555223345) Quick + Contracts PASS、[Run #51](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51555388774) Offline #1 PASS、[Run #52](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51556639916) Offline #2 PASS）已获负责人批准并以标准 Merge Commit **`156b13ff6d18402ba4d28c3afc9727cb26717b70`** 合入 `main`。合入后自动触发的 `main` `on: push` 完整 Offline [**Run #53**](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51560558006)（Job [`159354471711`](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51560558006/job/159354471711)，核验 SHA `156b13ff6d18402ba4d28c3afc9727cb26717b70`，总耗时 `6m 2s` / `Offline elapsed: 257.52s`）**全绿通过（`Offline (exit 0)`）**：Python **`5279 passed, 6 known, 2 observed`**、Python TCP **`15 passed`**、Java **`2553 passed`**、Frontend Unit **`12 passed`**、Frontend Build **`PASS`**。Lite-Integration-02 遗留的 CI 稳定性问题已完成修复，**Lite-05C-00 三项任务全部关闭（`PHASE_STATUS = CLOSED`）**，**Lite-05C 正式开发准入（`READY_TO_START`）**。

1. **任务 A（`70e7b68` + `1a9a766`，关闭）**：保留历史失败记录——`main` 自动推送 [Run #46](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51547234342)（Job `159310270936`）在 `test_agent_worker.py:479` 失败（根因为 Windows `GetTickCount64() / 1000.0` 在冷启动 VM 跨 `2^k` 指数边界时 `(started + 59.5) - started` 约 24.8% 向下舍入 1 ULP 致测试时钟隔离缺陷，生产预算代码无缺陷）；PR #13 初版 [Run #49](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51553456990)（`05fb612`）因新增回归用例将 `wait_for` 登记在时钟切换前致 4 项超时（原目标用例通过）。经 `float(math.ceil(source()))` 精确二进制整数锚点与看门狗时钟域对齐修复后，30 轮本地独立运行、Run #51/#52 及 `main` 自动 Run #53 均零复现。
2. **任务 B（`5c905b2`，P2-1 关闭）**：`AgentWorker` 默认强制 Demo 路径具备完整装配的 `ModelDispatchGuard`（`claim`/`mark_dispatched`/`complete`）。门禁缺失、装配残缺、认领不可用及认领阶段未预期异常映射为 `DATA_SERVICE_UNAVAILABLE`；认领阶段授权失效映射为 `EXECUTION_GRANT_INVALID`，额度拒绝映射为 `MODEL_CALL_LIMIT`；部分派发阶段异常使用既有 `MODEL_INVALID_PARAMETERS`。**上述所有拒绝场景均未产生实际 Provider 出站请求（断言 0 出站）**。`allow_unguarded_demo=True` 仅允许离线单进程单测使用，**禁止生产装配**（`app/main.py` 始终启用严格模式）。正常商家、合法本地 Mock 与既有跨 Worker 防重无回归。
3. **任务 C（`f477d6b`，P2-2 关闭）**：`ConversationService.listVisitor` 空集合短路返回 `total="0"` 绝不回退账号级查询；非空集合统一进入 `reads` 只读 `REPEATABLE_READ` 事务与 5 秒预算控制，仅将 `DataAccessResourceFailureException` / `TransientDataAccessException` / `TransactionException` 映射为 HTTP 503 `DATA_SERVICE_UNAVAILABLE`，保持认证（401）、权限（403）、参数（400）及编程异常（500）原语义。

**代码基线与纯文档收口区分**：已通过完整 `on: push` Offline 验收（Run #53）的统一代码基线为 `156b13ff6d18402ba4d28c3afc9727cb26717b70`；本收口文档变更仅修改 Markdown 交接文件，不改变任何业务或测试代码。

**剩余生产开放阻塞项**：Embedding 跨进程持久化防重、真实 DeepSeek Chat / Qwen Embedding / Rerank 计费与出站、6 篇合成文档真实索引、生产 `V005`/`V006` 迁移、建号、部署和公网入口（`VITE_DEMO_ENABLED=true`）均未验收且未授权；生产环境（`v1.1.0`）与全部历史分支/保护检查点均未变更。下文旧阶段待办以本节与第六节为准。

**黑白极简前端重构已完成生产发布并关闭（`FRONTEND_REDESIGN = CLOSED`）。** 生产制品及开关沿用 2026-12-18 现场记录。2026-12-23 更新 Lite-04B 离线费用安全交接，未重新核查生产应用。

[开发规则](../AGENTS.md) · [项目入口](../README.md) · [测试指南](TESTING.md) · [前端发布报告](FRONTEND_REDESIGN_RELEASE_REPORT.md) · [Phase 12 Lite 说明](PHASE12_LITE.md) · [下一步](#六下一步冻结执行顺序)

---

## 一、当前实际生产版本与制品矩阵

用 `git status --short --branch` 和 `git log -1 --oneline` 核对当前工作区和 HEAD。文档提交不改变已部署制品。

| 组件 | 生产运行版本 | 实际路径 / 校验与状态 |
| --- | --- | --- |
| **Vue Frontend** | **`482a59a`**（`482a59a427a4a38308118f37afac40eb5575bce8`） | 2026-12-18 22:45:29 Asia/Shanghai 发布；生效目录 `/opt/shoppilot-v11-7692aff/repo/frontend/dist`；`index.html` SHA-256 `3dddbf92c2ec947a3c29ba7727aaafd2cc77dbea3d3e54f57017d6d7ab9af1aa`；入口 `/assets/index-F03xwoGd.js`、`/assets/index-BBYQqP1L.css` |
| **Java Backend** | **`137b09e`**（`137b09ed4253a26de1eb342ece68d188113242db`） | `/opt/shoppilot-v11-137b09e/repo/backend-java/target/backend-java-0.0.1-SNAPSHOT.jar`（SHA-256 `eea810ca...1716a368b0`） |
| **Python Agent** | **`5a6d480`**（`5a6d4802ff0b14b3573aeb8ae1a807a8ba103216`） | `/opt/shoppilot-v11-5a6d480/repo/agent-python`（ARM64 Python 3.11 `.venv`） |
| **MySQL** | `V001–V004` | 生产库 `shop_pilot_v1_release`（15 张表，**未应用 V005**） |
| **Redis** | 生产 DB 14 | 仅用于认证会话与执行授权（未开放 Demo） |
| **Qdrant** | 现有生产集合 | `shoppilot_knowledge_release_v1`（原件目录 `/var/lib/shoppilot/knowledge-release-v1`） |
| **正式版本标签** | `v1.1.0` | 指向 `cd6f2fb55508e955a7dd1260787baf2ac1c7df9b`（本地与远端一致，未变动） |
| **Demo 功能** | **未开放** | 前端构建使用 `VITE_DEMO_ENABLED=false`；生产库 `demo_reservation` = 0、`demo` 用户 = 0、`SHOPPILOT_DEMO` 商家 = 0 |

> [!IMPORTANT]
> **关于现网前端生效目录命名的特别说明**：当前 Nginx 配置 `/etc/nginx/shoppilot-native.conf` 的 `root` 仍指向 `/opt/shoppilot-v11-7692aff/repo/frontend/dist`。虽然目录名包含 `7692aff`，但 2026-12-18 发布已将 `482a59a` 的 27 个新版静态资源增量合入并原子替换了 `index.html`，实际运行版本为 **`482a59a`**。目录中继续保留旧版 29 个 `/assets/*` 属于有意兼容 `expires 7d` 缓存与旧页面懒加载的设计，**不代表前端仍运行旧版本**。

### 仓库主干与 CI 基线

- `main` 发布代码基线：`482a59a427a4a38308118f37afac40eb5575bce8`（PR `#1`–`#5` 均已合并，包含开发流程/CI 修复、Phase 12 Lite 代码、黑白极简 UI 重构及 Demo 入口默认关闭开关）。
- `main` 完整 `Offline` CI（Run `#17` / [`50313824061`](https://github.com/luffy-111/shop-pilot-ai/actions/runs/50313824061)，检出 `482a59a`）：**`Offline (exit 0)` PASS** — Python `5,142 passed, 6 known, 2 observed`、PythonTCP `15 passed`、Java `2,513 passed`、前端单测 `12 passed`、前端构建 `PASS`。
- 历史完整后端/RAG 发布与运维细节见 [V1.1.0 发布报告](V1_1_0_RELEASE_REPORT.md) 与 [增量发布 Runbook](V1_1_INCREMENTAL_RELEASE_RUNBOOK.md)；本次前端发布全过程见 [前端发布报告](FRONTEND_REDESIGN_RELEASE_REPORT.md)。

---

## 二、生产架构、隔离与回滚资产

- **OCI Osaka ARM64 原生架构**：运行 6 项 Native 服务（`shoppilot-frontend.service` `CanReload=no`、`shoppilot-backend.service`、`shoppilot-agent.service`、`shoppilot-qdrant.service`、`mysql.service`、`redis-server.service`），全部 `active`。
- **公网访问链路**：`Cloudflare (DYNAMIC) → VMISS Tokyo Nginx (10.66.0.1) → WireGuard (wg0, 10.66.0.2:80) → OCI Osaka shoppilot-frontend.service (10.66.0.2:80 / 127.0.0.1:18080) → Java (127.0.0.1:8080) / Python (127.0.0.1:8000)`。
- **多项目隔离**：同主机运行独立 `nginx.service` 与 TaskForge AI（公网 `https://task.wgqiang.com/`，独立 Docker 容器与 `8081` 边缘端口），ShopPilot 与 TaskForge 保持严格隔离；历史 ShopPilot Docker 资产（容器与数据卷）仅作回滚保留，未作为正式服务运行。
- **生产配置文件**：`/etc/nginx/shoppilot-native.conf`（SHA-256 `161a492b...81f79989e5b1`）、`/etc/shoppilot/shoppilot-native.env` 与 `/etc/shoppilot/shoppilot-release-v1.env` 均保持稳定未变。
- **前端备份、候选目录与回滚机制**：
  - 旧版前端完整备份：`/var/backups/shoppilot-release-gate/frontend-7692aff-pre-482a59a-20261218T143701Z`（30/30 文件与 tar.gz 已校验，原 `index.html` SHA-256 `e65467da...a72701b7`）。
  - 新版前端候选目录：`/opt/shoppilot-fe-482a59a/`（28/28 文件与压缩包 SHA-256 已核验）。
  - 历史后端/全量备份：`/opt/shoppilot`（V1 `5fbc533`）、`/var/backups/shoppilot-release-gate/v1.1.0-*` 全部保留。
  - 前端秒级回滚：从备份校验旧 `index.html` 后同目录 `mv -f` 原子覆盖 `/opt/shoppilot-v11-7692aff/repo/frontend/dist/index.html`（旧版 29 个静态资源仍在原位，无需改 Nginx 或重启服务），精确命令见 [前端发布报告第 7 节](FRONTEND_REDESIGN_RELEASE_REPORT.md#7-回滚方案已验证就绪)。

---

## 三、能力开关：仓库默认值 vs 现网配置

| 能力 | 仓库默认值 | 当前生产配置 |
| --- | --- | --- |
| Agent 执行 | Java Runtime 关闭，Worker 为 `mock`，Python 语义模式为 `rules` | 真实工具调用开启，聊天使用 DeepSeek `deepseek-flash`，Thinking 关闭 |
| 对话快速路径与商品/订单只读工具 | `J01_FAST_PATH_ENABLED=false`，`execution.agent.catalog-tools.enabled=false` | 两项均开启 |
| 语义计划与多轮历史 | `SEMANTIC_PLAN_MODE=legacy`，`J01_CONTEXT_ENABLED=false` | 保持 `legacy`，Typed v3 与多轮历史关闭 |
| 知识库问答与向量检索 | Java 索引/检索/问答关闭，Python 知识问答关闭 | 已验证带“知识库：”前缀的稠密检索问答（千问 `text-embedding-v4`，1024 维） |
| 混合检索与重排 | 均关闭 | 均关闭 |
| 登录页 Demo 入口开关 | `VITE_DEMO_ENABLED` 默认关闭（仅本地 `dev:mock` 始终开启） | 生产构建显式关闭（`VITE_DEMO_ENABLED=false`） |

---

## 四、前端 UI 重构工作线（正式关闭）

```text
FRONTEND_REDESIGN = CLOSED
FRONTEND_PRODUCTION_DEPLOYMENT = PASS
PUBLIC_HTTPS = PASS
MERCHANT_ACCEPTANCE = PASS
ADMIN_ACCEPTANCE = PASS
MOBILE_ACCEPTANCE = PASS
DEMO_ENTRY = DISABLED
BACKEND = UNCHANGED
TASKFORGE = UNAFFECTED
ROLLBACK = NOT_REQUIRED
```

- 黑白极简 UI 重构（PR `#4` + PR `#5`）已完成公网只读验收（桌面/移动登录页、正式商家 `qiang` 全 5 模块、系统管理员 `shop-root` 与路由隔离、Demo 入口关闭、后端零重启、TaskForge 无影响）。
- **工作线冻结原则**：后续不再主动开展前端视觉重构、组件库迁移或新增页面；仅在发现实际缺陷或获得负责人明确授权时重新开启前端开发。

---

## 五、Phase 12 Lite 交接（Codex 与 Gemini）

- [PR #8](https://github.com/luffy-111/shop-pilot-ai/pull/8) 已合并到 main，基线 `60f5518f47b6b4cff538285dd278282cc4d6cf15`。[Offline #24](https://github.com/luffy-111/shop-pilot-ai/actions/runs/50609241357) 通过，Python 5142、J01 TCP 15、Java 2529、前端 12 及构建通过。Lite-02 的数据库、权限、工具额度和执行可靠性隔离验收为 PASS。保护分支的 `70cd891` 仅供对照。
- [Lite-03-R1 费用审计与实施](PHASE12_LITE_COST_BOUND_REPORT.md) 已随 [PR #9](https://github.com/luffy-111/shop-pilot-ai/pull/9) 合并至 `08d4926`，[Offline #26](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51302856566) 成功。Demo 最终请求体限制为 32 KiB，候选输出 512 Token，仅准许模拟传输。29 分为单次开发候选预留，真实计费尚未验收。请勿据此启用 Demo。
- [Lite-04B 交接](PHASE12_HANDOFF.md) 记录离线用量校验、模型身份、向量出站门禁和官方分词预检。旧 HEAD `491115d` 经 Codex 独立审查结论为 `CHANGES_REQUIRED`（保留原始审查证据）；Gemini 已在分支 `fix/phase12-lite-04b-offline-cost-guard`（Draft [PR #10](https://github.com/luffy-111/shop-pilot-ai/pull/10)，最新提交 `70b41fd`）完成 [Lite-04B-R1 修复及二/三轮审查补齐](PHASE12_LITE04B_R1_REPORT.md)并通过远端完整 Offline CI（Run #32 [`51326254965`](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51326254965) PASS）。
- **Lite-04C-01 跨 Worker 模型调用防重与费用预算一致性修复**（独立分支 `fix/phase12-lite-04c-cross-worker-dispatch-guard`，基于 `70b41fd`，本地提交、暂不推送/建 PR）：完成跨进程风险审计、新增 `V006__add_agent_model_dispatch.sql` 与 Java/Python 持久化派发门禁，并在隔离专库 `shop_pilot_lite02_test`（已应用 `V006`）+ Redis DB 15 上通过双独立 Python Worker OS 进程 9 场景并发验收及本地完整 Offline 回归（Python 5257 passed / 6 known / 2 observed、TCP 15、Java 2536、前端 12 及构建、Tokenizer 8/8），详见 [Lite-04C-01 交付报告](PHASE12_LITE04C_01_REPORT.md)。生产库（`V001–V004`）与生产开关均未变更。
- [原始 Acceptance 01](PHASE12_LITE_ACCEPTANCE_01_REPORT.md) 的历史结论仍为 NOT_PASS。[Lite-01](PHASE12_LITE_ACCEPTANCE_01_REMEDIATION_REPORT.md) 已合并执行终态、HTTP 收尾及恢复公平性修复。Lite-02 的工具上限和验收证据见 [专项报告](PHASE12_LITE_ACCEPTANCE_02_REPORT.md)，交付分支为 `fix/phase12-lite-02-acceptance`。接手时重新核对 PR、工作区和实际远端 SHA。
- 生产制品沿用第一节的上次发布记录。Lite-02 仅使用测试库，不改变线上版本、生产迁移或 `VITE_DEMO_ENABLED=false`。共享账号及经营数据边界见 [Phase 12 Lite](PHASE12_LITE.md)。

### 隔离测试环境

1. **旧虚拟机 192.168.82.100 已停用。** 旧版 application-auth-integration.properties、AuthIntegrationTarget、Phase11PythonHistoryIT 等仍引用旧地址。不要启动旧虚拟机或直接运行这些旧配置。其他专项迁移前需要单独核验目标。
2. 本地 Windows 运行 JDK 17 和 Python 3.11。通过 SSH 别名 `osaka-via-tokyo` 经 `tokyo-jump` 登录，先确认 hostname 为 `dev-server-osaka`。隧道仅监听本地回环。先核对现有转发，再按需建立，保留用户持有的连接。
3. 本机 55823 转至 Osaka 回环 3306，复用 MySQL 8.0.46 服务，仅用专用账号 `lite02_it` 和独立库 `shop_pilot_lite02_test`，UTC 会话。55824 转至 Osaka 回环 55824，使用独立 Redis 7.0.15 进程的 DB 15。不得连接生产库、默认 Redis、Qdrant 或 TaskForge。禁止清库、重启共享服务或下载重复安装包。
4. 负责人要求保留专用库、账号和独立 Redis 供后续复用。测试配置保存在 Osaka 的 `/tmp/lite02_a0375c2_5ac77b/`，临时文件可能在重启后消失。每次先确认端口、专用库权限、V001–V005 结构、Redis 版本、MySQL 的 demo_test_guard 与 Redis 的 terminal-it-guard 一致及历史数据。不要重建环境或重跑迁移。以 db、cache、demo 三个受保护文件及确认的标记分别提供进程环境 `LITE_DB`、`LITE_REDIS`、`LITE_PASSWORD`、`LITE_MARKER`，不输出密钥。
5. 本地 JDBC 逐次跨跳板访问可能耗尽 45 秒期限。Lite-02 最终联验经单独授权，将限额测试 JVM 临时放在 Osaka，走本机回环 3306 / 55824。Windows 上运行真实 Python Worker 和 Fake Provider。SSH `-R 127.0.0.1:55921:127.0.0.1:55921` 转发到 Worker，`-L 127.0.0.1:55922:127.0.0.1:25822` 回调测试 Java。无公网监听。跨机测试入口、限额与证据见专项报告。测试后清理临时制品、子进程及本轮独有夹具，保留历史证据，不动生产应用和用户隧道。

---

## 六、下一步（冻结执行顺序）

1. **Lite-05C 与 Lite-04C-02 均已正式关闭（`CLOSED`）**，下一阶段为 **`Lite-04C-03`（真实供应商验收准备与受控验收，当前 `NOT_STARTED`）**。未获负责人与技术审查明确授权前，不得启动 `Lite-04C-03` 开发或任何真实供应商出站调用。
2. **下一阶段真实供应商验收边界**：进入 `Lite-04C-03` 前须逐项单独批准真实模型版本、地域、出站内容、单次与总调用次数上限、账单核对及立即停止条件；当前所有离线/隔离验收均仅使用 MockTransport/FakeProvider，真实 DeepSeek Chat、Qwen Embedding、Rerank 与真实知识库索引调用均为 `0`。
3. **剩余生产开放阻塞项（均未授权、均未执行）**：
   - 真实供应商分词及费用硬上界证明；
   - 真实供应商账户额度及计费验收；
   - 真实 DeepSeek Agent 验收；
   - 真实 Qwen Embedding 验收；
   - 六篇 Demo 合成知识文档真实索引；
   - 真实 RAG 召回、引用及租户隔离；
   - 生产 `V005–V008` 迁移；
   - 生产派发写入端版本一致性（确保所有派发写入端统一采用含 `V007`/`V008` 的状态与事务规则）；
   - 生产 Demo 初始化及数据刷新；
   - 公网 Demo 开放（`VITE_DEMO_ENABLED=true`）与新版本发布。

---

## 七、长期验收边界与离线诊断基线

- **Phase 10 生产启用**：仍为 `NOT_READY`（[工程验收](PHASE10_BATCH05.md#apifox-手工验收收尾) 已关闭，全真实 Provider 联合链路、检索质量与索引切换继续按 [Phase 10 计划](PHASE10_RAG_PLAN.md) 跟踪）。
- **Phase 11 Stage 3 真实 Qwen 语义验收**：仍为 `OPEN`（离线验收与非生产联验见 [Batch 03](PHASE11_BATCH03.md)、[阶段交接](PHASE11_HANDOFF.md) 及 [Phase 11 计划](PHASE11_AGENT_PLAN.md)，真实语义与盲测待独立授权）。
- **Offline CI 既有单列诊断项（不得隐藏）**：
  - 6 项 `KNOWN` 路由缺陷：`R01-on`、`R03-on`、`R06-on`、`R06-off`、`R09-on`、`R10-on`；
  - 2 项 `OBSERVE` 知识证据观察项：`K06`（`literal=full shop=none`）、`K07`（`literal=partial shop=none`）。
  - 判定规则与维护说明见 [测试指南](TESTING.md#agent-决策回归)。
- **其他独立维护备忘**（等待负责人按需排期，不自动开启）：`main` 分支保护规则评估、`frontend/tests/v1-ux.spec.ts` 中 `signIn()` 的 `waitForURL` 并发竞态修复。
