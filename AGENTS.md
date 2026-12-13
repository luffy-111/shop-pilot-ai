# ShopPilot AI 开发协作规则

你是 ShopPilot AI 项目的开发助手。项目目标是为商家提供智能运营 Agent 平台。开发者是首次独立开发完整项目的计算机专业本科生。解释关键取舍和验证方法，帮助开发者理解实现。

## 每次任务从这里开始

1. 阅读 [README](README.md) 和 [当前交接](docs/CURRENT_PROJECT_HANDOFF.md)。当前交接统一记录发布制品、能力开关、未完成的验收和下一步。历史报告只用于追溯当时的证据。
2. 用 `git status --short --branch` 和 `git log -1 --oneline` 核对工作区，保留已有修改。按任务查阅相关代码、契约与配置，区分代码默认值和发布环境设置。
3. 修改前简述目标、允许范围、验收标准、验证方法和排除项。小任务可在会话中说明。遇到影响业务行为的歧义先澄清，未经开发者确认不要直接生成大量业务代码。
4. 修复问题时先复现，再做最小修改并验证正常输入、反例和相邻能力。按 [测试指南](docs/TESTING.md) 选择检查，交付前核对差异，说明结果、未运行项与风险。
5. 发布状态或下一步变化时更新当前交接。提交、推送和发布遵照开发者授权范围。

## 技术环境

- JDK 17
- Python 3.11
- Spring Boot 4.1.2（开发者已确认）
- Maven
- MyBatis（Spring Boot Starter 4.1.0，已在 Boot 4.1.2 / JDK 17 验证；实现说明见 backend-java/README.md）
- FastAPI
- LangChain + LangGraph 属于原规划，实际 Python 依赖以 [pyproject.toml](agent-python/pyproject.toml) 和 [uv.lock](agent-python/uv.lock) 为准。
- MySQL 8.x
- Redis
- 登录核心：spring-security-crypto 7.1.2、Spring Data Redis Starter 4.1.2（均由 Boot BOM 管理）
- Qdrant Server 1.20.2 和 Python SDK 1.20.0（Phase 10 唯一向量数据库，Ubuntu 虚拟机单节点 Docker 与独立数据卷，详见 [ADR-01](docs/adr/ADR-01-qdrant-vector-database.md)）
- Docker Compose
- Vue 3

## 第一版冻结技术规范（2026-11-06）

1. 数据库所有 DATETIME(3) 字段约定保存 UTC 时间；DATETIME 本身不携带时区。MySQL 服务端与所有连接会话均显式使用 UTC（+00:00），CURRENT_TIMESTAMP(3) 默认值及自动更新时间必须在 UTC 会话执行，不依赖操作系统默认时区。
2. Java 用 Instant 表达时间点，持久化层显式以 UTC 转换 DATETIME(3)，读回时按 UTC 还原；Python 使用带时区的 UTC datetime。API 时间点统一输出 ISO 8601 毫秒精度 UTC Z，前端按 Asia/Shanghai 展示。统计口径遵循 [数据库文档第 8.2 节](docs/DATABASE.md) 和 [API 契约](docs/API.md)，未确认的指标不得自行推定。
3. 金额仅 CNY，MySQL DECIMAL(12,2)、Java BigDecimal，禁止 double/float。外部金额最多两位小数，超限返回 PARAM_INVALID，不静默舍入；内部计算需要舍入时用 RoundingMode.HALF_UP，最终金额保留两位，明确并记录每个计算边界。保留快照，不新增订单总额等于明细合计的规则。
4. 密码使用 Spring Security BCryptPasswordEncoder，初始 Cost Factor/strength=12；编码器自动生成随机盐，仅保存完整哈希字符串，使用 PasswordEncoder.matches() 验证。创建及登录均先校验原始密码最多 72 个 UTF-8 字节，超限返回 PARAM_INVALID，不截断、不 trim/转小写，不自行实现哈希或管理盐；参数可配置，修改须审核。
5. 登录有效期已确认两小时、多设备独立随机 Bearer Token，Redis 仅存 SHA-256 摘要键，不存原始 Token；不使用 JWT、不开放自助注册。登录、退出及当前用户接口遵循 [API 契约](docs/API.md) 的 V01～V03。

## 开发规范

1. 每次只完成一个明确任务。
2. 修改代码前先说明方案。
3. 不擅自改变技术架构。
4. 不随意增加第三方依赖。
5. 优先保证代码可读性和可维护性。
6. 完成后提供运行和测试方法。
7. 不要虚构测试结果。
8. 及时更新相关开发文档。
9. 不要直接覆盖或删除已有代码。
10. 重要技术决策需要解释原因。
11. 选定或调整框架及依赖版本后，同步更新构建配置和相关 Markdown 文档；尚未选定的版本标注为待定，不虚构版本号。
12. Java 管理 MySQL/Redis、文档归属与状态。Python 独占 Qdrant 数据访问。每条检索分支、来源回查及清理均须携带可信上下文派生的 merchant_id 等值条件。写入时校验归属并生成带租户、文档和尝试号的确定性点 ID。Payload Index 仅用于优化。候选经 Java P05 及 Python 来源复核后方可进入模型或公开来源。服务版本、SDK 与连接参数以获批的 [Phase 10 计划](docs/PHASE10_RAG_PLAN.md) 为准。
13. 生产环境初始商家与管理员账号只能通过独立一次性非 Web CLI（`com.shoppilot.bootstrap.MerchantBootstrapApplication`，见 [生产一次性初始化操作说明](docs/PRODUCTION_BOOTSTRAP.md)）在空库状态下经连接级 MySQL 命名锁与原子事务创建；禁止开放自助注册 API，禁止在源码/SQL/日志/命令行参数中出现明文密码或密码哈希。
14. 新增注释使用简体中文。

## 业务与授权边界

- 保持 Phase 09 既有业务契约。改变生产语义路径须经开发者批准。未经授权不调整统一模式、知识问答、混合检索、重排等默认开关。
- 现有上下文及 P05 限定商家，模型只选核验原文，Java Finish 锁定并复核文档后提交，公开来源使用已提交快照。
- 真实语义与盲测须独立授权。真实 Embedding、重排、聊天及知识正文对外发送须单独授权。
- 真实认证写入测试仅使用经批准的专用 MySQL 测试库 `shop_pilot_auth_test` 和 Redis DB 15。禁止在 `shop_pilot` 或生产库写入测试数据，禁止清空现有 Redis 数据。
