# ShopPilot AI V1 发布门禁

验收日期为 2026-12-12（Asia/Shanghai）。Osaka 原生部署此前通过真实 Qwen 销售及真实 RAG 联验，沿用 `NATIVE_V1_TECHNICAL_ACCEPTANCE = PASS`。本轮结论为 **`PUBLIC_RELEASE = PENDING`**。公网仍由原 Docker 入口提供服务。

## 上轮留档｜双商家隔离与独立许可

正式环境没有自助注册或额外商家创建 API。生产 Bootstrap 只接受空的商家与用户表。因此使用专用 `shop_pilot_auth_test`、Redis DB 15 和独立 Qdrant 集合。既有测试夹具创建合成商家，随后经正常登录、V17 上传、V19 详情及 V15 对话接口运行。Java、Python 和存储均为真实组件，模型和 Embedding 使用 HTTP 替身。

| 操作 | 观察结果 |
| --- | --- |
| A（7146）检索 Orbit | Execution 5078 引用 A 的文档 62，回答包含 17 个自然日 |
| B（7147）检索 Harbor | Execution 5079 引用 B 的文档 64，回答包含合成登记码 |
| A 检索 Harbor | Execution 5080 明确无足够证据，SSE 无引用 |
| B 检索 Orbit | Execution 5085 明确无足够证据，SSE 无引用 |
| Qdrant 和 V19 | 双向带租户过滤的 Point 回查均为空，双向跨商家文档详情均为 404 |
| Java P05 和 Finish | 146 项 Java 定向测试通过，包含 P05 证据核验、另一租户来源证明及提交前租户归属不匹配。新增场景的双向 P05 HTTP 负向步骤仍待完整复跑 |

隔离集成首轮已记录上述请求和 SSE。夹具在 B 的第二轮误用会话最早消息核对本轮请求，导致用例停止在 V14 断言。已改为按 `execution_id` 核对相关消息及序号。更新后 Java 已编译，隔离复跑在 Qdrant 连接处结束，随后开发虚拟机 SSH 连接超时。该用例仍待完整通过。已经执行过的隔离数据清理表计数 15 项均恢复为 0，Redis DB 15 恢复为 0，Python 退出码和三个 Registry 计数均为 0，日志确认删除本次专用集合。Python 知识问答、检索与 Qdrant 专项 118 项通过。本轮真实 Provider HTTP 请求为 0。

`POST /internal/v1/tools/sales-summary/permit` 排除在 V1 Limited Release 对外支持范围之外。它是绑定上下文的内部许可，核验服务身份、本轮 Grant、请求归属和独立计划，还需在 P02 校验尝试号和请求范围。Legacy 独立查询继续使用本轮 Grant 进入 P02 并产生 V003 回执。公网代理仅将公开 `/api/` 转发到后端。

代码证据见 [KnowledgeIngestionHttpIT](../backend-java/src/test/java/com/shoppilot/backend/persistence/KnowledgeIngestionHttpIT.java)、[Qdrant 租户过滤](../agent-python/app/clients/qdrant_store.py)、[P05 服务](../backend-java/src/main/java/com/shoppilot/backend/service/KnowledgeCandidateEvidence.java)、[Finish 回归](../backend-java/src/test/java/com/shoppilot/backend/service/AgentFinishServiceTests.java)及 [ContextSalesPermit](../backend-java/src/main/java/com/shoppilot/backend/context/ContextSalesPermit.java)。

## RAG 改写与无证据行为

| 问法 | 结果 |
| --- | --- |
| Orbit kit exchange window 是什么 | 5078 返回正确原文并引用本商家的 Markdown |
| Orbit 套件的换货期限是多少个自然日 | 5081 无引用，相关问题被拒答 |
| Orbit kit replacement deadline | 5082 无引用，同义问题被拒答 |
| 气象台本周降雨预测 | 5083 无引用，正确拒答 |
| Orbit kit exchange handling fee | 5084 无引用，正确拒答 |

使用两份原件的文本直接重放 `bounded_quotes`，在两份文档均已作为候选输入时，原词问句保留两份引文，其余四条均没有引文。Legacy 门禁要求归一化后的完整主题匹配原文，因而中英改写和英文同义词无法通过引文筛选。该结果可以定位引文门禁，真实 Embedding 对改写的召回率仍未测量。本轮保持 P05、Finish 和引文条件。来源必须经过 P05，由 Java 在提交时核验并写入快照。SSE 拒答可正常持久化，终态 `SUCCEEDED` 表示执行完成。

代码证据见 [字面引文门禁](../agent-python/app/knowledge/answering.py)及 [Python 检索和来源复核](../agent-python/app/knowledge/retrieval.py)。

## 原生合成数据归档与清理

| 租户 | 文档 | 原件 | Chunk ID / Qdrant Point ID | 页码 |
| --- | --- | --- | --- | --- |
| 1 | 1 | `osaka-native-acceptance-policy.md` | `70b83bd5-3450-5d85-a220-ec40fdfb1118` | 无 |
| 1 | 2 | `osaka-native-acceptance-handbook.pdf` | `26280486-d582-5fe6-b8a9-afa09ec2d664` | 1 |

两份本地原件与服务器原件 SHA-256 匹配。两份引用都在原生 Execution 3 的助手消息 6 提交快照中。历史浏览器采集记录到了 `sources` 事件但未解析 `items`，引用归属以已持久化快照及 Qdrant 元数据为证据。

[公开 Controller](../backend-java/src/main/java/com/shoppilot/backend/controller/KnowledgeDocumentController.java)只有上传、列表、详情和重新索引。正式删除能力缺失。原生文档、索引向量、文件和引用快照均原位保留在尚未对公网开放的原生链路。公网切换前需要有授权的正式清理路径，或经审批采用不包含合成资料的上线数据集，并核对知识文件、向量和已持久化引用的关系。

原件和此前验收记录保存在本机 `runtime-data/oci-native-acceptance/`。本轮脱敏数据库、部署、对话证据和校验清单保存在 `runtime-data/oci-native-release-gate/`。这两个目录均不进入版本库。

## 部署与数据差异

| 项目 | 原生 | Docker |
| --- | --- | --- |
| 服务与入口 | MySQL、Redis、Qdrant、Agent、Backend、Nginx 均 active。原生验收入口仅监听环回 18080 | 六容器 running/healthy，保留当前公网入口及四个命名卷 |
| MySQL | 8.0.46，UTC | 8.0.46，UTC。双方列、索引、约束和触发器摘要一致 |
| 商家、用户、商品、订单 | 1、2、0、0 | 1、2、0、0。用户记录的 `display_name`、`last_login_at`、`updated_at` 有差异 |
| 会话、执行、消息、回执、知识文档 | 2、3、6、1、2 | 1、0、0、0、0 |
| Redis | 7.0.15，16 个 DB，AOF 开启，审计时 DB 0 共 3 个登录状态键 | 7.4.12，16 个 DB，AOF 开启，审计时为空 |
| Qdrant / 知识文件 | 1.20.2，`shoppilot_knowledge_hybrid_v1` 为 green，1024 维余弦稠密向量，集合预留稀疏向量，应用运行于稠密检索模式。2 个 Point，2 份文件 | 1.20.2，集合和知识文件均为空 |
| 版本和运行配置 | Git `00e7cfe52dc506f9db7592130857b6b7c6bbdf60`。Legacy，qwen3.7-plus，索引与问答开启，历史继承、Typed v3、重排关闭 | Java、Frontend 镜像标签 `release-20261210-4156f1d`，Agent 标签 `v1`。mock/rules，Runtime、Recovery、知识索引与问答关闭 |
| 回滚资产 | 原生环境文件权限 600 | 原环境文件权限 600，保留原镜像和四个数据卷 |

当前 Docker 接收公网访问。计划以原生为切换后的唯一写入目标。两套环境的业务记录已分叉。上轮记录的 `display_name` 差异已在下文按恢复转发后的实值核对修正。登录时间和更新时间单独审议，凭据、账户所有权和业务数据均不能用整库覆盖方式同步。两套 Redis 中的会话和 Grant 各自失效或到期，切换后要求重新登录。

## 批准后的同步与切换步骤

1. 负责人先批准范围、窗口、数据权威归属和回滚责任人。保存两侧应用制品校验和、服务配置、知识文件清单、Qdrant 配置和对象映射。确认 TLS、有效证书和域名，现有内部端口继续只允许对应服务访问。
2. 加密保存两侧 MySQL 逻辑备份、Docker 部署资产和原生知识文件及 Qdrant 快照。记录 SHA-256 和可用的 binlog / GTID 坐标，在独立环境练习恢复并验证行数、样本记录与引用链。备份窗口避免 DDL。[项目 Docker 备份脚本](../deploy/scripts/backup-mysql.sh) · [MySQL 一致性备份](https://dev.mysql.com/doc/refman/8.0/en/mysqldump.html) · [Qdrant 快照](https://qdrant.tech/documentation/concepts/snapshots/)
3. 在旧入口启用维护模式并冻结写入，包括登录会话、Agent、知识上传和后台任务。等待运行中执行及索引退出，确认新旧环境都没有活动写入，保存最终 Docker 备份及差异清单。
4. 按稳定业务键及租户归属从 Docker 向原生同步经审批的增量。选择使用事务内的受控工具，先在恢复副本验证旧值、关联和行数，实际执行前复核差异，冲突停下。原生验收数据单独归档，不随业务增量传播。跨 MySQL、知识文件与 Qdrant 核对租户、文档、索引尝试号、文件哈希和引用映射。
5. 保持公网维护状态，预检 Nginx 配置、TLS 及 SSE 代理，受控释放 Docker 对公网端口的绑定并将 Nginx 入口指向原生。先用受限入口验证六项服务、登录、Agent、RAG、引用、V14/V16 和无跨商家泄露。记录开始接受公网写入时的快照或增量基点，最终批准后只开放原生写入。[Nginx 配置检查与平滑加载](https://nginx.org/en/docs/control.html)

## 回滚与释放门禁

- **公网开放写入前**，回到维护状态，确认原生只有已登记的验收写入，恢复 Docker 的旧入口并核对健康和重新登录。Docker 原配置的 Agent/RAG 仍关闭，回滚按旧版功能提供服务。
- **公网开放写入后**，先进入维护状态冻结两边写入并排空任务。保全原生新快照，依切换基点保全增量，覆盖订单、会话、执行、消息、文件、向量和来源关系。经审批在隔离恢复副本验证可重放增量和能力兼容性，再受控回同步到 Docker。增量有冲突、旧版本无法承接知识对象、或恢复校验失败时保持维护状态，先修复原生或完成受控转换。不得只调整 Nginx 将新增写入留在无法访问的实例。
- 开放前需取得完整双商家 P05 联验证据，处理合成数据及历史引用，并演练备份恢复和增量回滚。对同义问句拒答的产品范围须明确，若需要支持，应补齐质量证据并保持来源门禁。原生和 Docker 均继续保留，本次未执行同步、停写或公网切换。

## Release Gate Closure

### 当前验收进展

| 门禁 | 证据 | 判定 |
| --- | --- | --- |
| 双商家 P05 | 保留 A（7146）、B（7147）的双向拒答 SSE、空跨租户 Point 查询和双向 V19 404。按 `execution_id` 对齐历史的夹具可编译。专用环境 SSH 超时，双向直接 P05 HTTP 结果仍缺失 | PARTIAL |
| Finish | 定向回归证明另一租户、过期或停用文档的来源无法提交，失败事务不会发布来源。本轮未补得真实隔离链路的新证据 | 离线 PASS |
| 改写 | 复用两份原文与既有拒答证据，确认旧字面门禁即使已有正确候选也会拒绝。新增有限换货期限表达支持，默认关闭。未发出真实 Embedding 请求，真实向量和 Top-K 尚未验收 | PARTIAL |
| 合成资料归档 | 增加 Java 和 Python 共用的运维停用配置，在测试中保留向量、拒绝新检索和新 Finish。Native 实例未应用停用配置，Execution 3、消息 6 与归档原件继续保留 | PARTIAL |
| 数据核对 | Osaka 转发恢复后重新核对，两套 MySQL 的 15 表计数与上轮一致。两名用户的显示名称逐字一致，保留的行级日志没有改名事件。两侧 Redis 当前无业务键，原生两点、原件和历史引用完整 | 只读 PASS |

本轮离线回归结果为 Python 181 PASS、Java 148 PASS，Java 含测试编译。两份归档原件直接作为候选时，六种问法的引文决策为 6/6，记录位于 `runtime-data/oci-native-release-gate/closure-quote-replay.json`。真实 Qwen、Embedding 和 Rerank 请求均为 0。本轮没有进入隔离环境的数据写入阶段，清理证据仍对应上轮调用。

专用开发环境恢复后，从 `backend-java` 运行现有隔离入口，事先确认 `shop_pilot_auth_test`、Redis DB 15、已授权 Qdrant 回环转发和已注入的测试凭据。测试维护独立的临时集合，针对发布门禁仅使用 `dense` 替身模式。

```powershell
$fixtures = (Resolve-Path '..\runtime-data\oci-native-acceptance').Path
mvn.cmd -o -B -ntp '-Daether.syncContext.named.factory=rwlock-local' `
  '-DargLine=-Djdk.httpclient.disableRetryConnect=true -Djdk.httpclient.enableAllMethodRetry=false' `
  -Pauth-integration '-Dit.test=KnowledgeIngestionHttpIT#releaseGateChecksTwoTenantsAndLegacyQuestionVariants' `
  '-Dshoppilot.batch05.mode=dense' '-Dshoppilot.release.gate=true' "-Dshoppilot.release.fixtures=$fixtures" `
  test-compile failsafe:integration-test failsafe:verify
if ($LASTEXITCODE -ne 0) { throw '隔离发布联验未通过' }
```

对换货期限的新增规则要求完整问句匹配带名称的商品套件，证据句必须出自同一商品原文并明确自然日数和起算点。问句不能添加费用、假期扣除或其他限制。证据冲突或截断丢失限定条件时拒绝。三条改写的适配结果使用原文原字符，模型仍只能选择经 P05 验证的已有引文编号。已有字面匹配路径、P05、Finish、SSE 及 Legacy 默认均保持。开关 `KNOWLEDGE_EXCHANGE_PARAPHRASES_ENABLED` 默认 `false`，后续开放前逐条保存实际 Embedding 维度及有限值校验、Top-K Point/Chunk 和排序、P05、引文取舍、Finish 快照。真实召回不足与引文门禁拒绝按这六个阶段独立归因。

运维停用项采用 `KNOWLEDGE_ARCHIVED_DOCUMENTS` 的 `merchant_id:document_id` 逗号分隔清单，默认空，最多 100 项。无需数据库迁移。停用当前两份已归档资料的候选值为 `1:1,1:2`，应用前要重核原件 SHA-256 和 Point 归属。Java P05 和 Finish 复用同一停用条件，Python 只对对应商家的稠密查询、混合检索两分支及融合查询排除该文档，直接来源回查也拒绝。已提交历史使用原有快照，文档详情可用于审计。应用顺序为在维护状态排空 Agent 任务、令 Java 和 Python 读取同一份配置、先确认 Java 拒绝新来源再确认 Qdrant 查询不返回停用对象、核查 Execution 3 和消息 6 快照哈希与两点原文件都仍存在。配置不一致时维持维护状态，任何回滚也须保留停用约束。

### 数据权威与差异清单

以下数量于 2026-12-12 12:35（Asia/Shanghai）通过恢复的转发重核。迁移时以停写后的重算结果为准。

| 对象 | Docker | Native | 处理规则 |
| --- | ---: | ---: | --- |
| merchant | 1 | 1 | 以 Docker 公网业务字段为预期来源，按 ID、merchant_code 和租户归属核对 |
| sys_user | 2 | 2 | 显示名称一致，不安排名称字段同步。保留两侧记录，切换前重新核对身份字段与登录元数据 |
| conversation | 1 | 2 | 对比归属、会话键、next_message_seq 和历史，单独标记 Native 验收会话 |
| agent_execution | 0 | 3 | 比对请求键、幂等键及终态。已归档验收执行保留原编号 |
| chat_message | 0 | 6 | 保全历史引用快照。合并前核对同执行角色唯一和会话消息序号 |
| agent_tool_receipt | 0 | 1 | 伴随对应 Execution。核对 tool_call_id、tool_seq 和承诺的持久化证据 |
| knowledge_document / Chunk / Point | 0 / 0 / 0 | 2 / 2 / 2 | Document 1、2 同属租户 1。两个 Point 原位保留供审计，应用停用清单后退出正常检索 |
| product / orders / order_item / refund | 0 / 0 / 0 / 0 | 0 / 0 / 0 / 0 | 重新核对真实商品、订单及退款是否在审计后写入 |
| V004 上下文与澄清四表 | 0 / 0 / 0 / 0 | 0 / 0 / 0 / 0 | 如停写后出现行，按实际 FK 拓扑迁移并核对会话归属 |

显示名称争议已核清。两名用户的当前值逐字一致。Docker 在北京时间 12 月 10 日 19:43:58 记录了两名用户的插入，Native 在 12 月 11 日 23:46:40 记录了同一批账户的插入。Native 插入事件中的登录时间与 Docker 一致，目前两边 `created_at` 也一致，符合从已有数据导入的特征。保留的行级日志覆盖 Docker 11 次、Native 3 次 `sys_user` UPDATE，全部保留原显示名称。记录没有提供操作人身份，未发现可证实的用户主动改名。商家管理员的 `updated_at` 在 Docker 为 12 月 11 日 09:39:59.569，Native 为 12 月 12 日 00:16:56.284，分别与本侧最后登录时间相差 3 毫秒和 55 毫秒。上轮提示的名称差异本次无法复现，按本次字段值与行级证据更新迁移基线。原始值与详细时间保存在本机忽略目录 `closure-mysql-audit.json` 和 `closure-display-name-binlog.json`。[用户 Mapper](../backend-java/src/main/java/com/shoppilot/backend/mapper/SysUserMapper.java) · [MySQL 行级日志读取](https://dev.mysql.com/doc/refman/8.0/en/mysqlbinlog-row-events.html)

两侧 Redis 均开启 AOF，重核时均无键。仍需在切换窗口检查是否出现运行中 Grant、锁或索引状态，登录状态不复制。两侧 MySQL 的 GTID 均为 OFF，增量定位保存实际 binlog 文件、位置与切换时间。Native 的两个 Point 仍属于租户 1 的文档 1、2，两份原件哈希通过，Execution 3、消息 6 的引用与 Point 完全对应。停用策略尚未应用。当前存储证据见本机忽略目录 `closure-live-storage-audit.json`。

### 负责人批准后执行的 Runbook

| 步骤 | 操作 | 进入下一步的条件 |
| --- | --- | --- |
| 1. 初始备份 | 创建权限 0700 的加密备份目录，设 `umask 077`。Docker 使用项目备份脚本，Native 使用本机专用管理身份做 `mysqldump --single-transaction --quick --routines --events --triggers --databases shop_pilot`。记录两侧备份时间、SHA-256、制品摘要和可用 binlog 坐标。另存知识文件清单与只读可核验的 Qdrant 快照 | 备份非空、原件哈希可核对并离线保管，备份窗口内没有 DDL |
| 2. 恢复演练 | 分别还原到隔离 MySQL 与 Qdrant，部署资产与知识原文件用隔离副本。确认目标实例和 DB 明确隔离后才恢复，避免 `--databases` 生成的 `USE` 指向运行库 | Schema、15 表行数、关键行、知识原件哈希、Chunk 归属和历史引用一致，记录恢复耗时 |
| 3. 冻结并确定基点 | Docker 公网入口进入维护，关闭会产生写入的入口和后台任务，Native 保持无公网写入。等待两套系统的 RUNNING 执行和索引尝试结束。重做终局备份、差异和数据范围确认 | 公网写入已停，无活动执行或索引。记录切换基点，在 Redis 仅保留运行状态清单，无需迁移登录、Grant、锁或索引凭据 |
| 4. 同步增量 | 在副本预演签字后的差异。按商家、用户、商品、订单、明细和退款、会话、执行、消息与回执、V004 绑定依赖顺序交易式同步。知识文档先核对上传者，文件和向量按文档与尝试号准备，来源引用保留一致关系 | 比对归属元组、FK、唯一键、幂等键、消息序号、Hash、向量和来源。ID 冲突须预先审批映射。保留两点停用策略和历史引用。任何不明差异保持维护 |
| 5. 入口切换准备 | 保持维护，测试 Native Nginx 配置和 TLS。释放 Docker 的旧公网监听后才让 Native 绑定公网端口。保留两套上游配置，Java 和 Python 管理端口保持内网访问，应用统一停用清单 | `nginx -t`、端口归属、TLS 和 Nginx 上游均符合预期，容器及卷仍可用于回滚 |
| 6. 放行前点验 | 经受限入口用核验账号重新登录。核对 Agent 销售、RAG、引用和 V14/V16，检查 `status → sources/delta → done`、响应不缓冲以及持久化一致。观测六服务健康、Nginx 5xx、Java Finish 和 SSE 异常 | 受限验收及预先批准的错误率门槛通过，标记开始接收 Native 公网写入的时间及基点，然后才对公网放行 |

[项目备份入口](../deploy/scripts/backup-mysql.sh) · [MySQL 一致性备份](https://dev.mysql.com/doc/refman/8.0/en/mysqldump.html) · [Qdrant 快照](https://qdrant.tech/documentation/concepts/snapshots/) · [Nginx 平滑加载](https://nginx.org/en/docs/control.html)

**回滚判定。** 公网写入前，维持维护并核对 Native 只有已登记的验收写入，再恢复旧 Nginx 监听和 Docker 应用。公网写入后，先冻结两边并基于切换基点抓取 Native 业务、执行、知识原件、向量及快照的增量。在隔离副本验证入库、外键、幂等及旧版本读取兼容性，审批后回同步，再恢复旧入口。增量无法无损回放或历史知识引用无法读取时保持维护状态。Docker 在当前配置下恢复旧版范围。
