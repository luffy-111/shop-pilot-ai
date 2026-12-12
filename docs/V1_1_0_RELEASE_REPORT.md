# ShopPilot AI V1.1.0 发布记录

2026-12-12（Asia/Shanghai）。`V1_1_0_RELEASE = PARTIAL`，`PRODUCTION_CHANGED = TRUE`。原定 V1.1.0 SHA 正在公网运行。双角色页面隔离、零模型路径和 P1、P2、P3、P5 通过。P4 错误拒答，执行详情缺少工具名称。负责人选择保留原定 SHA。

## 接管与工程证据

- 本地 `main` 接管时干净，较实际 GitHub `main` 领先四次提交。V1 基线为 `5fbc533455b1e5b6ae5544ac0415839fd99ef9f9`，候选目标为 `7692affb529238e6002e3465c8d82d6f2f565eda`。GitHub 普通快进成功，远端实际引用已回读确认。
- 代码备份 `D:\Project\shop-pilot-ai-backups\shoppilot-v1.1.0-pre-release.bundle` 为 4,275,380 字节，SHA-256 为 `068ca3f820cc4f8b9ade903f58394f63b1ac270f028b115745cebd4108d8ff4b`。`git bundle verify` 通过，包含 `main` 和旧 `v0.1.0` 可达历史。检查范围包含敏感路径、常见凭据格式和本机已知配置值，命中项经核对属于测试夹具。
- Gemini 报告 Python 5,107、Java 2,491、前端 12 项通过以及 TypeScript 与 Vite 构建通过。接管核对了最新 Java Surefire 批次共 2,491 项，0 失败、错误或跳过，并在 OCI 重新构建 Java 和前端候选制品。历史全量测试和真实模型实验本轮未重跑。
- 业务报告 `deepseek-report-688f9953.json` 与账本逐条对应 30 次 DeepSeek 请求。A1–A7 成功，A8 为预期缺参，报告内 SSE 与数据库的执行编号和终态一致。RAG 报告 `deepseek-rag-report-227a5e32.json` 对应 5 次 DeepSeek 请求，R1/R3 有来源，R2 无来源并拒答。两次隔离验收均记录 15 表、Redis DB 15 清零，账本保持原样。历史 RAG 使用 Fake Embedding。

## 现网备份与 ARM64 制品

| 项目 | 核验结果 |
| --- | --- |
| V1 现网运行 JAR | `b228bdb5cefd1d534b5372cd4dbcce11824d7ff9047668f659e1e8dfe2bb2f13`，与 V1 归档一致 |
| 生产备份 | `/var/backups/shoppilot-release-gate/v1.1.0-pre-20261212T094103Z-7d57eb5c/v1-before-v1.1.0.tar.gz.gpg`，75,618,399 字节 |
| 加密归档 SHA-256 | `34c75ce02bd615212a98292cd17eb15366e36cc1cd5f841d3565053691723d76` |
| 一致性边界 | Native 停新请求，旧 Nginx Worker 退出，RUNNING Execution、PENDING 回执、PROCESSING 知识任务均归零 |
| MySQL | `binlog.000003:142334`。隔离 MySQL 恢复验证 15 表计数一致。商家 1、账号 2、会话 2、执行 2、消息 3、知识文档 1，商品、订单、回执均为 0 |
| Qdrant / 知识原件 | 正式集合 1 Point，快照校验和经下载复核并检查归档结构。原件 1 份并保留哈希 |
| Redis | DB 14 为 0 键，AOF 开启，AOF 写入与 RDB 状态均为 `ok` |
| V1 / Docker 回滚资产 | `limited-v1-final-e9ca1ae33c88` 的两个加密包与旧清单哈希一致 |
| V1.1.0 Java JAR | `03297331718f56f2843fbea8a20608120a919342dffdd49bc9fb13dc06688449`，OCI JDK 17 构建成功 |
| V1.1.0 Python | ARM64 Python 3.11.13，候选依赖清单与 V1 相同，经服务账号导入验证。源码清单 SHA-256 `8a2439371fa881309d48820b7579c6f602d43226e67553fa3f52eb03ab161377` |
| V1.1.0 Frontend | OCI 的 `npm ci --offline` 与 `npm run build` 通过。文件清单 SHA-256 `1d04353e42f047bf664e8d25f1f480a3f4c69f79439978c9e18b34b0e5fba6b2` |
| 接管时资源 | 4 CPU，24 GB 内存、约 21 GB 可用，根分区 193 GB、约 180 GB 可用 |

首次切换中，全站维护规则将 Nginx 自身的健康探针变为 503，引发前端启动失败。Java/Python 已验证应用层恢复并保全备份。修正为只暂停 Native 业务 API，保留 `/healthz`，并以 binlog 与 15 表计数核对备份边界后继续。

重试通过。新 Java 与旧 Python 在目录工具关闭时启动成功；双端新版健康后再依次开放目录工具和快速路径。新 Python 的实际进程已加载 DeepSeek、`deepseek-flash`、Thinking 关闭，生产存储配置、内部认证与千问 Embedding 凭据逐项比对一致。Qdrant 集合为 green，稠密向量为 1024 维。新版前端由 Native Nginx 提供，现网 `/opt/shoppilot` 主仓库保持 V1 供回滚，运行制品直接来自准确的 V1.1.0 候选目录。

## 公网验收门禁

切换后首页、新版静态资源与 `/healthz` 均为 200，匿名访问会话 API 为 401。商家管理员可进入经营工作台、商品和订单页，并被拒绝进入平台管理入口。系统管理员实际显示 `SYSTEM_ADMIN` 且未绑定商家，访问商品管理回到平台入口。会话中 V1 执行 9 的详情可读，刷新后原会话及新版回复均可读。

| 场景 | 公网与持久化核验 | Chat / Embedding | 执行耗时 |
| --- | --- | ---: | ---: |
| 简单问候 | 成功，执行 11 | 0 / 0 | 295 ms |
| 能力介绍 | 成功，执行 12 | 0 / 0 | 80 ms |
| P1 商品 | 正式库无商品，正确返回空列表。执行 13，`list_products` 回执成功 | 4 / 0 | 2,547 ms |
| P2 订单 | 正式库无订单，正确返回空列表。执行 14，`list_orders` 回执成功 | 4 / 0 | 3,147 ms |
| P3 销售 | 上海昨日自然日 `PAID_AT_GROSS` 口径，销售额 0.00 CNY、支付 0 笔，经独立 SQL 核对。执行 15 | 4 / 0 | 3,369 ms |
| P4 知识 | **未通过**。正式知识库已有适用的退货规则，页面拒答且持久化来源为 0。执行 16 | 1 / 1 | 2,567 ms |
| P5 缺参 | `MISSING_BUSINESS_PARAM`，页面提示补充商品编号或 SKU，无工具回执。执行 17 | 2 / 0 | 1,838 ms |

公网验收消耗 15 次 DeepSeek Chat、1 次千问 Embedding、0 次 Qwen Chat、0 次重排、0 次自动重试。16 次 Provider HTTP 均为 200。五次执行均持久化 `deepseek/deepseek-flash`，共 18,949 输入 Token、895 输出 Token。预算守卫按场景在 HTTP 派发前计数，失败与超时也计入额度。七次公网聊天响应均为 HTTP 200，终态与持久化一致。P1–P5 在同一授权商家下核对执行、消息、回执与数据归属，所观察路径未发现跨商家数据、越权工具、虚构业务数据或虚构来源。

验收启动器已撤除，Python 正常入口为 `app.main:app`。账本保留于 OCI `/var/lib/shoppilot-v11-acceptance/ledger/calls.sqlite`，SHA-256 为 `def03e3249690fabc6348d268a96a797cae1552ede568a6934f654b90448c11f`。再次核对六服务全部 active，Native Nginx 配置通过检查，首页与健康端点 200、匿名会话访问 401，在途执行、待处理回执和处理中知识任务均为 0。Native 访问日志不含时间戳，可见 5 次 503，无法从该日志逐条区分维护窗口。最终主机负载 0.10 / 0.15 / 0.18，约 21 GB 可用内存、180 GB 可用磁盘。

## 公网缺口与发布判定

P4 的正式原件与数据库 SHA-256 一致，同租户的 Qdrant 片段通过应用来源签名验证。离线对照中，原问题筛出 0 条引文，仅去掉“本店”的同主题问法筛出 1 条。V1 与 V1.1 的检索和引文筛选模块内容一致。此缺口发生在现有字面筛选，拒答时没有伪造来源。离线定位消耗 0 次 Provider 请求。

前端执行详情依赖公开状态返回的 `tool_names`。从公网读取执行 13 的详情及查询状态，界面缺少“调用工具”，而生产工具回执已记录 `list_products`。Java 的 `ExecutionView` 当前没有该字段。该缺口影响诊断展示，商品与订单查询、销售、知识拒答和缺参提示的实际行为已验证。负责人选择保留原计划和原 SHA。本轮未修改业务代码，未创建或推送 `v1.0.0` / `v1.1.0`。

运行制品与 GitHub `main` 对应 `7692affb529238e6002e3465c8d82d6f2f565eda`。OCI `/opt/shoppilot` 保持 V1 源码和原制品入口供已验证回滚使用，现网候选目录是独立的 V1.1.0 检出。恢复操作先排空、关闭 Catalog Grant，随后恢复原 Python 和加密归档内的 Qwen 配置，再恢复 Java JAR 和前端入口。单次回滚保全所有新历史记录。 [增量发布 Runbook](V1_1_INCREMENTAL_RELEASE_RUNBOOK.md)
