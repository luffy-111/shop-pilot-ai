# ShopPilot AI 商家工作台

工作台支持登录、经营概览、商品与订单查询、AI 助手对话和知识库文档管理。

## 本地运行

需要 Node.js 20.19+ 或 22.12+。在 `frontend/` 执行：

```powershell
npm ci
npm run dev
```

浏览器访问 `http://127.0.0.1:5173`。Vite 将同源 `/api` 请求代理到本地 Java 默认端口 8080。如开发 Java 使用其他端口，可将 `.env.example` 复制为 `.env.development.local` 并填写 `SHOPPILOT_API_TARGET`。该值仅供开发代理读取，不进入生产前端包。

可独立启动本地演示，无需 Java、Python 或数据库：

```powershell
npm run dev:mock
```

演示用户名为 `merchant-demo`，密码为 `demo-only`。演示服务只在本地 Vite Mock 模式注册，数据为合成夹具，页面明确标明环境。生产部署使用 `npm run build` 生成的 `dist/`，由同源站点将 `/api/` 转发给 Java，并将前端页面路径回退到 `index.html`。

## 演示账号入口

普通开发和生产构建默认隐藏登录页的“体验演示账号”按钮及说明。仅当构建时设置 `VITE_DEMO_ENABLED=true`（小写）才显示，修改后需重新构建。登录页右侧的静态报表预览独立保留。`npm run dev:mock` 始终显示入口和本地演示账号提示。

此开关仅控制入口展示，不会创建账号或限制手动登录。生产开放前须单独验收 Demo 账号、只读权限和服务端配额。不要在 `VITE_*` 变量中存放密码或密钥。

运行 `npm run test:e2e -- tests/demo-entry.spec.ts tests/demo.spec.ts` 校验生产构建和本地 Mock 的入口行为。

## 技术选型

- Vue 3、TypeScript、Vite 构成基础工程，Vue Router 负责路由守卫，Pinia 保存当前核验过的用户和商家。
- 评估了 Element Plus 与 Naive UI。Element Plus 的表单、下拉菜单和后续商品、订单所需的表格与分页有清晰的中文文档，支持按需引入及 CSS 主题定制。Naive UI 的类型化主题适合更复杂的主题切换。当前工作台使用单一主题，选用 Element Plus 的输入、按钮和下拉菜单，自行实现品牌、布局及导航。[Element Plus 组件](https://element-plus.org/zh-CN/component/overview.html) · [Naive UI](https://www.naiveui.com/)
- 请求层使用原生 Fetch，集中管理 `/api`、Bearer、JSON 响应信封和建流前 HTTP 错误。聊天流在相同客户端基础上读取响应字节，遵循服务端执行截止时间。

## 认证流程

登录调用 `POST /api/v1/auth/login`，再调用 `GET /api/v1/users/me` 和 `GET /api/v1/merchants/me`。只有身份、角色和商家一致时才进入工作台并保存令牌。页面刷新重新核验两条身份接口，受保护页面在核验期间等待。401 清理会话，403 显示权限提示，网络故障可重试核验。退出调用 `POST /api/v1/auth/logout`，立即清理本地状态，服务端撤销未确认时显示提示。

令牌保存在当前标签页的 `sessionStorage`，用户与商家资料只保留在内存。密码不持久化。令牌只通过 Authorization 请求头发送。登录后仅允许跳回已声明的内部模块路径。

## 代码位置

| 目录 | 职责 |
| --- | --- |
| `src/api/`、`src/types/` | API 客户端、认证与商家业务 DTO |
| `src/stores/`、`src/router/` | 认证生命周期、守卫及模块导航 |
| `src/layouts/`、`src/components/` | 工作台外框、页面状态、分页和详情抽屉 |
| `src/views/`、`src/composables/` | 登录、概览、商品、订单及可取消的页面请求 |
| `src/styles/`、`src/assets/` | 设计变量、响应式样式与品牌图片 |
| `mocks/`、`tests/` | 本地认证与业务演示、浏览器回归 |

## 界面与移动端验收

登录页右侧报表使用本地 Mock 概览截图（\`src/assets/report-preview.png\`），登录前不请求经营数据。更新图片时仅使用合成数据，不包含账号栏、凭据或真实店铺信息。

使用 \`npm run dev:mock\` 查看黑白工作台。桌面端核对日期口径、金额对齐、来源及执行详情。手机端检查底部导航、列表转为分栏记录、会话抽屉和输入区遮挡。运行 \`npm run test:e2e -- tests/v1-ux.spec.ts\` 复验移动布局。

## 经营页面与 Java 接口

| 功能 | 已接入接口 |
| --- | --- |
| 销售额、付款订单数、每日趋势 | `GET /api/v1/analytics/sales-summary` |
| 商品销量排行 | `GET /api/v1/analytics/top-products` |
| 成功退款金额、笔数和涉及订单数 | `GET /api/v1/analytics/refund-summary` |
| 最近订单、订单筛选与分页 | `GET /api/v1/orders` |
| 订单、商品明细与退款记录 | `GET /api/v1/orders/{order_id}` |
| 商品名称与状态筛选、分页 | `GET /api/v1/products` |
| 商品价格、状态与时间 | `GET /api/v1/products/{product_id}` |

概览默认遵循 Java 的最近七个完整上海自然日；退款和排行复用销售统计返回的 UTC 端点。自定义日期包含所选结束当天，发给 Java 的结束时间为下一日上海零点。下单日期也按上海时间转换，订单编号为精确查询。商品和订单列表沿用服务端的创建时间倒序。

商品图片、库存、全店商品销量总数和收货信息暂无对应公开字段。销量排行保留其自身的件数口径。业务页只提供查询与查看详情。

## AI 助手 Batch 01

| 功能 | Java 公开接口 | 契约 |
| --- | --- | --- |
| 会话列表 | `GET /api/v1/conversations` | `page,page_size`；`data:{items,page,page_size,total}` |
| 新建会话 | `POST /api/v1/conversations` | JSON `{title:null}`；201 返回 `data:{id,title,created_at,updated_at}` |
| 会话历史 | `GET /api/v1/conversations/{conversation_id}/messages` | `page_size` 与可选 `before_seq_no`；`data:{items,page_size,has_more,next_before_seq_no}`。消息包含 `id,execution_id,seq_no,role,content,status,sources,created_at`。 |
| 提问 | `POST /api/v1/chat/stream` | JSON `{conversation_id,client_request_id,content}`，正文上限为 16,384 个 UTF-8 字节。Bearer 鉴权，`Accept: text/event-stream`。 |

浏览器仅访问 Java。Python 的 J01 为内部接口。当前会话标题取自列表或创建响应，公开接口没有独立的会话详情、删除、重命名或执行取消。

公开 SSE 的公共字段为 `requestId,execution_id,conversation_id,seq,timestamp`。事件包括 `status(stage,message)`、`delta(text)`、`sources(items)`、`error(code,message,retryable)`、`done(status,persisted,assistant_message_id,duration_ms,prompt_tokens,completion_tokens)`。前端收到合规的成功终帧后读取 V14 同步已提交消息。真实 Worker 路径的正文由 Java 在 Finish 确认提交后公开，因此实际可能只收到一个正文事件。

聊天流按 UTF-8 增量解码，支持混合换行、跨块帧、多个事件合并和心跳。开启数据流后只接收当前执行和会话的连续序号。缺少终帧时保留当前会话的输入和部分回复，不自动重发。切换会话只切换视图，离开助手页面会释放浏览器端连接。

Markdown 关闭原始 HTML，KaTeX 输出 MathML，渲染后由 DOMPurify 清理。回答中的图片只保留替代文本，网页链接须符合 HTTP 或 HTTPS 协议。演示模式中的会话和答复是本地测试夹具。真实联调需要已有且获准的 Java Runtime 环境。

## AI 助手 Batch 02

- 从已经收到的 `status` 显示阶段。映射 `accepted`、`planning`、`generating`，未知阶段显示“正在处理请求”。详细记录保留实际事件的时间和顺序。真实 Worker 路径的 Java 接收器会屏蔽内部阶段，常见的公开序列从 `accepted` 直接到提交后的输出。
- 展开执行详情时按需发起一次 `GET /api/v1/agent-executions/{execution_id}`，使用现有商家 Bearer 会话。无请求参数或请求体。读取 `ExecutionView` 的状态、开始和结束时间、用量、耗时、脱敏错误及助手消息关联，并校验响应的会话和执行 ID。已有提交确认时，失败或过时的查询不会覆盖终态。过期的 `CHAT_API/RUNNING` 在 Java V16 处理侧可能触发既有的有界恢复。
- `RUNNING`、`SUCCEEDED`、`PARTIAL`、`FAILED`、`INTERRUPTED` 分别展示。持久化终帧可以确定结果，只有 `SUCCEEDED` 是完整成功。未确认时显示“执行结果待确认”。未知的 Token 或耗时显示“暂无数据”，服务端明确返回的零值仍显示零。
- 引用来自已提交的 SSE 回复或 V14 里对应助手消息的来源。按文档及片段标识去重，只展示存在的页码与章节。公开状态没有工具名、原始工具结果或完整内部步骤，V21 没有下载路由。
- 详情提供主动查询和重试。正在自动核对时，共用该执行的查询，不再发起并行请求。

## AI 助手 Batch 03

- 连接与执行状态分开记录。断线、EOF 缺少合法终帧、未持久化终帧以及重新进入页面时，已知执行 ID 通过 V16 核对执行、会话和原始请求键。运行中仍可能完成。查询超时后保留待确认状态，并提供「查询执行结果」。
- 每轮自动核对最多六次 V16 请求，查询间隔为 1、2、3、5、8 秒，总计最多 35 秒。已知 `deadline_at` 时，下一次请求必须在其后 5 秒内发起，以留出服务端终态确认时间。窗口届满会取消当前客户端查询。网络异常和临时服务错误可有限重试，401 沿用登录失效处理，403 停止自动查询。切换会话时，任务继续绑定原会话。离开页面或退出登录时释放浏览器资源。
- 终态与回复同步分开确认。V14 每轮最多查五页，游标保持 BIGINT 字符串。只有原会话中同时匹配执行 ID、助手消息 ID 和助手角色的记录才会替换临时回复，并同步已持久化引用。缺少关联消息时保留执行终态，可手动再核对。
- 当前标签页使用 `sessionStorage` 保存用户、商家、会话、请求键、可选执行 ID、开始时间、连接状态和最近状态。打开页面后仍以服务端为准。退出、登录失效或身份变化时清理。问题、草稿、回复和引用不写入存储。
- 首帧丢失时，V1 没有按 `client_request_id` 只读定位执行的接口。此时可刷新历史或明确结束本地核对。刷新历史不会猜测执行归属。原始提问不会自动重发，当前协议也没有 `Last-Event-ID` 或 SSE 事件回放。
- `CONVERSATION_BUSY` 可能来自仍在运行的执行或尚未释放的会话保护。即使独立恢复已提交 `INTERRUPTED`，原 Java Runtime 的会话登记仍可能保留。V16 结果确认不代表原会话已经重新准入。

## 知识库管理（Frontend 04）

通过商家工作台「知识库管理」进入 `/knowledge`。页面与助手引用沿用服务端的 `original_filename`。页码和章节只在助手收到有对应定位的来源时显示，文档详情展示的是整份文件的信息。

| 操作 | Java 公开接口 | 前端使用的契约 |
| --- | --- | --- |
| 上传 | `POST /api/v1/knowledge/documents` | V17，multipart 仅提交 `file`，由浏览器生成 boundary。支持 .pdf 和 .md，最大 10 MiB。 |
| 查询列表 | `GET /api/v1/knowledge/documents` | V18，`page`、`page_size`、可选 `keyword` 及 `index_status`。 |
| 查询详情 | `GET /api/v1/knowledge/documents/{document_id}` | V19，展示当前尝试、处理时间、分块、终态和公开错误。 |
| 重新索引 | `POST /api/v1/knowledge/documents/{document_id}/reindex` | V20，仅 FAILED 文档可操作，传入当前 `expected_index_attempt`。遇到冲突重新读取服务端状态。 |

- 请求沿用商家 Bearer 认证。V17 和 V20 同步等待索引，客户端按 T4 最多等待 150 秒。界面显示真实请求状态。已保存但索引失败时，可从反馈打开 V19。连接中断或超时后，需要先核对 V18 或 V19。
- 当前页及打开详情的 PROCESSING 文档共用逐文档的 V19 查询。自动查询最多五次，间隔为 2、4、8、12、16 秒，查询发起窗口最多 60 秒，并受后端 `index_deadline_at` 加 5 秒的边界约束。详情可手动刷新。离开页面和退出登录都会取消请求与定时器。查询失败或超时会保留最近一次服务端状态。
- 默认环境的 Java 索引路由可能返回 404，显示「知识库暂不可用」。鉴权失败沿用登录或权限提示，`INDEX_CONFIG_UNAVAILABLE` 提示配置暂不可用。READY 仅代表该文档索引就绪。生产 RAG 启用仍需独立验收。当前 Java 未提供 V21 原件下载路由。
- 本地 `npm run dev:mock` 使用演示文档及隔离会话数据。生产构建只连接配置的后端，联调请使用专用测试商家和获准的 Java/Python、存储及索引环境。

## V1 Final 体验优化

- 屏幕宽度不超过 640 像素时，工作台改用固定底部导航；桌面和平板继续使用侧栏。导航保留真实路由高亮、键盘焦点和底部安全区。
- 订单列表、最近订单和订单详情的“实际支付”区分真实金额、已支付零元和未支付：只有缺少实际支付且订单未付款时才显示“未支付”，不把未付款与零元混为一谈。
- 助手空会话说明当前支持销售问题和“知识库：”前缀，示例覆盖销售与知识库问答。点击示例只填入输入框，不自动发送。
- 助手回答支持复制原文；引用来源只展示服务端真实文件名、页码和章节，缺少位置时明确说明。
- 知识库上传抽屉说明保存、索引和可用性的区别；READY 只表示当前文档索引就绪，不代表生产 RAG 验收通过。
- 验收报告与截图见 [V1 Final 商家端体验优化](../docs/V1_FINAL_UI.md)。

## 验证

```powershell
npm run type-check
npm run build
npm run test:unit
npx playwright install chromium
npm run test:e2e
```

测试自行启停本地演示服务器。除认证回归外，还验证统计时间端点、部分请求失败、商品和订单查询参数、分页、详情以及 1440、1366、1024 和 390 像素下的交互。Windows 若已安装 Chrome，可设置 `$env:SHOPPILOT_BROWSER_CHANNEL = 'chrome'` 后执行浏览器测试。
