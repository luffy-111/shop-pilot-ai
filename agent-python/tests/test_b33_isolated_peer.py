import asyncio
from types import SimpleNamespace

import b33_isolated_peer
import pytest

from app.execution.execution_registry import ExecutionState, ResourceKind
from test_agent_worker import CONTEXT


@pytest.mark.parametrize("received,finished,status", [(0, False, 200), (1, True, 200), (1, False, 504)])
def test_shutdown_signal_requires_j01_to_exit_only_if_dispatched(monkeypatch, received, finished, status):
    async def exercise():
        settings = SimpleNamespace(java_internal_base_url="http://127.0.0.1:12345")
        peer = b33_isolated_peer.Peer("sales", settings, "offline-control")
        peer.received = received
        if status == 504:
            monkeypatch.setattr(b33_isolated_peer, "_SHUTDOWN_WAIT_SECONDS", 0)
        if finished:
            peer.done.set()
        reply = await peer.control_request(SimpleNamespace(
            headers={"x-b33-control": "offline-control"}, path_params={"action": "stop", "phase": "peer"},
        ))
        assert reply.status_code == status
        assert peer.stop.is_set() is (status == 200)
        assert peer.done.is_set() is finished
        if status == 504:
            assert reply.body == b'{"shutdown":"unconfirmed"}'

    asyncio.run(asyncio.wait_for(exercise(), 2))


@pytest.mark.parametrize("close_first", [False, True], ids=["connection-owned", "connection-closed"])
def test_abandoned_evidence_requires_live_connection_and_deduplicates_execution(close_first):
    async def exercise():
        registry = b33_isolated_peer.ObservedRegistry()
        reservation = await registry.reserve(CONTEXT.execution_id)
        p01 = await registry.begin_p01(reservation)
        await registry.start_running(reservation, CONTEXT)
        await registry.confirm_closed(p01)
        connection = await registry.own_resource(reservation, ResourceKind.CONNECTION)
        assert (await registry.snapshot(reservation)).state is ExecutionState.RUNNING
        assert registry.abandoned_execution_ids == set()
        if close_first:
            await registry.confirm_closed(connection)

        for _ in range(2):
            await registry.request_cancel(reservation)
            observed = await registry.snapshot(reservation)
            assert observed.state is ExecutionState.ABANDONED
            assert observed.resources == (() if close_first else (ResourceKind.CONNECTION,))
            expected = set() if close_first else {CONTEXT.execution_id}
            assert registry.abandoned_execution_ids == expected

        if not close_first:
            await registry.confirm_closed(connection)
        report = await registry.shutdown()
        assert report.pending_tasks == report.active_slots == report.unconfirmed_resources == 0

    asyncio.run(asyncio.wait_for(exercise(), 2))
