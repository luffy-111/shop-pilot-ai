# Phase 12 Demo 费用安全约束

## 决策与边界

2026-12-23，Lite-04B 仅授权离线验证。沿用 [Lite-03-R1](PHASE12_LITE_COST_BOUND_REPORT.md) 的 Java 预留、P01 与 Worker，不引入第二套账本。普通商家的索引和查询仍使用原有客户端。生产进程没有获准的 Demo 模型传输。

| 环节 | 强制条件 | 证据和失败处理 |
| --- | --- | --- |
| Java Start | 绑定身份、上海自然日、最大并发 2、单次 45 秒、每日 8 问及 500 分 | DemoPolicy 在执行前检查累计预留。按执行写入 demo_reservation，计费未知不扣回、不按成功记录过滤 |
| Chat 派发 | 只允许精确类型 httpx2.MockTransport。最终 HTTP JSON 最多 32768 **字节**，max_tokens=512，thinking 禁用，SDK 重试为零 | Worker 规划、复核、主模型及总结共享预算。HTTP 请求钩子在大小校验后再认领，最多 4 次，禁止单次操作二次出站 |
| Chat 响应 | 各块同一非空 id，每次执行拒绝已使用 id，每块 model 精确为 deepseek-flash | [官方流式合同](https://api-docs.deepseek.com/zh-cn/api/create-chat-completion/) 在终止选择块返回用量，随后要求 [DONE]。不接受额外尾块替代。普通 Provider 仍支持旧快照格式 |
| Chat 用量 | prompt_tokens 和 completion_tokens 必须为非负整数，拒绝布尔值，分别最多 32768 和 512，total_tokens 如存在必须等于两项之和 | 仅在当前流验证，拒绝非零推理。响应限值是事后异常检测。请求字节数与供应商计费 Token 不等价 |
| 检索 | 一次查询，最多 800 个 Unicode 码点，独立 httpx.MockTransport，无凭据、重定向、回退、重试或重排 | [千问 OpenAI 兼容合同](https://platform.qianwenai.com/docs/api-reference/text-embedding/openai-embedding) 的 text-embedding-v4 仅要求 usage.total_tokens，严格整数 0 至 8192。Lite-04B-R1 复用了与 `qwen_provider.py` 一致的 `app/core/strict_json.py` 严格 JSON 对象解析：保留原始响应字节并按 UTF-8 严格解码，对完整 JSON 响应树拒绝任意层级重复键与 NaN/Infinity 非标准数值。校验返回模型、数量、索引和向量维度。服务装配传入 None，普通索引凭据不转交；普通商家 `embed()` 合同保持不变 |
| 失败 | 已派发但未正常收尾，包括取消、超时、协议、重复 JSON 字段或向量错误，保守记录 BILLING_UNKNOWN，封锁本次执行的 Chat 和 Embedding | 执行内私有状态及无正文日志，未新增外部错误码。Lite-04B-R1 在内部 `ModelObservation`、`SemanticModelReport`、`ModelCallReport` 与 `AgentResult`/`AgentWorkerError` 中显式区分「逻辑调用尝试（保守预算不返还）」「HTTP 传输派发尝试（进入传输层不代表供应商已受理或扣款）」「供应商用量已验证」「已派发但费用未知」。SSE 保留失败调用且不扩展对外字段，缺失用量和不完整汇总保持 null，已验证的断流前用量保留供排查。拒绝出站不伪造供应商用量 |

私有状态依赖同一事件循环共享的 P01 对象，不能抵御跨进程重放。调用 ID 一致性无法鉴别供应商内部版本。[官方模型说明](https://api-docs.deepseek.com/zh-cn/quick_start/pricing/) 的别名可能指向新权重。变更需重审，日期后缀不自动加入白名单。800 码点不能证明 Qwen 的 8192 Token 上限。真实出站继续关闭。

## 候选费用

沿用候选每百万 Token 输入 2 元、输出 8 元、向量 0.5 元。按次向上取整，Chat 为 (32768 × 2 + 512 × 8) / 10000 = 6.9632 分，预留 7 分。向量为 8192 × 0.5 / 10000 = 0.4096 分，预留 1 分。每次 4 × 7 + 1 = 29 分，每日 8 × 29 = 232 分。以上只验证预留算法，未验证真实模板、价格生效条件或账单。

## V4.1 离线预检

[官方 recipe](https://github.com/deepseek-ai/deepseek-recipe/tree/935817c66f5d6e64838f419692545f06787e485f) 的代码和分词资产为 MIT。static/tokenizers/v41/tokenizer.json 的 SHA-256 为 `81f64d1248a68ce3663e07ab3ee48b851e5df0e32d27cb98e4c9a268151e8d99`。本机没有可用的 Windows recipe 0.2.0 原生轮包。其基础词表与模型仓相同，added_tokens 有差异，禁止混配。

采用 [官方 V4.1 Flash 参考实现](https://huggingface.co/deepseek-ai/DeepSeek-V4.1-Flash-1214/tree/1589ebaad349c28fa53ee02584ff0b48c1728522) 同一版本的 MIT 模板和词表。[预检脚本](../scripts/check_lite04b_tokenizer.py) 固定全部输入的 SHA-256，包括 tokenizer.json 的 `c90dfa01249db1be4245780a052ede752e1361c612ac6d08e2bdada7d599476b`。依赖为 Windows x64 Python 3.11.9 和 [Hugging Face tokenizers 0.22.2](https://pypi.org/project/tokenizers/0.22.2/)（Apache 2.0）。仅加载本地 wheel 的底层 Tokenizer，不安装项目依赖或启用 Hub 下载。参考实现只用标准库。

准备制品与执行测试分开。以下准备命令仅下载公开文件，不需要任何账号或模型权重。在仓库根目录使用全新的忽略目录，复用已有文件时直接运行最后一行。

```powershell
$dir = 'runtime-data/lite04b'
New-Item -ItemType Directory -Force $dir | Out-Null
$ref = 'https://huggingface.co/deepseek-ai/DeepSeek-V4.1-Flash-1214/resolve/1589ebaad349c28fa53ee02584ff0b48c1728522'
foreach ($file in 'tokenizer.json','encoding/encoding.py','LICENSE') {
    Invoke-WebRequest "$ref/$file" -OutFile "$dir/hf-$($file.Replace('/','-'))"
}
$wheel = 'tokenizers-0.22.2-cp39-abi3-win_amd64.whl'
$base = 'https://files.pythonhosted.org/packages/65/71/0670843133a43d43070abeb1949abfdef12a86d490bea9cd9e18e37c5ff7'
Invoke-WebRequest "$base/$wheel" -OutFile "$dir/$wheel"
if ((Get-FileHash "$dir/$wheel").Hash -ne 'c9ea31edff2968b44a88f97d784c2f16dc0729b8b143ed004699ebca91f05c48') { throw '轮包校验失败' }
agent-python\.venv\Scripts\python.exe -I -B -S -m zipfile -e "$dir/$wheel" "$dir/deps"
agent-python\.venv\Scripts\python.exe -I -B -S scripts/check_lite04b_tokenizer.py
```

预检在执行模板前核验摘要，用 encode_messages 的 chat 模式和 tokenize_prompt 保留控制标记边界。断言完整 Token ID 序列摘要、长度和解码回环。工具样本包含定义、调用和结果，结构化样本覆盖原生 Schema 模板。当前应用可能将 Schema 转写为提示词。固定样本不代表线上隐藏模板。制品缺失或哈希不符时中止，不使用近似算法。
