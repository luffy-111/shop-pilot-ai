# Phase 12 Lite-05B · Demo 登录与访客隐私

2026-12-24 · READY_FOR_REVIEW · 仅本地开发及隔离验收。未推送，未发布。

## 交接与分支

- 已 fetch，main 与 origin/main 同为 `08d492688160f5b8cd59620efa354102883c47dd`。[PR #10](https://github.com/luffy-111/shop-pilot-ai/pull/10) 仍为 Draft，未合并。以其 Head `70b41fd59ff0950ba05ff6cdd38fa7946d62a825` 创建 `feat/phase12-lite-05b-demo-experience`。[Offline #32](https://github.com/luffy-111/shop-pilot-ai/actions/runs/51326254965) 成功，只覆盖基线。
- 接手时所在的本地 Lite-04C-01 分支保留在 `7493770d61ba4d1e7a460f9ed6581a54fda913bd`，是 R1 后继。已阅读其报告，未合入持久派发机制。保护分支仍为 `70cd89167c2265aa20ff3b43687fbe39f64e3db9`，v1.1.0 仍指向 `cd6f2fb55508e955a7dd1260787baf2ac1c7df9b`。
- 唯一原有未跟踪文件 [Gemini 05A 审计](PHASE12_LITE05A_DEMO_READINESS_AUDIT.md) 按原文归档，Git blob `f4557aa41056729a60dc5acb5d3619dfca96576f`。保留第 3、4 行原始 Markdown 硬换行。
- 后端 `9491c9293460cd2abc5afe463627339e1c0501e5`，前端 `78cf1826ced60292861d5630d10f48194a722125`。差异用 `git diff --stat 70b41fd...HEAD` 查看。

## 隐私复现与选择

基线隔离库中，同一账号两次登录取得不同 Token，均列出 14 条会话，首页包含相同 ID 39、13、14。另一登录读会话 1 的消息和执行 1 均返回 200。原商家、用户过滤无法区分共享身份下的两个访客。

| 方案 | 权限、生命周期与代价 | 决定 |
| --- | --- | --- |
| A 共享历史并提示 | 保持原库和额度，但历史可见 | 排除 |
| B 每人临时用户 | 可复用用户归属，需签发、禁用、清退，重新设计固定用户绑定及预算汇总 | 暂不引入 |
| C 登录会话归属 | 沿用账号和随机 Bearer，Redis 保存短期 ID 集合，无迁移或新公开接口 | 采用 |

LoginSessionService 在会话创建提交后用 Lua 核验登录摘要键剩余有效期，绑定服务端返回的会话 ID，集合随登录过期，退出同删两键。ConversationController、ConversationService 和 ConversationMapper 限定商家、用户及本登录集合后分页。消息、ChatStreamController V1/V2、AgentExecutionStatusController 详情、澄清和按请求查询均先核验归属，再允许启动或恢复。陌生或遗留会话 404，Redis 故障关闭，绝不回退账号历史。原有 Grant、身份、登录守卫、执行预算和 Python 路径不变。

边界是一次登录。复制同一有效 Token 等同同一访客。退出不物理删除 MySQL 数据。若写库成功后绑定失败，可遗留不可见记录。当前按登录读取完整 ID 集合并使用 SQL IN，公开前需评估空会话创建频率、数据留存及大集合分页。Redis 多键操作沿用单实例部署。回滚旧后端前须先封禁 Demo 登录并撤销存量会话，以免旧查询再次展示共享历史。

## 体验

LoginView 聚焦演示密码，区分本地与简历密码提示。商家布局展示只读、合成数据和隐私提醒，从概览进入商品、订单退款、经营与知识库示例。复用 auth store、路由和现有退出清理。仅开发 mock 模式模拟回答，Mock 身份和知识写保护由本地服务处理。其他 Demo 构建只能预览问法，按钮和回车共用发送校验。生产入口仍要求 VITE_DEMO_ENABLED 精确等于 true，未设置该生产开关。前端预览不能替代服务器出站保护。

## Osaka 隔离验收

经东京跳板核验专用库 shop_pilot_lite02_test、demo_test_guard 和独立 Redis DB 15 的 terminal-it-guard 一致。复用 MySQL 8.0.46、Redis 7.0.15 和原有表结构。仅本地回环启动 Java，关闭运行时和定时恢复，未运行迁移。临时验收脚本不入库。

| 范围 | 结果 |
| --- | --- |
| 登录与隐私 | 两个独立 Chromium 上下文通过页面登录，身份为 demo。使用各自 Token 经真实 HTTP 创建会话 123，A 列表 1、消息 200，B 列表 0、读取该消息及旧执行 1 均 404，跨会话 V1 SSE 404。V2 和恢复前拒绝另有 MockMvc 验证。 |
| 退出 | 页面退出 200，sessionStorage 登录项为空，旧凭据 401，B 仍 200。重新登录读取 A 会话 404。 |
| 经营数据 | 商品 36、订单 360、明细 360、退款 35。列表数量匹配，订单 5 含明细及退款。销售、退款汇总和商品排行在 2026-12-01 至 12-21 样本窗口返回 200。最后订单在 12-20，近期窗口可能为空。 |
| 访问控制 | 写知识库 403，注入其他商家 ID 400。普通测试商家登录、身份、列表、自己的消息、退出成功，读 Demo 商品 404，Demo 读普通商家会话 404。 |
| 共享预算 | 两次登录的真实 Redis 身份，临时 Java 校验器在同一 MySQL 回滚事务内交替调用 DemoPolicy.lock、deadline、reserve。8 笔各 29 分合计 232 分，之后双方均 RATE_LIMITED。锁仍按商家，汇总仍按商家、固定用户及上海自然日，500 分未变。未模拟并行抢锁或实际计费，8 次先触限，未单独耗尽 500 分。 |

过程记录：初次本地 JVM 缺少禁重试启动参数，补齐后启动。辅助脚本带空 JSON 退出返回 400，核对后只清理本轮前缀 4 个键，改为空请求体，后续三次退出均 200。补验一度出现 AUTH_STATE_UNAVAILABLE 503 和 SSH 握手超时，未断言两者同因。延长临时连接等待、重新确认隔离标记后通过。最终该前缀 0 键，临时会话已清除，18 条会话、9 条执行、0 RUNNING，原 4 笔 180 分及 2 笔 90 分保留。未重置自增序列、库、账号或独立 Redis。未接触生产。

## 本地回归

| 套件 | 结果 |
| --- | --- |
| Java 定向 | DemoVisitorPrivacyTests、LoginSessionServiceTests、DemoPolicyTests、ConversationControllerTests、AgentExecutionStatusControllerTests、ChatStreamControllerTests 共 187 通过，0 跳过 |
| Python 定向 | test_demo_cost、test_knowledge_retrieval、test_knowledge_answering 共 205 通过 |
| Quick | Python 259、Java 36、前端单测 12 通过 |
| Contracts | Python 111、Java 14 通过 |
| Offline | Python 5254、TCP 15、Java 2541、前端单测 12，生产构建通过，退出码 0 |
| Playwright | 112 通过，覆盖 4 种入口配置、模拟登录错误、非 Mock 预览禁止发送、6 种移动视口及普通商家回归 |

通过 scripts/check.ps1 分别运行三套检查，在 frontend 执行 npm run test:e2e -- --workers=2。套件存在重复覆盖，不累计。保留 KNOWN R01-on、R03-on、R06-off/on、R09-on、R10-on 和 OBSERVE K06、K07。未触发新远端 CI。

## 后续边界

隔离库知识文档 0，六篇合成材料尚未索引。真实 Agent、正常流式回答及续接、真实 RAG、跨进程派发与供应商计费均未在本轮验收。Chat、Embedding、Rerank 调用合计 0。待 ChatGPT 独立审查分支衔接。未推送、建 PR、合并、部署、开放公网或写生产。
