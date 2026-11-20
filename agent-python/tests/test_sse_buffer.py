import asyncio
import json
from functools import wraps

import pytest

from app.transport.event_buffer import BackpressureTimeout, BufferClosed, EventBufferManager
from app.execution.execution_registry import ExecutionRegistry, ExecutionState
from app.workers.mock_worker import MockResult
from app.schemas import P01Context
from app.transport.sse_encoder import DeltaEvent, DoneEvent, MockDoneResult, SSEEncoder, SSEProtocolError, StatusEvent


def run_async(test):
    @wraps(test)
    def run(*args, **kwargs):
        return asyncio.run(test(*args, **kwargs))
    return run


class FakeClock:
    def __init__(self):
        self.now = 1000.0

    def __call__(self):
        return self.now


async def prepare(context_data, count=1):
    clock = FakeClock()
    registry = ExecutionRegistry(monotonic=clock)

    async def expire(event, seconds):
        clock.now += seconds

    manager = EventBufferManager(registry, monotonic=clock, wait_changed=expire)
    executions = []
    for number in range(1, count + 1):
        context = P01Context.model_validate({**context_data, "execution_id": str(number)})
        reservation = await registry.reserve(context.execution_id)
        network = await registry.begin_p01(reservation)
        await registry.start_running(reservation, context)
        await registry.confirm_closed(network)
        buffer = await manager.open(reservation)
        stream = SSEEncoder(execution_id=context.execution_id, conversation_id=context.conversation_id, request_id=context.requestId)
        executions.append((context, reservation, buffer, stream))
    return registry, manager, executions


def common(context, stream):
    return {"execution_id": context.execution_id, "conversation_id": context.conversation_id,
            "requestId": context.requestId, "timestamp": context.server_time, "seq": stream.next_seq}


def status_frame(context, stream, exact_size=None):
    metadata = common(context, stream)
    message = "正在生成测试响应"
    if exact_size is not None:
        # 仅计算正式编码器的固定封装开销，实际帧仍由生产编码器生成并检查。
        probe = SSEEncoder(execution_id=context.execution_id, conversation_id=context.conversation_id, request_id=context.requestId)
        for seq in range(1, stream.next_seq):
            probe.encode(StatusEvent(**{**metadata, "seq": seq}, stage="generating", message="x"))
        overhead = len(probe.encode(StatusEvent(**metadata, stage="generating", message="x"))) - 1
        message = "x" * (exact_size - overhead)
    return stream.encode(StatusEvent(**metadata, stage="generating", message=message))


@run_async
async def test_encoder_bytes_enter_buffer_and_dequeue_keeps_budget_until_simulated_ack(context_data):
    registry, manager, executions = await prepare(context_data)
    context, reservation, buffer, stream = executions[0]
    result = MockResult()
    frames = [status_frame(context, stream), stream.encode(DeltaEvent(**common(context, stream), text=result.answer)),
              stream.encode(DoneEvent(**common(context, stream), status="SUCCEEDED",
                                      execution_result=MockDoneResult.model_validate(result.execution_result.model_dump())))]
    for frame in frames:
        await buffer.put(frame)
    total = sum(map(len, frames))
    assert (await manager.snapshot()).bytes_used == total
    assert (await buffer.snapshot()).events == 3
    assert stream.done_encoded
    assert (await registry.snapshot(reservation)).state is ExecutionState.RUNNING
    handoff = await buffer.take()
    assert handoff.data == frames[0]
    assert (await manager.snapshot()).bytes_used == total
    assert (await buffer.snapshot()).in_flight == 1
    # 只模拟本地传输层交接，不证明 SSE 远端接收，更不确认 done 或 Java 提交。
    assert await buffer.acknowledge(handoff)
    assert not await buffer.acknowledge(handoff)
    assert (await manager.snapshot()).bytes_used == total - len(frames[0])
    await buffer.close()
    assert (await manager.snapshot()).bytes_used == 0
    assert (await registry.snapshot(reservation)).state is ExecutionState.RUNNING


@run_async
async def test_formal_encoded_frames_still_obey_32_event_limit(context_data):
    registry, manager, executions = await prepare(context_data)
    context, reservation, buffer, stream = executions[0]
    for _ in range(32):
        await buffer.put(status_frame(context, stream))
    assert (await buffer.snapshot()).events == 32
    with pytest.raises(BackpressureTimeout):
        await buffer.put(status_frame(context, stream))
    assert not stream.done_encoded
    assert (await manager.snapshot()).bytes_used == 0
    assert (await registry.snapshot(reservation)).state is ExecutionState.ABANDONED


@run_async
async def test_formal_encoded_frames_still_obey_per_execution_byte_limit(context_data):
    _, manager, executions = await prepare(context_data)
    context, _, buffer, stream = executions[0]
    for _ in range(16):
        frame = status_frame(context, stream, 16384)
        assert len(frame) == 16384
        await buffer.put(frame)
    snapshot = await buffer.snapshot()
    assert (snapshot.events, snapshot.bytes_used) == (16, 256 * 1024)
    with pytest.raises(BackpressureTimeout):
        await buffer.put(status_frame(context, stream))
    assert (await manager.snapshot()).bytes_used == 0


@run_async
async def test_five_streams_share_existing_global_budget_without_a_second_queue(context_data):
    _, manager, executions = await prepare(context_data, 5)
    frames = []
    for context, _, buffer, stream in executions:
        for _ in range(16):
            frames.append((buffer, status_frame(context, stream, 16384)))
    await asyncio.gather(*(buffer.put(frame) for buffer, frame in frames))
    assert (await manager.snapshot()).bytes_used == 1280 * 1024
    assert all(not isinstance(value, (list, dict, bytes)) for _, _, _, stream in executions for value in vars(stream).values())
    await manager.shutdown()
    assert (await manager.snapshot()).bytes_used == 0


@run_async
async def test_encoding_rejection_does_not_change_buffer_budget_or_enqueue_truncated_data(context_data):
    _, manager, executions = await prepare(context_data)
    context, _, buffer, stream = executions[0]
    await buffer.put(status_frame(context, stream))
    before = await manager.snapshot()
    # 文本仅 4 KiB，但 JSON 转义后完整帧超过 16 KiB。
    with pytest.raises(SSEProtocolError):
        stream.encode(DeltaEvent(**common(context, stream), text="\x00" * 4096))
    assert await manager.snapshot() == before
    assert stream.next_seq == 2 and stream.delta_bytes == 0
    await buffer.close()


@run_async
async def test_cumulative_delta_limit_is_enforced_before_additional_buffer_admission(context_data):
    _, manager, executions = await prepare(context_data)
    context, _, buffer, stream = executions[0]
    await buffer.put(status_frame(context, stream))
    for _ in range(16):
        await buffer.put(stream.encode(DeltaEvent(**common(context, stream), text="x" * 4096)))
    before = await manager.snapshot()
    with pytest.raises(SSEProtocolError, match="64 KiB"):
        stream.encode(DeltaEvent(**common(context, stream), text="x"))
    assert await manager.snapshot() == before
    await buffer.close()


@run_async
async def test_closed_buffer_rejects_new_valid_encoded_bytes_and_never_claims_delivery(context_data):
    registry, manager, executions = await prepare(context_data)
    context, reservation, buffer, stream = executions[0]
    frame = status_frame(context, stream)
    await buffer.close()
    with pytest.raises(BufferClosed):
        await buffer.put(frame)
    assert (await manager.snapshot()).bytes_used == 0
    assert not stream.done_encoded
    assert (await registry.snapshot(reservation)).state is ExecutionState.RUNNING


@run_async
async def test_in_flight_done_remains_counted_and_does_not_set_registry_terminal(context_data):
    registry, manager, executions = await prepare(context_data)
    context, reservation, buffer, stream = executions[0]
    await buffer.put(status_frame(context, stream))
    await buffer.put(stream.encode(DeltaEvent(**common(context, stream), text="测试回答")))
    done = stream.encode(DoneEvent(**common(context, stream), status="SUCCEEDED",
                                  execution_result=MockDoneResult.model_validate(MockResult().execution_result.model_dump())))
    await buffer.put(done)
    for _ in range(2):
        await buffer.acknowledge(await buffer.take())
    handoff = await buffer.take()
    assert json.loads(handoff.data.split(b"\n")[1][6:])["status"] == "SUCCEEDED"
    assert (await manager.snapshot()).bytes_used == len(done)
    assert not await buffer.close()
    assert not await registry.return_slot(reservation)
    assert (await registry.snapshot(reservation)).state is ExecutionState.RUNNING
    await buffer.acknowledge(handoff)
    assert (await manager.snapshot()).bytes_used == 0
    assert (await registry.snapshot(reservation)).state is ExecutionState.RUNNING
