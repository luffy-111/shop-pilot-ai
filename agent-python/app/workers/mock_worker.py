"""固定 Mock 计算结果，不表示终态发送或 Java 持久化成功。"""

from typing import Literal

from pydantic import Field

from app.schemas import P01Context, StrictModel


MOCK_ANSWER = "这是 ShopPilot AI 的确定性 Mock 响应，尚未查询真实经营数据。"


class MockExecutionResult(StrictModel):
    model_provider: None = None
    model_name: None = None
    prompt_tokens: None = None
    completion_tokens: None = None
    model_usage: tuple[()] = ()
    tool_calls: tuple[()] = ()
    resolved_context: None = None
    error_code: None = None
    error_message: None = None


class MockResult(StrictModel):
    answer: Literal[MOCK_ANSWER] = MOCK_ANSWER
    sources: tuple[()] = ()
    execution_result: MockExecutionResult = Field(default_factory=MockExecutionResult)


class DeterministicMockWorker:
    async def run(self, context: P01Context) -> MockResult:
        # 固定正文不复制、不拼接 question，不读取日期、随机数或外部经营数据。
        return MockResult()
