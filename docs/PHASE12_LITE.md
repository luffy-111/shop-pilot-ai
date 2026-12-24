# Phase 12 Lite · 共享演示账号

本分支只交付代码。生产建号、迁移、索引、模型出站、部署均须另行授权。旧标签及发布配置不变。

## 体验与数据边界

在登录页选「Demo 演示账号」，从简历取得单独分发的演示密码，登录后进入商家工作台。访客共用 demo 账号、合成经营数据和每日额度。对话、消息、执行和恢复仅限创建它们的登录会话，退出或过期后重新登录不可见。禁止输入个人信息、真实业务资料或凭据。独立商家与正式商家共用应用和数据库，依赖业务归属校验，无法提供独立数据库级别的隔离。

- Java 只放行商家只读查询（含 Demo 专属只读共享额度查询 `GET /api/v1/demo/quota`）、创建会话、V1/V2 对话和退出。账号名、数据库中的专属商家编码、商家 ID、用户 ID 必须同时匹配。保留商家角色、Redis 登录、执行授权、工具回执和知识来源复核。前端仅作操作提示。
- 示例数据为拾味轻食 · Demo 店，商品类别用名称和 SKU 分组。36 件商品、360 笔订单、35 笔退款、3 条合成执行和 6 篇合成 Markdown。生成时按 UTC 向前覆盖 30 天，重跑 `DemoSeed seed` 不刷新日期，不伪造模型用量、工具回执或引用。需要保持近 7/30 天及昨日经营样本新鲜时，可在获批环境下通过独立环境变量 `DEMO_EXPECTED_DATABASE` 显式指定预期库名后使用独立非 Web 命令 `DemoSeed refresh --dry-run`（默认只读预览）与 `DemoSeed refresh --apply`（显式写入，按上海自然日固定锚点原子平移订单/退款业务时间，前置拒绝异常未来时间与库名不匹配，不触碰 V005/V006、对话/执行或普通商家，详见 [Lite-05C 报告](PHASE12_LITE05C_REPORT.md)），禁止清库。
- 复用商品、订单、昨天销售额与带「知识库：」前缀的问法。旧的共享历史及预置执行对新访客不可见。当前仅本地 Mock 可模拟回答，其他演示会话只能预览问法。额度不足或并发已满时返回 429，历史仍可读。销售分析沿用现有统计口径。已知路由和证据边界见[当前交接](CURRENT_PROJECT_HANDOFF.md)，上线前须分别复验推荐问法。
- 未新增注册、管理员入口、独立服务或生产开关。登录名 demo 和商家编码 SHOPPILOT_DEMO 为保留值。部署前如有同名账号或编码，先停止核对，禁止覆盖或重新绑定。

## Java 运行配置

通过受保护的 Spring 外部配置提供以下属性。默认两个 ID 均为 0，保留账号无法访问业务接口。启用时必须同时绑定 seed 返回的两个正整数，并提供审核过的费用上界。未绑定的普通商家保持原逻辑。

| 属性 | 默认 | 含义 |
| --- | ---: | --- |
| demo.merchant-id / demo.user-id | 0 / 0 | 唯一演示身份 |
| demo.daily-questions | 8 | 上海自然日的共享新执行数，0 可暂停 |
| demo.chat-limit | 4 | 包括 INTERPRET、REVIEW、工具选择与总结，绑定后范围 1–4 |
| demo.tool-limit | 2 | 单次执行允许的业务工具次数，绑定后范围 1–2 |
| demo.seconds | 45 | 执行截止时间，绑定后范围 1–45 秒 |
| demo.concurrency | 2 | 同时 RUNNING 的执行数，仍受原进程上限约束 |
| demo.daily-chats | 100 | 上海自然日 Chat 预留次数 |
| demo.daily-fen | 500 | 上海自然日预算，单位分 |
| demo.chat-fen | 0 | 每次 Chat 的预留，绑定后至少 7 分 |
| demo.retrieval-fen | 0 | 每次执行的检索预留，绑定后至少 1 分 |

Lite-03-R1 的 [费用审计与验收](PHASE12_LITE_COST_BOUND_REPORT.md) 仅覆盖候选配置和离线传输。绑定后并发、每日问题、每日 Chat 和每日分数不得超过表中默认值。真实 Demo 模型网络传输仍被拒绝。下方上线步骤须等待独立计费证明和生产授权，单独修改金额不会解除限制。

原语义协议要求规划和复核后才能调用业务工具。设为 2 会使正常商品、订单、销售链路无法完成。显式知识路径保留现有最多两次 Chat。限额由 Java 预留后经内部 P01 返回 demo_limits，Python 在共享模型计数器及工具派发前执行限制。普通 P01 不增加字段。不得通过改变语义历史或关闭证据验证绕过上限。

Java 在执行事务首次一致性读之前锁定演示商家行。按商家、用户和上海日期核对 V005 预留及活跃执行。每个新执行一次性占用全部 Chat 上限和「Chat 上限 × 单次费用上界 + 检索费用上界」。重复请求沿用已有冲突处理，失败、取消、超时、快速路径均不退还。费用按执行开始日期记账。进程重启不重置预留。无预算、表缺失或预留失败不派发。不要删除预留或依靠重启释放额度。

这是保守预算控制，不能据此计算真实账单。启用前核对实际 Provider 价目、最大输入、最大输出、缓存未命中及全部检索出站，把每项最坏费用向上取整到分。上界未经验证禁止启用。若希望每天至少 8 次提问，每次预留最多 62 分，超出则实际可用次数更少。模型、重排、计费规则或输出上限变化时重新评审。独立 CLI 索引费用不在访客预算内。既有普通商家额度不计入本表。

## 首次交付与回滚

1. 先在专用隔离库和 Mock Provider 验证，核对 UTC、MySQL 8、V001–V004 及目标数据库名称。核对备份、锁等待、磁盘、登录与会话创建限流、日志脱敏和回滚窗口。V001 含固定 USE，禁止在已有库重放。经批准后仅向指定库应用 [V005](../database/migrations/V005__demo_reservation.sql)，确认 demo_reservation 为空。
2. 从同一提交构建 Java、Python 和前端。先升级 Python，再部署带保护的 Java。所有 Java 实例必须已执行 Demo 访问控制，完成前不得创建或分发账号。无旧实例时再执行 seed。不要调用首次空库 Bootstrap。
3. 对独立 CLI 使用最小权限数据源。通过受保护的运行环境提供 DEMO_JDBC_URL、DEMO_DB_USER、DEMO_DB_PASSWORD，目标连接强制 UTC，连接串不放凭据。使用独立交互终端，关闭 SQL 参数日志和终端录制。以下命令在 backend-java 下运行，类路径依赖由现有 Maven 构建提供。

```sh
mvn -B -ntp -DskipTests package dependency:build-classpath -Dmdep.outputFile=target/demo-classpath.txt -DincludeScope=runtime
java -cp "target/classes:$(cat target/demo-classpath.txt)" com.shoppilot.demo.DemoSeed seed
```

4. 无回显输入演示密码，至少 12 字符且不超过 72 个 UTF-8 字节。仅提交 BCrypt 哈希至数据库。创建失败回滚，重复执行核对原身份和密码后直接返回，冲突停止。核对两个 ID、商家名、角色、数据量及正式用户数据不变。配置 Java 绑定和预算，待全部实例一致后验证权限。
5. 索引需单独批准合成正文出站和 Embedding 费用。index 使用现有后端运行配置、独立非 Web 进程、同一数据库与文档目录、同一 Redis 和已启用的索引服务。确认 Python 的回查连接指向配套 Java，确认知识检索、问答及真实工具已在获批范围启用。仅单进程串行执行。使用同一类路径执行以下命令。

```sh
java -cp "target/classes:$(cat target/demo-classpath.txt)" com.shoppilot.demo.DemoSeed index
```

6. index 通过登录会话和原知识服务建立索引，最后退出。已 READY 的同名文档跳过，失败或处理中停止，先由负责人核对来源、状态和恢复流程。不得赋予公开账号重建索引权限。确认六篇 READY、引用和拒答符合预期后才开放入口。分发密码前核验正式账号、跨商家访问、后台拒绝和耗尽后的历史回放。
7. 回滚先停止公开分发、禁用唯一 Demo 用户并验证会话失效，再撤回前端、Java 和 Python。只关闭页面无法撤销权限。旧版 Java 不含这些保护，切回前必须确保演示用户无法登录。保留 Demo 数据、向量和 V005 以便复核，严禁清空共享存储。

## 回归

从项目根目录执行 `pwsh -NoProfile -File ./scripts/check.ps1 -Suite Quick`，再分别执行 Contracts、Offline、Browser。Browser 通过本地 Mock 校验登录入口和按钮。Python 使用 Fake Provider、MockTransport 与 Qdrant 替身。Java DemoPolicyTests 检查权限、额度、上海日界线和普通商家。

DemoSeedIT 单独运行，只允许一次性 loopback MySQL 空实例。使用高位随机端口，专用库 shop_pilot_auth_test，UTC 会话，在内存中把 V001 唯一 USE 目标改为测试库后依序应用 V001–V005。创建仅含 marker CHAR(36) 一列的 demo_test_guard 表，写入本轮随机 UUID。测试要求临时实例仅在本机可达且不复用任何已有数据库身份。运行结束关闭并销毁该临时实例。Redis 会话为替身，不能代替 MySQL 8、Redis DB 15 和真实索引专项验收。

```sh
mvn -o -B -ntp -Dtest=DemoSeedIT,DemoPolicyTests -Ddemo.test.port="$TEST_PORT" -Ddemo.test.marker="$TEST_MARKER" test
```
