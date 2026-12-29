# ShopPilot AI v1.2.0 正式发布报告

- **发布日期**：`2026-12-29`（Asia/Shanghai）
- **正式生产版本**：`v1.2.0`
- **实际部署源码 SHA**：`7f9d0ad5c5c5ccf2c4f5b9be3b578c745a6323e7`（[PR #18](https://github.com/luffy-111/shop-pilot-ai/pull/18) 标准 Merge Commit）
- **Git Annotated Tag**：`v1.2.0`（标签对象 `81a8ea00888afba84e90070eb9e0fad69ca3b6ea`，严格指向 `7f9d0ad5c5c5ccf2c4f5b9be3b578c745a6323e7`，后续纯文档收口提交不移动标签）
- **GitHub Release**：[`https://github.com/luffy-111/shop-pilot-ai/releases/tag/v1.2.0`](https://github.com/luffy-111/shop-pilot-ai/releases/tag/v1.2.0)（标题：`ShopPilot AI v1.2.0 — 累计稳定成果发布`）
- **生产公网入口**：`https://shop.wgqiang.com`（OCI 大阪 ARM64 原生架构）

```ini
RELEASE03 = CLOSED
REAL_BUSINESS_SMOKE = PASS
PROVIDER_CALLS = 25/30
PRODUCTION_ACCEPTANCE = PASS
V1_2_0_TAG = CREATED
GITHUB_RELEASE = CREATED
RELEASE_DOCUMENTATION = COMPLETE
PHASE12_PROTECTION = PASS_63/63
V1_2_0_RELEASE = CLOSED
```

---

## 一、发布范围与三端生产制品摘要

本次发布将本地 RC（`rc/merchant-semantic-batch01-03d` `69445cc`，含 Batch 01–03-D 商家语义修复与 Batch 04-C/04-D 29 项测试隔离白名单，排除临时脚本 `rc_lf.py`）与 GitHub `main`（`34e78b4`，含 PR #4/#5 黑白极简工作台、PR #7 Runtime Recovery / HTTP-SSE 终态竞态修复、PR #8 工具回执执行器统一、PR #10 严格 JSON 解析及关闭态 Phase 12 Lite 门禁代码）统一集成，并合入 B-01 官方订单快捷提问对齐（`AssistantView.vue`：`订单列表 → 列出我的订单`）。

- **`main` 完整 Offline CI（PR #18 合并后自动触发）**：[Run #69](https://github.com/luffy-111/shop-pilot-ai/actions/runs/52519267594)（Job `162484265656`，SHA `7f9d0ad5c5c5ccf2c4f5b9be3b578c745a6323e7`）**`completed / success`**（`5m54s`）。
- **本地全量离线验收（`448657b`）**：Python `5647 passed, 6 known, 2 observed`、Python TCP `15 passed`、Java `2654 passed`、Frontend Unit `15 passed`、`vue-tsc` `PASS`、`VITE_DEMO_ENABLED=false` 构建 `PASS`。

| 组件 | 生产部署路径 | 源码 SHA / 子树 | 实机制品摘要与校验 |
| --- | --- | --- | --- |
| **Java Backend** | `/opt/shoppilot-v12-7f9d0ad/repo/backend-java/target/backend-java-0.0.1-SNAPSHOT.jar` | `7f9d0ad` / `2e20c23a...` | OpenJDK `17.0.21.1` / Maven `3.9.15` ARM64 构建；`43,588,618` 字节；SHA-256 `2300bfa3c96a263ceefec0268d01e4d42cbb853c156d0dc55b30d0ea69bf1048`；`0` 测试类；`97-v1.2.0-artifact.conf` |
| **Python Agent** | `/opt/shoppilot-v12-7f9d0ad/repo/agent-python` | `7f9d0ad` / `544475fc...` | ARM64 Python `3.11.13` `.venv`（`39` 生产包，`uv sync --frozen --no-dev`）；`64/64` 受控文件清单 SHA-256 `c0f235ad3197baee7cd6f458fb02c4a861d9157665bb74b639181e7001e4d623`；`97-v1.2.0-artifact.conf` |
| **Vue Frontend** | `/opt/shoppilot-v11-7692aff/repo/frontend/dist`（归档 `/opt/shoppilot-fe-7f9d0ad`） | `7f9d0ad` / `4a6cd576...` | `VITE_DEMO_ENABLED=false` 构建（`28` 文件）；`index.html` `468` 字节 SHA-256 `4b63b78e17f9a6b48b31c526e82bdd387278051d95b4dddccda76e7528fcebe2`；入口 `/assets/index-Z4Jo48MB.js`、`/assets/index-CNcKoVuT.css` |

---

## 二、生产配置、功能开关与数据库版本

- **MySQL 生产库**：`shop_pilot_v1_release`（MySQL `8.0.46-0ubuntu0.24.04.6`，全局与会话时区 `+00:00`），保持 **V001–V004**（`15` 表 / `214` 列，SHA-256 `202bfe55...`），**未执行 `V005–V008` 迁移**，全程未重启。
- **Redis & Qdrant**：Redis `7.0.15`（DB 14）与 Qdrant `1.20.2`（集合 `shoppilot_knowledge_release_v1`，1024 维稠密，原件目录 `/var/lib/shoppilot/knowledge-release-v1`）全程未重启、未清空数据。
- **已实际启用的能力**：
  - 6 类 Agent 工具全部注册并启用：`get_sales_summary`、`list_products`、`get_product_detail`、`list_orders`、`get_order_detail`、`search_store_knowledge`；
  - `EXECUTION_AGENT_RUNTIME_ENABLED=true`、`EXECUTION_RECOVERY_ENABLED=true`、`EXECUTION_AGENT_CATALOG_TOOLS_ENABLED=true`、`J01_WORKER_MODE=real`、`J01_SEMANTIC_MODE=llm`、`J01_FAST_PATH_ENABLED=true`、`KNOWLEDGE_INDEX_ENABLED=true`、`KNOWLEDGE_RETRIEVAL_ENABLED=true`、`KNOWLEDGE_ANSWER_ENABLED=true`；
  - Chat 使用 DeepSeek `deepseek-flash`（`LLM_ENABLE_THINKING=false`），Embedding 使用千问 `text-embedding-v4`（1024 维）。
- **代码已合入但生产明确关闭的功能**：
  - Phase 12 Lite Demo 功能（`VITE_DEMO_ENABLED=false`、进程无 `DEMO_*` 环境变量、库内 `demo` 用户 `0` / `SHOPPILOT_DEMO` 商家 `0` / `demo_reservation` 表 `0` / `agent_model_dispatch` 表 `0`）；
  - 混合检索（`KNOWLEDGE_HYBRID_ENABLED=false`）、重排（`KNOWLEDGE_RERANK_ENABLED=false`）；
  - 多轮历史与 Typed v3（`J01_CONTEXT_ENABLED=false`、`SEMANTIC_PLAN_MODE=legacy`）。

---

## 三、公网生产验收结果（零付费冒烟 + 真实业务验收）

### 3.1 十二项零付费生产冒烟（Release 03，12/12 `PASS`）

全部 6 项原生服务 `active`（MySQL / Redis / Qdrant / 宿主 Nginx 均未重启，TaskForge `https://task.wgqiang.com/` `HTTP 200`）；公网 `https://shop.wgqiang.com/` `HTTP 200` 且 `index.html` 与关键 JS/CSS 哈希匹配；Java `/actuator/health`、`liveness`、`readiness` 与 Python `/health` 均 `UP` 且启动日志 `0` 错误；5 项未登录/无效 Bearer 公网 API 全部返回 `401 AUTH_REQUIRED`（验证 Redis DB 14 查会话正常）；Demo 入口关闭且零 `AUTH_TEST_*` 混入。

### 3.2 七项真实业务串行验收（Release 04，7/7 `PASS`，真实 Provider 调用 `25/30`）

由项目负责人通过 `https://shop.wgqiang.com/login` 在浏览器中亲自登录授权商家账号（验收完毕后正式点击「退出登录」），在独立新建会话（会话 `12`、`13`）严格串行执行，零自动重试、零并发、零业务数据修改：

| # | 验收类别 | 工具标识 | 实发问题 | Exec ID / 回执 ID | 终态 / 错误码 | Chat / Emb | 输入 / 输出 Token | 耗时 | 权威业务数据核对与结果 |
| --- | --- | --- | --- | --- | --- | ---: | ---: | ---: | --- |
| 1 | 销售统计 | `get_sales_summary` | `上个月的销售额是多少？` | `35` / `11` | `SUCCEEDED` | `4 / 0` | `12,811 / 469` | `3,273 ms` | **PASS**：`213.00 CNY / 7 笔`（`PAID_AT_GROSS`，`2026-11` 上海自然月），与 SQL 权威值精确一致 |
| 2 | 商品列表 | `list_products` | `我的店铺现在有什么商品？` | `36` / `12` | `SUCCEEDED` | `4 / 0` | `3,416 / 491` | `3,011 ms` | **PASS**：共 `12` 件（10 在售 / 2 下架），第 1 页 1–10 件与数据库一致 |
| 3 | 商品详情 | `get_product_detail` | `查看商品ID为1的商品详情` | `37` / `13` | `SUCCEEDED` | `4 / 0` | `2,571 / 180` | `3,291 ms` | **PASS**：`牛肉藜麦能量碗` / `SKU: SIM-20261214-001` / `¥32.00 CNY` / `在售`，与数据库一致 |
| 4 | 订单列表（新版快捷按钮） | `list_orders` | 点击「订单列表」预填 **`列出我的订单`** | `38` / `14` | `SUCCEEDED` | `4 / 0` | `4,132 / 749` | `4,148 ms` | **PASS**：快捷按钮预填准确，返回共 `35` 笔订单（第 1 页 1–10 笔），与数据库一致 |
| 5 | 订单详情 | `get_order_detail` | `查看订单号为SIM-20261214-ORD035的订单详情` | `39` / `15` | `SUCCEEDED` | `4 / 0` | `2,787 / 253` | `2,949 ms` | **PASS**：编号 `35` / `已取消` / 订单 `¥24.00` / 实付 `¥0.00` / 明细 `黑椒牛肉三明治 × 1`，与数据库一致 |
| 6 | 知识检索 | `search_store_knowledge` | `知识库：本店退货规则是什么？` | `40` / 无 P02 回执（Msg `73`） | `SUCCEEDED` | `2 / 1` | `516 / 51` | `2,902 ms` | **PASS**：引用核验来源 `c0164f11eb264ac7a67924cf83716d72.md`（doc `3` / chunk `32379185...`），原文与定制商品例外完整持久化 |
| 7 | 模糊条件反例 | 无（拒绝派发） | `我最近有哪些订单？` | `41` / 无回执 | `FAILED` (`CAPABILITY_UNSUPPORTED`) | `2 / 0` | `1,545 / 68` | `1,052 ms` | **PASS**：前端提示「当前能力暂不支持」，`tool_names: []`，零工具派发、零误查宽泛订单 |

- **本轮真实 Provider 调用账本汇总**：DeepSeek Chat `24` 次 + Qwen Embedding `1` 次 = **`25 / 30`** 次（Qwen Chat `0`、Rerank `0`、自动重试 `0`、超时/异常 `0`）；累计 Chat 输入 `27,778` Token、输出 `2,261` Token。
- **验收后数据不变性核验**：`product = 12`、`orders = 35`、`refund = 8`、`READY` 知识文档 = `1`、在途 `RUNNING` 执行 = `0`、`demo` 用户 = `0`、`SHOPPILOT_DEMO` 商家 = `0`，`shoppilot-agent` 日志异常数 = `0`。

---

## 四、已知限制与非阻断待办

- 扩展知识检索质量评测继续维持 **`DEFERRED`**，本报告不宣称扩展质量评测已通过。
- 生产混合检索与重排保持关闭；后续启用须另行具备索引 Schema 兼容、费用上界与真实质量验收批准。
- 未实现通用多步骤 Planner 或双日分析；`top-products` / `refund-summary` 未注册为 Agent P02 工具。
- Offline CI 既有 6 项 `KNOWN`（`R01-on`、`R03-on`、`R06-on`、`R06-off`、`R09-on`、`R10-on`）与 2 项 `OBSERVE`（`K06`、`K07` 现均为 `literal=none shop=none`）继续单列保留。

---

## 五、回滚资产与后续 Phase 12 Demo 恢复计划

- **完整回滚资产（已核验 `OK`）**：
  - 发布前全量备份：`/var/backups/shoppilot-release-gate/v1.2.0-pre-20261229T132530Z`（`0700`/`0600`，8/8 文件 `SHA256SUMS.txt` 校验通过，含 `shop_pilot_v1_release.sql.gz` 15 表 + 2 V004 触发器）。
  - 上一版原位目录：`/opt/shoppilot-v11-137b09e`（Java `137b09e`）、`/opt/shoppilot-v11-5a6d480`（Python `5a6d480`）、`/opt/shoppilot-fe-482a59a`（Frontend `482a59a`）、`96-v1.1.0-artifact.conf` 均完好保留。
  - 回滚方式：移除 `97-v1.2.0-artifact.conf` 重启 `shoppilot-agent` 与 `shoppilot-backend`，并原子还原 `482a59a` `index.html`（不回退数据库、不清空 Redis / Qdrant）。
- **Phase 12 Demo 恢复计划（等待负责人排期启动）**：
  1. 当前冻结工作树 `D:\Project\shop-pilot-ai`（分支 `feat/phase12-demo-rag-isolated-readiness`，HEAD `eed962e8f9a4cc09941aa26ebb8bf157210396c5`）63/63 保护摘要完整通过。
  2. 获批恢复时，先在 Phase 12 分支提交既有 63 项隔离准备成果，再合入 `v1.2.0` 主干并复核 `retrieval.py`/`answering.py`/`coverage.py` 交互与全量离线回归，最后按冻结顺序推进 `Lite-04C-03` 受控真实供应商验收。
