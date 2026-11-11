# Python Agent 服务

当前 V15-B1 第一阶段只实现内部认证配置及 P01 Client；生产路由仍只有 `/health`。没有 J01、Mock Agent、SSE、防重注册表或模型调用。

## 配置与启动边界

通过环境变量提供以下配置，不加载或保存真实凭据到仓库：

| 名称 | 用途 |
|---|---|
| PYTHON_TO_JAVA_SERVICE_KEY | Python 调用 Java P01 的服务凭据 |
| JAVA_TO_PYTHON_SERVICE_KEY | 验证未来 Java 调用 Python 的服务身份 |
| JAVA_INTERNAL_BASE_URL | Java 内部服务源地址，只含 HTTP/HTTPS 协议、主机及可选端口 |

两个密钥必须独立且非空，缺失、空白或相同时 FastAPI lifespan 启动失败。没有默认密钥或降级模式，不输出密钥和原始 Grant。Java 地址不接受用户信息、查询、片段或业务路径；客户端固定调用 `POST /internal/v1/agent/context`。

Python 3.11；HTTPX 0.28.1 已从开发依赖移入运行时依赖，其他依赖版本保持锁文件既有版本。本阶段不引入新的第三方库。

## P01 使用规则

应用 lifespan 创建共享 HTTPX AsyncClient 和 `app.state.p01_client`，关闭时释放客户端。禁用传输重试、自动重定向及环境代理继承；启动和健康检查不会向 Java 发请求。

内部调用通过 `P01Client.fetch_context(P01Request(...), grant=..., request_id=...)`，只接受 CHAT、execution_id、conversation_id，原样传递执行 requestId 与原始 Grant。身份和 question 只来自 Java 的已验证响应，不接收 Python 自报的商家或用户身份作为授权输入。

响应严格验证标准信封、13 字段白名单、ID、UTC 毫秒时间、授权范围及执行绑定；未确认策略必须显式为 null。

- `P01Rejected`：收到合法明确错误信封，保留 HTTP 状态、code 和错误追踪 ID，包括 AUTH_STATE_UNAVAILABLE。
- `P01Uncertain`：网络结果不确定。
- `P01ProtocolError`：响应无法验证，属于未取得可信结果。

三种失败都不会自动重试。客户端不自行释放防重标记；状态机留待后续阶段实现。不得打印请求头、响应正文或凭据。

## 普通测试

在本目录使用项目 `.venv` 执行：

```powershell
.\.venv\Scripts\python.exe -m pytest -q
```

测试显式设置不同的假密钥，使用 TestClient 生命周期及 HTTPX MockTransport，不连接真实 Java、MySQL、Redis或模型。Mock 测试不代表跨服务真实集成验收通过。
