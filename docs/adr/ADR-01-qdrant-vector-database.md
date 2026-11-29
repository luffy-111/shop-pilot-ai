# ADR-01 Phase 10 向量数据库选型

| 项目 | 决策 |
|---|---|
| 日期 | 2026-11-29 |
| 状态 | 负责人已批准 Qdrant 选型。版本候选、部署与实施待 Batch 01 批准 |
| 替代 | 2026-11-06 冻结的 Milvus 2.6.9 |
| 范围 | ShopPilot AI Phase 10 知识检索 |

## 背景

原方案将 Milvus 2.6.9 定为唯一向量库。开发者当时报告 Ubuntu 虚拟机以 Docker 运行 `milvus-standalone`。原设计按 Embedding 配置共享 collection，在 ANN 前强制按商家过滤，Java 再复核来源文档。原决策保留于[架构版本记录](../ARCHITECTURE.md#122-本次技术基线修订记录)和 [API 历史核验](../API.md#16-本次-milvus-技术同步检查)。当时的资源部署背景和能力依据见 [Milvus 2.6.9 Standalone 样例](https://github.com/milvus-io/milvus/blob/v2.6.9/deployments/docker/standalone/docker-compose.yml)与[嵌入式 Standalone 脚本](https://github.com/milvus-io/milvus/blob/v2.6.9/scripts/standalone_embed.sh)。

开发电脑有 16 GB 物理内存，Linux VM 分配 4 GB，需和其他项目共享资源。负责人判断 Milvus Standalone 运行开销不适合该环境。Phase 10 尚未接入向量 SDK 或实现 RAG，现阶段变更避免后续重做接入。Qdrant 单节点可使用一个容器和独立本地持久卷，支持应用所需的 Payload 过滤、稠密/稀疏向量与混合查询。资源优势是基于部署结构的判断，容量仍需在目标 VM 测量。 [Qdrant 单节点安装](https://qdrant.tech/documentation/operations/installation/) [Qdrant 容量规划](https://qdrant.tech/documentation/cloud/capacity-sizing/)

## 决策

- 使用 Qdrant 作为 ShopPilot AI 唯一向量后端。Java 继续持有 MySQL、Redis、身份、文档状态与来源授权。Python 管理索引、向量与检索。前端只访问 Java。
- 同一有效索引配置版本共用 collection。所有检索、回查和清理强制携带可信商家范围，索引和存储布局只用来优化。P05 核验文档范围和状态、Python 核验对应片段。向量与知识正文不得授予工具权限。详见 [RAG 架构](../ARCHITECTURE.md#71-qdrant-存储检索与租户隔离)。
- 保留 V001–V003、已有 503 错误契约和 Phase 09 实现。依赖、Compose、环境变量及尚未实现的知识接口只在后续批准批次接入。现有 Milvus 数据及容器保持原状。若以后确认存在需保留的 ShopPilot 文档，按权威原文件重新构建 Qdrant 索引并单独核验切换。

## 版本建议

| 组件 | 建议固定版本 | 核验结果 |
|---|---|---|
| Qdrant Server | `qdrant/qdrant:v1.20.2` | 官方 GitHub 稳定发布和 Docker Hub 同名镜像已核对，镜像列表包含 Linux amd64 和 arm64。实施时记录目标架构及摘要。 [正式发布](https://github.com/qdrant/qdrant/releases/tag/v1.20.2) [官方镜像标签](https://hub.docker.com/r/qdrant/qdrant/tags) |
| Python Client | `qdrant-client==1.20.0` | 官方稳定发布、PyPI 包元数据要求 Python ≥3.10，包含 3.11。Server/Client 同为 1.20，符合客户端源码检验的相同主版本、次版本差不超过 1。 [正式发布](https://github.com/qdrant/qdrant-client/releases/tag/v1.20.0) [PyPI](https://pypi.org/project/qdrant-client/1.20.0/) [版本校验源码](https://github.com/qdrant/qdrant-client/blob/v1.20.0/qdrant_client/common/version_check.py) |

首版用异步官方 Client 的 REST 接口和现有 Python 3.11 环境。未来解析依赖时核对 SDK 引入的 HTTPX、Pydantic、NumPy、gRPC 等依赖与现有锁文件，单独验证 Phase 09 依赖回归。无需 Java 向量 SDK、LangChain 向量适配包、FastEmbed 或 GPU 变体。版本、依赖解算及协议为分开的核验项。当前已经完成发行资料和兼容规则核验，安装、真实握手、ACK 可见性和容量均列入后续验收。 [SDK 依赖声明](https://github.com/qdrant/qdrant-client/blob/v1.20.0/pyproject.toml)

## 部署建议

1. 使用 ShopPilot 独立的单节点 Compose 服务和 Linux 本地持久卷，挂载到 `/qdrant/storage`。记录镜像摘要、部署配置、集合版本及备份位置。准备可验证的独立恢复目标，或从原文件重建。
2. Windows 本地 Python 通过 SSH 转发访问 VM 回环绑定的 REST `6333`。同 VM 容器化时使用独立私网与服务名，取消宿主机端口发布。首版不开放 `6334` 或集群端口，不接入公网。服务端配置 API Key，密钥由运行环境提供。跨主机流量走加密 SSH 隧道或受信 TLS，外部可达的接口必须具备认证和加密。日常服务身份限定到批准的 collection 和必要操作，初始化权限单独保管。 [部署安全](https://qdrant.tech/documentation/security/)
3. 4 GB 共享 VM 从少量合成语料、一次一批写入、低并发开始。建议以 1 vCPU 和约 1 GiB 内存上限作为压测起点，设置前先确认 VM 当前余量。记录冷启动、构建索引、并发检索和重启时的容器内存峰值、磁盘峰值、P95、OOM 和对其他服务的影响。若容量不足，优先减少语料或写入并发，再评估磁盘向量与负载调整。镜像体积和空闲内存读数不能推导可用容量。 [容量规划](https://qdrant.tech/documentation/cloud/capacity-sizing/) [批量写入](https://qdrant.tech/documentation/manage-data/bulk-upload/)
4. 连接及权限、collection 向量与 Payload Index、过滤后实际读写、持久卷重启和恢复分别验收。服务不可用或配置不符时拒绝知识检索并保持经营工具路径独立可用。给 Python 客户端设置有界超时与所有权，应用关停时关闭其连接。

## 代价与后续审批

Qdrant 依然占用 VM 的内存、CPU、磁盘及 I/O。共享 collection 的租户过滤由应用强制施加，跨租户 IDF/BM25 统计不进入首版算法。平台的 P05 草案还缺少权威索引尝试号及配置标识，必须在 RAG 接入前批准最小补充契约。旧字段名暂由持久化及兼容协议保留，清理旧名若有必要须单独批准。后续步骤、验收和边界见 [Phase 10 开发计划](../PHASE10_RAG_PLAN.md)。
