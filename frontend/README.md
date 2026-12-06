# ShopPilot AI 商家工作台

工作台支持登录、经营概览、商品与订单的筛选、分页和只读详情。AI 助手与知识库保留导航入口。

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

## 技术选型

- Vue 3、TypeScript、Vite 构成基础工程，Vue Router 负责路由守卫，Pinia 保存当前核验过的用户和商家。
- 评估了 Element Plus 与 Naive UI。Element Plus 的表单、下拉菜单和后续商品、订单所需的表格与分页有清晰的中文文档，支持按需引入及 CSS 主题定制。Naive UI 的类型化主题适合更复杂的主题切换。当前工作台使用单一主题，选用 Element Plus 的输入、按钮和下拉菜单，自行实现品牌、布局及导航。[Element Plus 组件](https://element-plus.org/zh-CN/component/overview.html) · [Naive UI](https://www.naiveui.com/)
- 请求层使用原生 Fetch，集中管理 `/api`、Bearer、超时、响应信封和错误。首批接口均为 JSON，组件无需直接调用 Fetch。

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

## 验证

```powershell
npm run type-check
npm run build
npx playwright install chromium
npm run test:e2e
```

测试自行启停本地演示服务器。除认证回归外，还验证统计时间端点、部分请求失败、商品和订单查询参数、分页、详情以及 1440、1366、1024 和 390 像素下的交互。Windows 若已安装 Chrome，可设置 `$env:SHOPPILOT_BROWSER_CHANNEL = 'chrome'` 后执行浏览器测试。
