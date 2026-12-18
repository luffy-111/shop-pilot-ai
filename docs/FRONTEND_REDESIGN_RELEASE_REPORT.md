# ShopPilot AI — 黑白极简前端重构正式生产发布报告

- **正式发布时间**：`2026-12-18 22:45:29 Asia/Shanghai`（`2026-12-18T14:45:29Z`）
- **发布范围**：仅更新 Vue 3 商家工作台前端静态制品（不含后端升级、不含数据库迁移、不开放 Demo 账号）
- **冻结发布提交**：`482a59a427a4a38308118f37afac40eb5575bce8`（`main`）
- **发布结论**：`FRONTEND_REDESIGN = CLOSED` · `FRONTEND_PRODUCTION_DEPLOYMENT = PASS` · `ROLLBACK = NOT_REQUIRED`

> [!IMPORTANT]
> 本次发布与验收全程采用只读操作，**未执行任何真实模型调用、知识文档上传、重新索引或非授权业务写入**。经营助手页面的公网验收仅核验历史已提交消息、引用来源快照及 V16 执行详情（Execution `#25`）在新版前端的展示兼容性，不得将其等同于本轮重新执行真实 Agent/RAG 模型验收。

---

## 1. 重构背景、设计方向与页面范围

为提升 ShopPilot AI 商家工作台的商业级 SaaS 质感、信息层级清晰度与移动端可用性，负责人确认采用**黑白极简视觉方向**并完成独立重构：

- **确认视觉特征**：黑白灰中性配色、单色购物袋 Logo、黑色主操作按钮、浅灰导航选中态与精细分隔线；移除旧版紫色渐变、欢迎横幅及彩色指标图标；经营数据按销售与退款分组展示；AI 回复采用文档式阅读布局并突出知识引用及执行详情；提供移动端底部导航与响应式列表/抽屉。
- **六个核心重构页面**：
  1. 登录页（`/login`，右侧保留独立静态报表预览，生产默认关闭 Demo 登录入口）
  2. 经营概览（`/overview`）
  3. 商品管理（`/products`）
  4. 订单管理（`/orders`）
  5. 经营助手（`/assistant`）
  6. 知识库管理（`/knowledge`）
  - 平台管理员入口（`/admin`）保持既有认证与路由隔离行为兼容。

## 2. 技术栈与新旧业务兼容性审查

- **前端技术栈**：Vue 3 + TypeScript + Vite 7 + Element Plus（未引入或升级任何第三方依赖）。
- **静态差异审查（`7692affb529238e6002e3465c8d82d6f2f565eda` → `482a59a427a4a38308118f37afac40eb5575bce8`，共 27 文件，+563 / -473）**：
  - `frontend/package.json`、`frontend/package-lock.json`、`frontend/vite.config.ts`：**0 改动**。
  - `frontend/src/api/*`、`frontend/src/types/*`、`frontend/src/router/index.ts`：**0 改动**，API 路径、同源 `/api` 前缀、请求参数、DTO 字段、Bearer 认证及双角色路由守卫完全一致。
  - `frontend/src/stores/auth.ts` 仅新增纯前端派生计算属性 `isDemo`（依据既有 `username` 与 `merchant_code`），对正式商家与系统管理员恒为 `false`。
  - `frontend/src/composables/useAssistant.ts` 仅增加 `auth.isDemo && status === 429` 提示文案；`KnowledgeView.vue` 仅对 Demo 隐藏写按钮；`LoginView.vue` 通过构建期环境变量 `VITE_DEMO_ENABLED` 控制 Demo 入口展示。
- **兼容性结论**：新版前端可完全独立运行于现网 Java Backend（`137b09e`）与 Python Agent（`5a6d480`）之上，无需升级任何后端组件。

## 3. PR 合并、代码审查与自动化测试证据

| PR / 阶段 | 分支与关键提交 | 合并提交 | 验证与 CI 证据 |
| --- | --- | --- | --- |
| PR `#4`（黑白极简 UI 重构） | `codex/frontend-minimal-redesign`（`a55b21b`、`9559801`） | `4759afd78c7fb5267dd4a60a40bb063d93c51565` | 前端单测 12/12、构建通过、Playwright E2E 107/107；PR CI `#14`（`50305146385`）与 `main` Offline CI `#15`（`50305770919`）全绿 |
| PR `#5`（Demo 入口构建开关） | `codex/frontend-demo-entry-gate`（`531edf1739b4a345b4b9d6f28bb57d209152cac8`） | `482a59a427a4a38308118f37afac40eb5575bce8` | 仅修改 4 文件（+61 / -2）；本地复测单测 12/12、生产构建 PASS、Playwright E2E **111/111**（含 4 项 `demo-entry.spec.ts` 真实生产构建开关用例）；PR CI `#16`（`50308911894`）PASS |
| `main` 完整 Offline CI `#17` | 检出 `482a59a427a4a38308118f37afac40eb5575bce8` | Run `50313824061` | `Offline (exit 0)`（244.73s）：Python **5,142 passed, 6 known, 2 observed**、PythonTCP **15 passed**、Java **2,513 passed**、前端单测 **12 passed**、前端生产构建 **PASS**；6 项 `KNOWN` 与 2 项 `OBSERVE` 原样保留 |

- **阶段 A 最终代码审查结论**：0 项 P0/P1/P2 缺陷；记录 2 项经负责人接受的低优先级 P3 备注：
  1. `frontend/tests/demo-entry.spec.ts` 使用了 Vite 7 标注 `@deprecated` 的 `envFile: false`（经核查当前 Vite `7.3.8` 内等价映射为 `envDir = false` 并完全生效）。
  2. 默认生产产物 `LoginView` 的不可达 `unref(showDemoEntry)` 分支中保留静态中文提示文案，但 `showDemoEntry` 已折叠为常量 `!1`（`false`）、`demoCredentials` 为 `null`，不含任何凭据且永不渲染。

## 4. 生产环境核查与正式制品构建

### 4.1 发布前 OCI Osaka 现场核查

- **主机环境**：OCI Osaka ARM64（`aarch64`，`Ubuntu 24.04.5 LTS`），根分区剩余空间 `176G`（使用率 9%）。
- **原生六服务**：`shoppilot-frontend.service`（`CanReload=no`，`/etc/nginx/shoppilot-native.conf`）、`shoppilot-backend.service`（`127.0.0.1:8080`）、`shoppilot-agent.service`（`127.0.0.1:8000`）、`shoppilot-qdrant.service`、`mysql.service`、`redis-server.service` 全部 `active`；另有独立 `nginx.service` 与 TaskForge AI 容器运行，历史 Docker 资产保留未启动。
- **访问链路**：`Cloudflare (cf-cache-status: DYNAMIC) → VMISS Tokyo Nginx (10.66.0.1) → WireGuard (wg0, 10.66.0.2:80) → OCI Osaka shoppilot-frontend.service → Java / Python`。

### 4.2 正式生产构建与安全校验

- **构建基线**：本地 `main` 干净工作区，`482a59a427a4a38308118f37afac40eb5575bce8`，`frontend/` 仅含 `.env.example`（无 `.env` / `.env.local` 干扰）。
- **构建环境与命令**：Node `v24.15.0`、npm `11.12.1`；执行 `npm ci`（严格按 `package-lock.json` 安装 109 个包，退出码 0）→ `npm run test:unit`（12/12，退出码 0）→ 显式设置 `NODE_ENV=production` 与 `VITE_DEMO_ENABLED=false` 执行 `npm run build`（`vue-tsc --noEmit && vite build`，耗时 4.82s，退出码 0）。
- **产物概况与关键 SHA-256**：
  - 文件数量与体积：**28 个文件**（`index.html` + `assets/` 下 27 个文件），共 `1,003,235` 字节（约 1.1M）。
  - 新版入口资源：`/assets/index-F03xwoGd.js`、`/assets/index-BBYQqP1L.css`、`/assets/report-preview-UTlIcemn.png`。
  - `dist/index.html` SHA-256：`3dddbf92c2ec947a3c29ba7727aaafd2cc77dbea3d3e54f57017d6d7ab9af1aa`。
  - `frontend-dist-482a59a.tar.gz` SHA-256：`0b2ee572ef497e08c500f51453d961e05437e2e9a938d15ca27dcd025b34f71c`（397,553 字节，本地与 OCI 远端一致）。
  - 全量 28 文件有序清单（`LC_ALL=C`）SHA-256：`f94805b561559d16edc983b598ec96b05622efe8c12effc01a0c629b5ccd9146`（本地与 OCI 远端一致）。
- **安全扫描与独立静态预览**：
  - `merchant-demo`、`demo-only`、`mockAuth`、`SHOPPILOT_API_TARGET`、`VITE_DEMO_ENABLED` 及常见密钥/Token 特征均为 **0 命中**（仅第三方 `markdown-it`/`linkify-it` 协议正则含 `localhost` 字样，非业务接口）；API 统一使用相对同源路径 `/api`。
  - `LoginView-CpAK_JDY.js` 中 `showDemoEntry = !1`、`demoCredentials = null`。
  - 独立纯静态预览（禁用 proxy/mock）在桌面 `1440×900` 与移动 `390×844` 验证：零控制台错误、零 4xx/5xx、零业务 API 请求、零横向溢出，Demo 入口在默认及输入 `demo` 后均为 0。

## 5. 备份、独立候选目录与原子切换

| 资产 / 步骤 | 路径与校验证据 |
| --- | --- |
| 原生产前端完整备份 | `/var/backups/shoppilot-release-gate/frontend-7692aff-pre-482a59a-20261218T143701Z`（`root:root 700`，非公网目录）；含原 `dist/`（30/30 文件 `sha256sum -c` 通过）、`frontend-dist-7692aff.tar.gz`（476,678 字节，SHA-256 `3fe325de3ef59eced2cd971df54cb5f784bb748330170fdfe54ba9938b9230a2`）、`dist.sha256`、`shoppilot-native.conf.snapshot` 与 `metadata.txt`；原 `index.html` SHA-256 `e65467dab9e8812502dc76c0dd9e696f6d0501758d49d20b28d5be43a72701b7` |
| 独立非生效候选目录 | `/opt/shoppilot-fe-482a59a/`（`ubuntu:ubuntu 755`，不被 Nginx 引用）；28/28 解压文件校验与本地完全一致 |
| 静态资源增量合入 | 向 `/opt/shoppilot-v11-7692aff/repo/frontend/dist/assets/` 新增合入 26 个新哈希文件（`ubuntu:ubuntu 664`）；1 个同名文件 `SystemAdminView-DNZYY89p.css`（SHA-256 `919b44b0ef495430dbfcb1e4bca91434a623e228022bd7d171c5808a23cb22e4`）内容完全一致跳过（0 冲突）；保留全部 29 个旧版资源避免 7 天缓存期 404；27/27 新资源源站 HTTP `200` 校验通过，30/30 旧文件完好 |
| 原子替换 `index.html` | 于 `2026-12-18 22:45:29 Asia/Shanghai`（`14:45:29Z`）在同文件系统写入 `.index.html.new-482a59a`（`ubuntu:ubuntu 664`）并复验 SHA-256 后执行 `mv -f` 原子覆盖 `index.html`；**未修改 Nginx 配置，未执行 Nginx Reload/Restart，未重启任何生产服务** |

## 6. 公网、双角色、移动端及不变性验收

### 6.1 公网 HTTPS 与 Demo 关闭验收

- 源站 `http://127.0.0.1:18080/` 响应体 SHA-256 精确匹配新版 `index.html`（`3dddbf92...ab9af1aa`），`/healthz` = `200 ok`。
- 公网 `https://shop.wgqiang.com/` = `200`（`cf-cache-status: DYNAMIC`，已引用 `index-F03xwoGd.js` 与 `index-BBYQqP1L.css`），`/healthz` = `200 ok`，**27/27** 新版静态资源与旧版 `index-8bJly-rF.js` / `index-Dsfoxcnk.css` 均返回 `200`，匿名访问 `/api/v1/conversations` 返回 `401`。
- 公网登录页（桌面 `1440×900`、移动 `390×844` 及双角色退出后）实测：`体验演示账号`、`.demo-entry`、`.demo-note` 均为 `0`，手动输入 `demo` 亦不触发共享提示；生产 MySQL `demo_reservation` 表、`demo` 用户、`SHOPPILOT_DEMO` 商家均为 `0`。

### 6.2 正式账号与移动端只读验收

均由负责人在内置浏览器亲自完成登录并正式退出，全程零控制台错误、零 HTTP 4xx/5xx、零写操作：

- **正式商家账号（`qiang` / `强A的店铺 · qiang-shop`）**：
  - 桌面端（`1440×900`）：经营概览（含刷新保持登录态）、商品管理（12 条 + 详情抽屉）、订单管理（35 条 + 详情抽屉）、经营助手（加载 5 条历史会话，查看历史回复、RAG 来源快照 `c0164f11...md` 与 V16 执行详情 Execution `#25`，未发新问题）、知识库管理（1 条 `READY` 文档 + 只读详情，未上传/重索引）、访问 `/admin` 自动回跳 `/overview`，最后正常退出。
  - 移动端（`390×844`）：5 模块底部导航可用、全页零横向溢出、商品/订单详情抽屉正常；经营助手打开历史会话后，输入框与发送按钮距底部导航保留 `51.8px` 间距无遮挡，临时输入文本确认发送按钮可用后立即清空未发送。
- **系统管理员账号（`shop-root`）**：
  - `/admin` 正常展示 `SYSTEM_ADMIN 已认证` 与 `NULL（无商户归属）`，刷新保持认证；依次访问 `/overview`、`/products`、`/orders`、`/assistant`、`/knowledge` 全部自动回跳 `/admin`，最后正常退出。
- **本地截图与日志保存说明**：本轮验收产生的 9 张脱敏生产浏览器截图（桌面登录/概览/商品/订单/助手/知识库/管理员及移动概览/助手）及辅助校验脚本保存在执行发布的本地代理会话目录中，未提交入 Git 仓库，脱离原开发机环境不可直接访问；仓库内以本报告、Git 提交、GitHub Actions Run `#17` 与 OCI 远端备份校验清单为长期证据。

### 6.3 后端不变性与 TaskForge AI 回归

- **零重启验证**：切换前后 `shoppilot-frontend.service`（PID `460841`）、`shoppilot-backend.service`（PID `460618`）、`shoppilot-agent.service`（PID `2575659`）、`shoppilot-qdrant.service`（PID `1722788`）、`mysql.service`（PID `460556`）、`redis-server.service`（PID `1722678`）与 `nginx.service`（PID `2417445`）的 `MainPID` 与 `ActiveEnterTimestamp` 完全一致。
- **制品与数据不变性**：Java JAR SHA-256（`eea810ca...1716a368b0`）、Python 目录（`/opt/shoppilot-v11-5a6d480/repo/agent-python`）、Nginx 配置（`161a492b...81f79989e5b1`）、两份生产 `.env` 文件哈希、MySQL（15 表、无 V005、RUNNING/PENDING/PROCESSING 均为 0）、Redis 配置与 Qdrant（`/readyz` 200）均未发生非预期变更；独立后端分支 `fix/phase12-demo-execution-terminality`（`70cd891`）与 `v1.1.0` 标签（`cd6f2fb`）保持不变。
- **TaskForge AI 回归**：公网 `https://task.wgqiang.com/` 返回 `HTTP 200`（`cf-cache-status: DYNAMIC`），OCI 上 5 个 TaskForge 容器均保持 `Up 4-5 days (healthy)`，本机及 WireGuard 边缘端口均返回 `200`，未受本次发布影响。

## 7. 回滚方案（已验证就绪）

因旧版 29 个 `/assets/*` 仍保留在现网目录且旧 `index.html` 已完整备份，如后续发现需回退的前端回归问题，可直接执行秒级原子回退（无需改 Nginx 或重启服务）：

```bash
set -euo pipefail
BDIR="/var/backups/shoppilot-release-gate/frontend-7692aff-pre-482a59a-20261218T143701Z"
LIVE="/opt/shoppilot-v11-7692aff/repo/frontend/dist"
sudo -n install -o ubuntu -g ubuntu -m 664 "$BDIR/dist/index.html" "$LIVE/.index.html.rollback-7692aff"
test "$(sha256sum "$LIVE/.index.html.rollback-7692aff" | awk '{print $1}')" \
  = "e65467dab9e8812502dc76c0dd9e696f6d0501758d49d20b28d5be43a72701b7"
mv -f "$LIVE/.index.html.rollback-7692aff" "$LIVE/index.html"
curl -fsS http://127.0.0.1:18080/ | grep -q 'index-8bJly-rF.js'
```

## 8. 已知限制与后续维护事项

1. **目录名与运行版本差异**：为遵循不修改 Nginx 配置与零停机原则，现网静态根目录路径名仍为 `/opt/shoppilot-v11-7692aff/repo/frontend/dist`，而其中实际运行的入口与新版资源对应 `482a59a`；后续运维须以 `index.html` SHA-256 及 [当前交接](CURRENT_PROJECT_HANDOFF.md) 为准。
2. **旧版静态资源保留期**：旧版 29 个 `/assets/*`（约 1.2M）有意保留以覆盖 Nginx `expires 7d` 缓存窗口，超过 7 天后可按需评估清理。
3. **前端工作线关闭**：黑白极简 UI 重构已正式闭环（`FRONTEND_REDESIGN = CLOSED`），后续不再主动开展视觉重构、组件库迁移或新增页面，仅在发现实际缺陷或获负责人明确授权时重新开启；阶段 A 的两项 P3 备注可留待常规维护窗口处理。
4. **Demo 入口保持关闭**：Demo 账号开启依赖后续 Phase 12 Lite 后端执行终态修复、费用硬上界、真实索引与生产部署验收全部通过，届时再单独授权重新构建并开启 `VITE_DEMO_ENABLED=true`。
