# Phase 10 Batch 01 Qdrant 基础设施

ADR 基线为 `f92b75bab39c27430b474cfe11d4b1d741c8e9a6`。离线测试采用的 ADR 工作树与此提交一致。本批交付独立 Python 异步客户端、隔离存储适配器、固定 SDK 和独立 Compose。

**OFFLINE PASS · REAL QDRANT INTEGRATION PASS（CLOSED）**。真实服务的鉴权、存储、租户隔离、重启读回、清理及部署核对通过。历史负载峰值保留 `NOT_COLLECTED`。

## 离线验收

**OFFLINE PASS**。Windows 项目虚拟环境使用 Python 3.11.9。`uv lock --check --offline` 与 `uv pip check` 通过，锁文件仅新增 Qdrant SDK 及其传递依赖，保留已有依赖版本。

| 验证 | 结果 | 退出码 |
|---|---|---|
| Qdrant 专项 | 53 通过，0 失败、错误或跳过。以真实 Python SDK 通过 HTTPX MockTransport 验证 REST Filter、Schema、写入覆盖、文档尝试删除、取消、超时及关闭失败 | 0 |
| Agent、Provider、P01/P02、J01/SSE 生命周期等定向回归 | 3261 通过，0 失败、错误或跳过 | 0 |
| Python 全量 | 4489 通过，0 失败、错误或跳过 | 0 |
| 批次 Ruff、相关模块 strict mypy | 通过 | 0 |
| 全仓 Ruff | `tests/test_j01.py` 有 2 个 F401。已从 ADR 基线复现相同问题，该测试文件保持原样 | 1 |
| Compose v5.8.1 `config --quiet` 和渲染配置核对 | 通过，镜像、回环端口和卷符合冻结配置。未连接 Docker daemon | 0 |
| Git diff 检查 | 通过 | 0 |

## 本轮真实验收结果

验收基线 `d6182f8c443bf83ce083af7eda87dff581eacc59` 与 Batch 01 离线提交 `b45f4b8ec1a697f067936d5794b8452dcfbf1f9e` 的父提交及文件树一致。Windows 使用 Python 3.11.9、`qdrant-client==1.20.0` 和 SSH 隧道连接 Qdrant Server `1.20.2`。重启由负责人手动执行。

| 验收项 | 实测结果 |
|---|---|
| Readiness 与鉴权 | 重启前后 `/readyz` 均返回 200。受保护接口用正确密钥返回 200，缺失或错误密钥返回 401。 |
| Collection、向量与索引 | 真实异步 SDK 创建独立集合，复核命名稠密向量 `dense`（3 维，Cosine）、预留稀疏向量 `sparse`、6 项 Payload Index 和商家索引 `is_tenant=true`。重复初始化通过。错误维度返回 `INDEX_CONFIG_UNAVAILABLE`。 |
| 写入和租户隔离 | 同文档编号、同片段序号、相同向量的两商户拥有不同确定性 Point ID。重复写入 ID 不变，另一商户的向量保持原值。两次验收均通过 Top-K、分页、来源回查、空租户及外部 Filter 拒绝检查。 |
| 重启持久化 | 共 5 个合成 Point。重启前后 Schema、索引、Point ID、向量、Payload 及精确计数逐项一致。两份快照的规范化数据 SHA-256 均为 `77969dc6493b2a0ae1896141f4963c2d3fdc16bb423243308b4c9ccd0aa4ba00`。 |
| 删除与清理 | 删除 A 的指定文档和索引尝试后，B 以及 A 的其他文档版本和其他尝试仍可读。本轮 Point 清理至 0，独立验收集合已删除并复查不存在。异步 REST 客户端已关闭，临时 DPAPI 文件已删除并复查不存在。 |
| 执行结果 | 写入及重启后核验的退出码均为 0。未调用模型、Embedding 或 Reranking。 |

本机临时验收目录 `shoppilot-qdrant-b01-real-9e25394c447748d7961dad504aeccf34` 下留存 `write.log`、`verify.log`、两份快照及 `cleanup.json`。快照仅含本轮合成数据。

### 部署一致性与资源

| 项目 | 仓库配置 | 当前证据 |
|---|---|---|
| 镜像 | `qdrant/qdrant:v1.20.2` | VM `docker inspect` 镜像标签一致，真实 REST 版本为 1.20.2。 |
| 容器与存储 | Compose 管理容器名，专用卷 `shoppilot-qdrant_storage` 挂载 `/qdrant/storage` | 实际容器 `shoppilot-qdrant` 使用本地卷 `shoppilot-qdrant-data`，以读写模式挂载同一目标。名称差异不影响持久化验收。保留现有容器和卷。 |
| 网络及鉴权 | VM 只发布 `127.0.0.1:6333`，要求 API Key | VM 仅有 `6333/tcp → 127.0.0.1:6333`，Windows 走 SSH 隧道。三种鉴权结果已实测。 |
| 重启、日志 | `unless-stopped`，`json-file`，`max-size=10m`，`max-file=3` | VM 实际值一致。负责人手动重启后读回 5 个 Point，快照摘要相同。 |
| VM CPU 和内存 | 核对实际容量 | `nproc` 为 4。内存 5.7 GiB，已用 1.6 GiB，可用 3.9 GiB。Swap 2.0 GiB，已用 0 B。 |
| 采样时 Qdrant 资源 | 小规模验收后记录 | CPU 0.06%，内存 27.55 MiB / 5.741 GiB（0.47%），22 PIDs。网络 I/O 52.1 kB / 34.3 kB，块 I/O 8.19 kB / 12.3 kB。 |
| VM 磁盘 | 核对根分区 | `/dev/sda3` 容量 39 G，已用 16 G，可用 21 G，使用率 44%。这是根分区读数，Qdrant 卷独占空间未单独采集。 |
| 历史负载峰值 | 保留采集状态 | 写入、建索引及检索期间的历史 VM 峰值为 `NOT_COLLECTED`。负责人早先报告的空载读数约 25.98 MiB。 |

Windows 适配器实测初始化约 159.91 ms、合成写入约 16.82 ms、重启后查询及回查检查合计约 63.94 ms。这些值记录的是客户端操作耗时。VM 资源以实际宿主采样为准。历史峰值如未采集，保留 `NOT_COLLECTED`，复用已经通过的真实业务验收证据。

Batch 01 已关闭。负责人已批准 Batch 02 文档归属和索引状态机及离线开发。Embedding 参数暂定，账户额度与真实请求留待后续单独授权。

## 接入与配置

`QdrantSettings.from_env()` 沿用项目环境变量配置约定。配置示例位于 [agent-python/.env.qdrant.example](../agent-python/.env.qdrant.example)，调用方显式注入变量。API Key 由运行环境提供，配置的 repr、适配器异常和测试证据均省略真实凭据。

| 变量 | 含义 |
|---|---|
| `QDRANT_ENABLED` | `false` 为默认。禁用时不创建客户端或发起请求 |
| `QDRANT_URL` | 仅允许 HTTPS 源地址或经回环访问的 HTTP 源地址。禁止 URL 携带凭据、查询串或路径 |
| `QDRANT_API_KEY` | 客户端可选。此仓库的部署要求启用服务端认证 |
| `QDRANT_COLLECTION`、`QDRANT_INDEX_CONFIG_ID` | 服务端确定的 collection 名和配置标识。配置标识同时写入 collection 元数据和 point Payload |
| `QDRANT_DENSE_SIZE` | 必填。示例的 3 只用于合成向量 |
| `QDRANT_TIMEOUT_SECONDS` | REST 请求、操作及关闭超时，默认 5 秒，上限 60 秒 |
| `QDRANT_MAX_BATCH_SIZE`、`QDRANT_MAX_TOP_K` | 默认 64、20，上限 256、50。检索和分页都受上限约束 |

每个宿主的知识模块可持有一个 `open_qdrant_store()` 异步上下文，退出时关闭该 SDK 的 REST 连接。它使用单个 `AsyncQdrantClient`，不启动 SDK 的后台版本探测线程，不走环境代理或自动重定向。`prepare_collection()` 异步核对服务版本及已有 Schema。`provision=True` 仅用于显式初始化，创建缺失集合或兼容集合中的缺失索引。维度、度量、稀疏配置、配置标识或已有索引类型不符时拒绝，不替换已有集合或索引。Batch 01 的适配器不挂入 Phase 09 FastAPI lifespan，默认销售及 Agent HTTP 路由无需 Qdrant。

业务方法接收源于可信服务端授权的 `TenantScope` 或 `DocumentScope`。Batch 01 用合成授权范围验证，Java 权威文档范围由后续批次接入。写入由适配器生成 UUIDv5，包含商家、知识库、文档、文档版本、索引尝试、配置和片段序号。请求正文或模型无法传入裸 point ID 或自定义过滤。每次稠密检索、按片段回查、分页和删除均包含不可省略的 `merchant_id` 与当前配置等值条件，文档级操作再限定知识库、文档版本及索引尝试。读回时复验归属、配置和 ID。仅完成状态的写入才返回成功。依赖失败使用 `MILVUS_UNAVAILABLE`，配置不匹配使用 `INDEX_CONFIG_UNAVAILABLE`。稀疏向量只预留 Schema，正文、Embedding、P05 与知识发布在后续批次接入。

## 手动部署

在 Ubuntu VM 的 ShopPilot 仓库根目录执行。先核对 Docker、磁盘、内存余量和 `6333` 回环端口是否可用。部署前确认 VM 局域网无法直接访问该端口。Docker Engine 28.0.0 之前的版本可能允许同二层网络访问回环发布的端口。输入专用凭据，避免写入历史或配置文件。配置使用独立的 `shoppilot-qdrant_storage` 卷、限量日志与 `unless-stopped` 重启策略。内存硬限制待压测后决定。 [Docker 端口发布说明](https://docs.docker.com/engine/network/port-publishing)

```bash
read -rsp 'ShopPilot Qdrant API key: ' QDRANT_API_KEY; printf '\n'
export QDRANT_API_KEY
docker compose -f deploy/qdrant/compose.yaml config --quiet
docker compose -f deploy/qdrant/compose.yaml up -d qdrant
docker compose -f deploy/qdrant/compose.yaml ps
curl --fail --silent --show-error http://127.0.0.1:6333/readyz
```

Windows PowerShell 在独立窗口保持 SSH 转发。VM 地址和 SSH 账号输入实际值。

```powershell
$qdrantVmTarget = Read-Host 'Ubuntu SSH target (user@host)'
ssh.exe -o ExitOnForwardFailure=yes -N -L 127.0.0.1:6333:127.0.0.1:6333 $qdrantVmTarget
```

另一个 PowerShell 窗口核对 API 可用性及 `version`。不要把真实凭据粘贴到命令或日志。

```powershell
$env:QDRANT_API_KEY = [System.Net.NetworkCredential]::new('', (Read-Host 'Qdrant API key' -AsSecureString)).Password
$qdrantHeaders = @{ 'api-key' = $env:QDRANT_API_KEY }
Invoke-RestMethod 'http://127.0.0.1:6333/readyz'
Invoke-RestMethod 'http://127.0.0.1:6333/' -Headers $qdrantHeaders | Select-Object title,version
```

Linux 停止命令在仍持有配置环境变量的 VM 窗口执行。结束 SSH 转发可在转发窗口按 Ctrl+C。

```bash
docker compose -f deploy/qdrant/compose.yaml stop qdrant
unset QDRANT_API_KEY
```

## 真实 Qdrant 验收

只使用本轮专用 collection、两个合成商家和 3 维合成向量。Windows 从 `agent-python` 执行，保持 API Key 在同一环境中。命令新建一个独立测试集合，清理时只删除这两个合成文档尝试。

```powershell
$env:QDRANT_ENABLED = 'true'
$env:QDRANT_URL = 'http://127.0.0.1:6333'
$env:QDRANT_COLLECTION = 'shoppilot_batch01_smoke_' + [guid]::NewGuid().ToString('N')
$env:QDRANT_INDEX_CONFIG_ID = 'batch01-smoke-v1'
$env:QDRANT_DENSE_SIZE = '3'
$env:QDRANT_SMOKE_STAGE = 'write'
$qdrantSmoke = @'
import asyncio
import os

from app.clients.qdrant_store import ChunkVector, DocumentScope, TenantScope, open_qdrant_store
from app.core.qdrant_settings import QdrantSettings

async def check():
    stage = os.environ["QDRANT_SMOKE_STAGE"]
    a = DocumentScope(TenantScope("101"), "7", "25", 1, 1)
    b = DocumentScope(TenantScope("202"), "7", "25", 1, 1)
    chunk = ChunkVector(0, [1.0, 0.5, 0.2])
    async with open_qdrant_store(QdrantSettings.from_env()) as store:
        assert store is not None
        await store.prepare_collection(provision=stage == "write")
        if stage == "write":
            await store.upsert(a, [chunk])
            await store.upsert(b, [chunk])
        a_hit, = await store.search(a.tenant, chunk.dense, top_k=2)
        b_hit, = await store.search(b.tenant, chunk.dense, top_k=2)
        assert a_hit.ref.scope == a and b_hit.ref.scope == b
        assert a_hit.ref.chunk_id != b_hit.ref.chunk_id
        assert await store.read_chunk(a, b_hit.ref.chunk_id) is None
        assert await store.read_chunk(b, a_hit.ref.chunk_id) is None
        if stage == "verify":
            await store.delete_attempt(a)
            assert not await store.search(a.tenant, chunk.dense, top_k=2)
            assert await store.read_chunk(b, b_hit.ref.chunk_id) is not None
            await store.delete_attempt(b)
            assert not await store.search(b.tenant, chunk.dense, top_k=2)
    print(f"Qdrant Batch 01 {stage}: PASS")

asyncio.run(check())
'@
$qdrantSmoke | & .\.venv\Scripts\python.exe -
```

第一段成功后，在 VM 用 `docker compose -f deploy/qdrant/compose.yaml restart qdrant` 重启本轮专属服务，等待 `/readyz`。回到同一个 PowerShell 窗口验证持久化及清理。

```powershell
$env:QDRANT_SMOKE_STAGE = 'verify'
$qdrantSmoke | & .\.venv\Scripts\python.exe -
Remove-Item Env:QDRANT_API_KEY
Remove-Variable qdrantHeaders
```

记录目标架构、镜像摘要、Schema、索引及冷启动、批量写入、并发检索、重启前后的数据。4 GB VM 先从单批写入和低并发开始，记录 `docker stats --no-stream` 的内存峰值、磁盘占用、P95 请求延迟和 OOM 情况，观察其他项目服务。保留专用卷及历史 Milvus 数据。进入 Batch 02 前，需由负责人确认上述真实验收并批准文档归属、索引状态和实际 Embedding 配置。
