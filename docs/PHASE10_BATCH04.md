# Phase 10 Batch 04 混合检索与重排

开工基线为 `main` 的 `e49c2f73a03c2cf3b3252e08de9944b8ace781e9`，文件树 `8382d51f5a568c924824d3d151a98deec05c089e`。收尾开工时，离线交付的 14 个文件 SHA-256 均与上一轮匹配。Batch 04 改动覆盖 Python 知识入库、检索、配置及跨服务验收夹具。

## 混合索引与稀疏编码

- 稠密向量延续 `text-embedding-v4`、1024 维、Cosine、每批最多 8 条。共享 Collection 使用同一个确定性 Point 保存命名 `dense`、`sparse` 向量和带来源证明的 Payload。Point ID 继续绑定商家、文档、版本、尝试号、配置标识和片段序号。
- 冻结配置为 `shoppilot_knowledge_hybrid_v1`、`knowledge-hybrid-v1`、`zh-lexical-v1`。验收使用随机后缀的临时 Collection 和相同配置标识。创建、启动和读取各阶段核对 Collection 元数据与向量结构。文档编码为空时入库失败。查询没有词项时仅使用稠密预取，编码失败时结束本次检索。
- J02 在返回 READY 之前回查本次尝试的预期 Point ID 集合，检查两个命名向量的有效性并维持稠密检索可见性检查。编码失败后按现有机制清理已确认写入的同一尝试。写入无法确认时维持既有重索引门禁。Java 继续通过现有 J02 应答和条件更新管理 READY。

### `zh-lexical-v1` 词项契约

- 只在编码时应用 Unicode 14.0.0 的 NFKC、大小写折叠和十进制数字转换。Unicode 连接符类别及数学减号统一为 `-`。保留前导零，`SKU-007` 与 `SKU-07` 各有自己的词项。原文及 HMAC 来源不变。Unicode 版本不匹配时拒绝启用。
- 固定词表由代码构造，无业务语料参与。汉字字符表由 U+3400–U+4DBF、U+4E00–U+9FFF 依序组成。长度为 1 的连续汉字串使用字符序号，较长汉字串生成相邻二元组，ID 为 `N + 左字符序号 × N + 右字符序号`，其中 `N` 为字符表大小。
- ASCII 字母数字序列和内部单连接符组合成完整词项，长度最多 64。用词项 SHA-256 前四字节的大端整数并设置最高位进入固定 31 位桶词表。ASCII 桶可能碰撞。其他字符用作边界，表外字符和超长 ASCII 词项不产生权重。查询与文档使用同一实现，进程随机哈希不参与持久坐标，也无跨商家 IDF 或 BM25 统计。
- 输入最多 800 个 Unicode 码点，拒绝未配对代理字符。汉字项权重为 `min(TF, 4)`，ASCII 桶为 `2 × min(TF, 4)`。保留权重最高的 256 项，以较小 ID 打破同权，提交按 ID 排序的唯一 uint32 坐标和有限正数权重。跨进程、不同 `PYTHONHASHSEED` 的输出一致。将来变更规范化、坐标、词表或权重须使用新稀疏版本及新索引配置重建。无新增运行时依赖。

## 混合召回与 RRF

适配器使用 Qdrant Server 1.20.2 的原生 `query_points` 和 `RrfQuery`。稠密、稀疏预取及融合层均携带 P01 可信 `merchant_id` 与 `index_config_id` 等值过滤。每路最多 `min(20, 2 × Top-K, Qdrant 配置上限)` 条，取完整有界融合并集，最多 40 条。冻结等权 `k=60`，分数按各分支中的零基名次累加 `1 / (60 + rank)`。真实 Qdrant 对隔离租户中共同首位命中的 Point 返回 `2/60`，对只有稠密预取的首位返回 `1/60`。Python 按融合分数降序、同分按片段 UUID 升序，去重后进入 P05。[Qdrant Query API](https://api.qdrant.tech/api-reference/search/query-points/) · [Qdrant v1.20.2 RRF 实现](https://github.com/qdrant/qdrant/blob/v1.20.2/lib/segment/src/common/reciprocal_rank_fusion.rs)

## 权威核验、重排和并发撤权

1. 召回仅请求标识及结构字段。Java P05 核验 CHAT Grant、商家、文档状态、当前尝试和配置，Python 核对响应身份及分区完整性。
2. 获准后按可信范围回查正文、定位和来源证明。基于 HMAC、确定性 Point ID 和 Java 权威文件名校验，复核 P05 后才允许候选送入显式启用的重排器。仅传查询和获准的片段正文。正文仍是不可信数据。
3. 重排响应必须完整对应输入索引，评分为有限的 `[0, 1]` 数值。忽略 Provider 回传的正文，使用受控回查正文。同分使用片段 UUID 排序，最终截断到 Top-K。超时、缺项、重复、越界或依赖故障使本次重排失败。
4. 重排完成后，先复核 P05 再对仍获准的片段重新核验来源。对比正文、页码、标题和身份。最终返回前再次执行 P05。状态、配置、尝试、授权或来源变化时不返回失效片段。证据仅反映最终核验时点。公开引用及其 Finish 事务核验仍属 Batch 05。

双向量、跨租户候选、配置错误、旧尝试、重排期间撤权和来源篡改均有离线负例。密钥、授权票据、存储路径和模型回传正文不进入重排结果。

## 重排模型与资源边界

冻结千问 AI 平台 `qwen3-rerank`，OpenAI 兼容入口为 `POST https://maas.qianwenaiapi.com/compatible-api/v1/reranks`。官方接口页列出最多 500 个候选、单条查询或文档最多 4000 Token、加权请求最多 120000 Token。模型目录另列 30000 最大输入及输入 ¥0.50／百万 Token。项目按较紧的边界设置更小的入参预算，`top_n` 与请求候选数相等。生产正文出站须单独批准。[千问 OpenAI 兼容重排](https://platform.qianwenai.com/docs/api-reference/rerank/openai-rerank) · [模型目录和原价](https://platform.qianwenai.com/docs/models/qwen3-rerank)

- 每次最多 16 个候选，每条文本及查询最多 3200 UTF-8 字节。加权文本负载最多 24000 字节，序列化请求最多 32 KiB，响应最多 64 KiB。检索全程最多 15 秒且受 CHAT 期限限制，单次重排及单次 P05 最多 5 秒。启用重排后最多 4 次 P05，时间预算不随阶段重置。
- FastAPI 知识服务生命周期拥有独立重排 HTTP 客户端。禁止重试及转址，取消继续传播，测试覆盖响应流和客户端关闭。`KNOWLEDGE_HYBRID_ENABLED` 与 `KNOWLEDGE_RERANK_ENABLED` 均默认为 `false`，互相独立。启用混合使用 `QDRANT_SPARSE_PROFILE_ID=zh-lexical-v1`。启用重排需安全注入独立的 `KNOWLEDGE_RERANK_API_KEY`。配置不齐时启动拒绝。默认 CHAT Grant、稠密检索和已冻结公开协议维持原行为。
- 真实冒烟只发出一次请求，HTTP 200，返回 `qwen3-rerank`、四条有限合法的评分和完整原始索引，预期候选索引 2 排第一，得分 0.985891。耗时 546.44 ms，加权文本 429 字节，供应商报告 183 Token，目录价折算 ¥0.0000915，实际扣款未取得。客户端已关闭。本轮真实 Embedding 和聊天请求均为零。

## 旧索引及真实联调

符合 Batch 03 权威证据要求的旧 Dense-only 索引继续在原模式使用。混合检索拒绝不匹配的 Collection 元数据和缺任一向量的 Point。启用前须从获准原件重新入库，验证新 Point、来源证明、当前索引尝试和 Java READY 绑定后切换 Java/Python 配置。定义切换与失败恢复的窗口，保留旧 Collection 及原件并仅在具备有效权威元数据时受控回滚。本轮无自动重建、迁移或线上配置切换。

隔离联调复用 Batch 03 Java/Python 夹具。真实 Spring Boot、FastAPI、MySQL 8.0.46 专用库 `shop_pilot_auth_test`（UTC）、Redis DB 15、Qdrant 1.20.2 及独立共享目录，通过 INDEX Grant、J02、READY、CHAT Grant、P05、HMAC 回查和最终复核。Embedding 和重排 HTTP 使用替身。两个租户的相同文档 ID、片段序号和 SKU 生成不同的 Point。两路和融合过滤均限定租户及配置。真实删除稀疏向量的故障注入使文档进入 FAILED，并维持未知写入的禁止重索引门禁。验证旧尝试、伪造 ID、缺 HMAC、非法评分、超时和取消。重排期间用管道同步触发文档撤权和来源篡改，最终无失权片段返回。

### 小规模质量对比

固定七条合成中文查询，包含业务术语、全角 SKU、商品编号、自然提问、同义词、长尾词和无相关文档问题。六条有相关文档的样本用于 Recall@3、MRR@3 和 Top-1，七条用于采样延迟。全部候选经过真实 P05 和来源核验。表内检索和重排用量均来自确定性 HTTP 替身流程，P95 为小样本描述性统计。

| 模式 | Recall@3 | MRR@3 | Top-1 | 有效来源／返回 | P95 毫秒 | 无相关样本返回数 |
|---|---:|---:|---:|---:|---:|---:|
| Dense-only | 100% | 0.889 | 83.3% | 21/21 | 331.91 | 3 |
| Sparse-only | 83.3% | 0.833 | 83.3% | 6/6 | 78.68 | 0 |
| Dense + Sparse RRF | 100% | 1.000 | 100% | 21/21 | 328.91 | 3 |
| Hybrid + Reranker 替身 | 100% | 0.917 | 83.3% | 21/21 | 570.51 | 3 |

Sparse-only 对同义词样本无召回。三个包含稠密分支的模式对无相关样本仍返回可核验来源，来源有效性不证明相关性。重排替身对全角 SKU 退到第二位。真实语义质量、拒答阈值及生产容量仍待评测。Qdrant 清理后 `/metrics` 采样 `cpu_cores_used=0.000256`，`memory_resident_bytes=22667264`，约 21.62 MiB。负载峰值未采集。

## 本轮验收

| 本轮检查 | 结果 | 退出码 |
|---|---|---:|
| Python 定向回归，含 6 项词法编码测试 | 174 通过 | 0 |
| Java/Python 真实隔离基础设施 Failsafe | 1 通过 | 0 |
| 变更文件 Ruff、7 个模块严格 mypy、Git Diff | 通过 | 0 |
| `qwen3-rerank` 真实冒烟 | 1 次，HTTP 200 | 0 |

通过的 JUnit 均为 0 失败、0 错误、0 跳过。上一轮 Python 4596、Java 2261 普通全量及 uv 锁文件检查为历史证据。全仓 Ruff 的两项 `tests/test_j01.py:9` 既有 F401 保留。命令、日志、JUnit、逐样本质量结果、真实模型用量、清理和文件指纹保存在本机临时目录 `shoppilot-b04-closeout-c42c8ee1`。

MySQL 11 张表前后均无数据，V003 两组复合唯一键的四个索引列存在，专用库无残留连接。Redis DB 15 前后均 0 键。验收临时 Collection 和共享目录已删除，Python 进程退出码 0，Registry 活动槽位、任务及未确认资源均为 0，Java HTTP 与数据库连接池已关闭。两份 DPAPI 临时凭据已删除。

| 阶段 | 判定 |
|---|---|
| Batch 04 IMPLEMENTATION | PASS |
| Batch 04 OFFLINE | PASS |
| Batch 04 REAL ISOLATED INTEGRATION | PASS |
| Batch 04 REAL RERANKING | PASS |
| Batch 05 | READY，等待负责人启动 |
