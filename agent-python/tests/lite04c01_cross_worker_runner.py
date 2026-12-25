"""Phase 12 Lite-04C-01 双独立 Python Worker 进程真实并发验收脚本。

由 CrossWorkerModelDispatchIT 启动，派生完全独立的操作系统子进程（不同 PID、无共享内存或进程内锁），
使用真实的 ModelDispatchClient + QwenProvider + httpx2.MockTransport 针对真实 Java/MySQL/Redis 验证 9 个场景。
"""

import asyncio
import json
import os
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import httpx
import httpx2

from app.clients.model_dispatch_client import (
    COMPLETE_PATH,
    ModelDispatchClient,
    ModelDispatchRejected,
    ModelDispatchUnavailable,
)
from app.clients.qwen_provider import QwenProvider
from app.core.internal_auth import InternalServiceAuth
from app.core.llm_settings import LLMSettings
from app.core.settings import Settings
from app.schemas import DemoLimits
from tests.demo_stream import demo_reply


SETTINGS = LLMSettings(
    api_key="offline",
    provider="deepseek",
    model="deepseek-flash",
    base_url="https://api.deepseek.com",
    enable_thinking=False,
)
MESSAGES = [{"role": "system", "content": "规则"}, {"role": "user", "content": "商品"}]


def _make_auth(service_key: str, base_url: str) -> InternalServiceAuth:
    return InternalServiceAuth(Settings(service_key, service_key + "-unused-in", base_url))


async def _run_worker_task(task: dict) -> dict:
    """在独立子进程中执行单次 Worker 任务，返回结构化 JSON 结果。"""
    base_url = task["base_url"]
    service_key = task["service_key"]
    fx = task["fixture"]
    mode = task["mode"]
    start_at = task.get("start_at", 0.0)
    if start_at > 0:
        delay = start_at - time.time()
        if delay > 0:
            await asyncio.sleep(delay)

    auth = _make_auth(service_key, base_url)
    vendor_hits = 0

    def mock_vendor(_request):
        nonlocal vendor_hits
        vendor_hits += 1
        return demo_reply({"content": f"ok-pid-{os.getpid()}"})

    async with httpx.AsyncClient(base_url=base_url, trust_env=False, follow_redirects=False, timeout=60.0) as java_http:
        guard = ModelDispatchClient(java_http, auth)

        if mode.startswith("duel_"):
            seq = int(mode[-1])
            key = dict(execution_id=fx["execution_id"], request_id=fx["request_id"], grant=fx["grant"],
                       call_seq=seq, claim_token=fx[f"token{seq}"])
            if mode.startswith("duel_complete"):
                await guard.complete(**key, dispatch_status="USAGE_VERIFIED", prompt_tokens=10, completion_tokens=seq)
                return {"status": "USAGE_VERIFIED"}
            try:
                lease = await guard.mark_dispatched(**key)
            except ModelDispatchRejected as error:
                assert error.code == "EXECUTION_SCOPE_DENIED"
                return {"status": error.code, "hits": 0}
            assert lease.transport_dispatch_seq == seq
            # 获得派发许可即计入模拟请求，重放若被误放行也无法漏计。
            if mode.startswith(("duel_send", "duel_retry")):
                async with httpx2.AsyncClient(transport=httpx2.MockTransport(mock_vendor), trust_env=False) as mock:
                    await mock.post("https://offline.invalid/dispatch")
            return {"status": "DISPATCHED", "hits": vendor_hits}

        if mode.startswith("emb_"):
            from app.knowledge.indexing import DIMENSION, MODEL, IndexFailure, QwenEmbedding
            from app.schemas import P01Context
            from tests.test_knowledge_retrieval import context

            rejected = None

            class FaultClient(ModelDispatchClient):
                async def claim(self, **kwargs):
                    nonlocal rejected
                    try:
                        return await super().claim(**kwargs)
                    except ModelDispatchRejected as error:
                        rejected = error.code
                        raise

                async def mark_dispatched(self, **kwargs):
                    if mode == "emb_claim":
                        os._exit(99)
                    lease = await super().mark_dispatched(**kwargs)
                    if mode == "emb_dispatch":
                        os._exit(98)
                    return lease

                async def complete(self, **kwargs):
                    if mode == "emb_ack":
                        raise ModelDispatchUnavailable("模拟回写不可用")
                    if mode == "emb_race":
                        for bad in (True, 0.5, "5", 8193):
                            try:
                                await super().complete(**{**kwargs, "prompt_tokens": bad})
                            except ModelDispatchRejected as error:
                                assert error.status_code == 400
                            else:
                                raise AssertionError("非法用量被接受")
                    await super().complete(**kwargs)

            def vendor(request):
                nonlocal vendor_hits
                vendor_hits += 1
                assert "Authorization" not in request.headers and "X-Execution-Grant" not in request.headers
                if mode == "emb_unknown":
                    return httpx.Response(200, content=b'{"usage":{},"usage":{}}')
                return httpx.Response(200, json={"model": MODEL, "usage": {"total_tokens": 8192},
                                                  "data": [{"index": 0, "embedding": [1] * DIMENSION}]})

            ctx = P01Context.model_validate({
                **context().model_dump(), **{k: fx[k] for k in ("merchant_id", "user_id", "execution_id", "conversation_id")},
                "requestId": fx["request_id"], "demo_limits": {"chats": 4, "tools": 2},
            })
            try:
                vector = await QwenEmbedding.demo_query(
                    "query", ctx, fx["grant"], httpx.MockTransport(vendor), FaultClient(java_http, auth),
                )
                assert len(vector) == DIMENSION
                ok = True
            except IndexFailure:
                ok = False
            if mode == "emb_drop":
                assert not ok and ctx.demo_limits.billing_unknown
            return {"pid": os.getpid(), "ok": ok, "vendor_hits": vendor_hits, "rejected": rejected}

        if mode == "claim_dispatch_complete":
            requested_seq = task.get("requested_seq")
            try:
                claim = await guard.claim(
                    execution_id=fx["execution_id"],
                    request_id=fx["request_id"],
                    grant=fx["grant"],
                    stage="AGENT",
                    requested_call_seq=requested_seq,
                )
            except ModelDispatchRejected as rej:
                return {"pid": os.getpid(), "ok": False, "phase": "claim", "status": rej.status_code, "code": rej.code, "vendor_hits": vendor_hits}

            limits = DemoLimits(chats=4, tools=2)

            async def before_transport():
                lease = await guard.mark_dispatched(
                    execution_id=fx["execution_id"],
                    request_id=fx["request_id"],
                    grant=fx["grant"],
                    call_seq=claim.call_seq,
                    claim_token=claim.claim_token,
                )
                return lease.transport_dispatch_seq

            async with QwenProvider(SETTINGS, transport=httpx2.MockTransport(mock_vendor)) as provider:
                provider.bind_demo(limits)
                completion = await provider.complete(MESSAGES, remaining_seconds=45, before_transport=before_transport)
            await guard.complete(
                execution_id=fx["execution_id"],
                request_id=fx["request_id"],
                grant=fx["grant"],
                call_seq=claim.call_seq,
                claim_token=claim.claim_token,
                dispatch_status="USAGE_VERIFIED",
                prompt_tokens=completion.usage.prompt_tokens,
                completion_tokens=completion.usage.completion_tokens,
            )
            return {"pid": os.getpid(), "ok": True, "call_seq": claim.call_seq, "vendor_hits": vendor_hits}

        if mode == "crash_after_claim":
            claim = await guard.claim(
                execution_id=fx["execution_id"],
                request_id=fx["request_id"],
                grant=fx["grant"],
                stage="AGENT",
                requested_call_seq=1,
            )
            assert claim.call_seq == 1
            # 真实进程立即硬崩溃：不执行 complete，验证额度绝不返还。
            os._exit(99)

        if mode == "crash_after_http_dispatch":
            claim = await guard.claim(
                execution_id=fx["execution_id"],
                request_id=fx["request_id"],
                grant=fx["grant"],
                stage="AGENT",
                requested_call_seq=1,
            )

            async def before_transport():
                lease = await guard.mark_dispatched(
                    execution_id=fx["execution_id"],
                    request_id=fx["request_id"],
                    grant=fx["grant"],
                    call_seq=claim.call_seq,
                    claim_token=claim.claim_token,
                )
                return lease.transport_dispatch_seq

            def drop_vendor(_request):
                nonlocal vendor_hits
                vendor_hits += 1
                # HTTP 已派发后模拟连接中断与进程立即崩溃。
                sys.stdout.write(json.dumps({"pid": os.getpid(), "vendor_hits": vendor_hits, "dispatched": True}) + "\n")
                sys.stdout.flush()
                os._exit(98)

            limits = DemoLimits(chats=4, tools=2)
            async with QwenProvider(SETTINGS, transport=httpx2.MockTransport(drop_vendor)) as provider:
                provider.bind_demo(limits)
                await provider.complete(MESSAGES, remaining_seconds=45, before_transport=before_transport)
            return {"pid": os.getpid(), "ok": False, "vendor_hits": vendor_hits}

        if mode == "run_four_calls":
            seqs = []
            for _ in range(4):
                claim = await guard.claim(
                    execution_id=fx["execution_id"],
                    request_id=fx["request_id"],
                    grant=fx["grant"],
                    stage="AGENT",
                )

                async def before_transport(c=claim):
                    lease = await guard.mark_dispatched(
                        execution_id=fx["execution_id"],
                        request_id=fx["request_id"],
                        grant=fx["grant"],
                        call_seq=c.call_seq,
                        claim_token=c.claim_token,
                    )
                    return lease.transport_dispatch_seq

                limits = DemoLimits(chats=4, tools=2)
                async with QwenProvider(SETTINGS, transport=httpx2.MockTransport(mock_vendor)) as provider:
                    provider.bind_demo(limits)
                    completion = await provider.complete(MESSAGES, remaining_seconds=45, before_transport=before_transport)
                await guard.complete(
                    execution_id=fx["execution_id"],
                    request_id=fx["request_id"],
                    grant=fx["grant"],
                    call_seq=claim.call_seq,
                    claim_token=claim.claim_token,
                    dispatch_status="USAGE_VERIFIED",
                    prompt_tokens=completion.usage.prompt_tokens,
                    completion_tokens=completion.usage.completion_tokens,
                )
                seqs.append(claim.call_seq)
            return {"pid": os.getpid(), "ok": True, "seqs": seqs, "vendor_hits": vendor_hits}

        if mode == "burst_claim":
            count = task["count"]
            requested_seq = task.get("requested_seq")
            # 单 Worker 并发窗口 8（双独立 Worker 进程合计 16 并发，与 Hikari 连接池对齐），共发起 200 次并发认领。
            sem = asyncio.Semaphore(8)

            async def one():
                async with sem:
                    try:
                        c = await guard.claim(
                            execution_id=fx["execution_id"],
                            request_id=fx["request_id"],
                            grant=fx["grant"],
                            stage="AGENT",
                            requested_call_seq=requested_seq,
                        )
                        return ("OK", c.call_seq)
                    except ModelDispatchRejected as rej:
                        return ("REJECTED", rej.code)
                    except ModelDispatchUnavailable:
                        return ("UNAVAILABLE", "LOCK_OR_TIMEOUT")

            results = await asyncio.gather(*(one() for _ in range(count)))
            ok_seqs = [seq for kind, seq in results if kind == "OK"]
            denied = [code for kind, code in results if kind != "OK"]
            return {"pid": os.getpid(), "ok_seqs": ok_seqs, "rejected_count": len(denied)}

        raise ValueError(f"Unknown mode: {mode}")


def _spawn_worker(task: dict) -> tuple[int, dict]:
    """派生独立 Python Worker OS 进程并回收退出码与 JSON 结果。"""
    proc = subprocess.run(
        [sys.executable, "-B", __file__, "--worker"],
        input=json.dumps(task),
        text=True,
        capture_output=True,
        check=False,
    )
    parsed = {}
    if proc.stdout.strip():
        parsed = json.loads(proc.stdout.strip().splitlines()[-1])
    elif proc.returncode not in (0, 98, 99) and proc.stderr.strip():
        parsed = {"stderr": proc.stderr.strip()[-400:]}
    return proc.returncode, parsed


def _run_parallel_workers(tasks: list[dict]) -> list[tuple[int, dict]]:
    with ThreadPoolExecutor(max_workers=len(tasks)) as pool:
        return list(pool.map(_spawn_worker, tasks))


def _drop_complete_response(task):
    """代理收到 Java 成功响应后关闭下游连接，不向 Worker 发送响应头。"""
    from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
    from threading import Thread

    dropped = []

    class Proxy(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_POST(self):
            body = self.rfile.read(int(self.headers["Content-Length"]))
            headers = {k: self.headers[k] for k in ("Content-Type", "X-Service-Key", "X-Execution-Grant", "X-Request-ID")}
            with httpx.Client(trust_env=False, timeout=15) as upstream:
                response = upstream.post(task["base_url"] + self.path, content=body, headers=headers)
            if self.path == COMPLETE_PATH:
                data = response.json()["data"]
                dropped.append((response.status_code, data["execution_id"], data["call_seq"], data["dispatch_status"]))
                self.close_connection = True
                return
            self.send_response(response.status_code)
            for name in ("Content-Type", "X-Request-ID"):
                self.send_header(name, response.headers[name])
            self.end_headers()
            self.wfile.write(response.content)

    with ThreadingHTTPServer(("127.0.0.1", 0), Proxy) as proxy:
        thread = Thread(target=proxy.serve_forever)
        thread.start()
        try:
            code, result = _spawn_worker({**task, "base_url": f"http://127.0.0.1:{proxy.server_port}"})
        finally:
            proxy.shutdown()
            thread.join()
    assert dropped == [(200, task["fixture"]["execution_id"], 0, "USAGE_VERIFIED")], dropped
    assert code == 0 and not result["ok"] and result["vendor_hits"] == 1, result
    print(f"EMBED_DROP pid={result['pid']} upstream={dropped} downstream_bytes=0 hits=1 vector=false")
    return result["pid"]


def _orchestrate(cfg: dict) -> None:
    base_url = cfg["base_url"]
    service_key = cfg["service_key"]
    fx = cfg["fixtures"]
    batch = cfg.get("batch", "all")

    def mk(name: str, mode: str, **extra) -> dict:
        return {"base_url": base_url, "service_key": service_key, "fixture": fx[name], "mode": mode, **extra}

    if batch == "sequential":
        for mode in ("claim_dispatch_complete", "emb_success", "claim_dispatch_complete"):
            code, result = _spawn_worker(mk("sequential", mode))
            assert code == 0 and result["ok"] and result["vendor_hits"] == 1, result
            print(f"B01_SEQUENCE {mode} pid={result['pid']} hits=1")

    if batch == "drop":
        pid = _drop_complete_response(mk("drop", "emb_drop"))
        code, retry = _spawn_worker(mk("drop", "emb_restart"))
        assert code == 0 and retry["pid"] != pid and retry["rejected"] == "EXECUTION_ALREADY_EXISTS", retry
        assert not retry["ok"] and retry["vendor_hits"] == 0
        code, chat = _spawn_worker(mk("drop", "claim_dispatch_complete"))
        assert code == 0 and chat["ok"] and chat["vendor_hits"] == 1 and chat["call_seq"] == 1, chat
        print(f"EMBED_DROP restart={retry['pid']} rejected={retry['rejected']} hits=0 chat={chat['pid']} hits=1")

    if batch.startswith("duel_"):
        result = asyncio.run(_run_worker_task(mk("duel", batch)))
        print(f"EMBED_DUEL {batch} pid={os.getpid()} status={result['status']} hits={result.get('hits', 0)}")

    if batch == "embedding":
        start = time.time() + 2
        race = _run_parallel_workers([mk("emb_race", "emb_race", start_at=start) for _ in range(2)])
        assert all(code == 0 for code, _ in race), race
        pids = [r["pid"] for _, r in race]
        assert len(set(pids)) == 2 and sum(r["ok"] for _, r in race) == sum(r["vendor_hits"] for _, r in race) == 1
        code, result = _spawn_worker(mk("emb_race", "run_four_calls"))
        assert code == 0 and result["seqs"] == [1, 2, 3, 4] and result["vendor_hits"] == 4, result
        assert all(r["ok"] or r["rejected"] in ("EXECUTION_ALREADY_EXISTS", "EXECUTION_SCOPE_DENIED") for _, r in race)
        print(f"EMBED_RACE PASS pids={pids} hits=1 chat=4")
        for name, expected in (("emb_claim", 99), ("emb_dispatch", 98), ("emb_unknown", 0), ("emb_ack", 0)):
            code, result = _spawn_worker(mk(name, name))
            assert code == expected, (name, code, result)
            if not expected:
                assert not result["ok"] and result["vendor_hits"] == 1
            code, restarted = _spawn_worker(mk(name, "emb_restart"))
            assert code == 0 and not restarted["ok"] and restarted["vendor_hits"] == 0, restarted
            assert restarted["rejected"] == ("EXECUTION_ALREADY_EXISTS" if name == "emb_claim" else "EXECUTION_SCOPE_DENIED")
            if name != "emb_claim":
                code, chat = _spawn_worker(mk(name, "claim_dispatch_complete"))
                assert code == 0 and not chat["ok"] and chat["vendor_hits"] == 0, chat
            print(f"EMBED_RESTART PASS {name} exit={expected} pid={restarted['pid']} hits=0")

    if batch in ("all", "s1"):
        # 场景 1：两个独立 Worker 同时认领同一调用 (call_seq=1) -> 仅一个成功，HTTP 派发=1。
        t = time.time() + 0.4
        r1 = _run_parallel_workers([
            mk("same_call", "claim_dispatch_complete", requested_seq=1, start_at=t),
            mk("same_call", "claim_dispatch_complete", requested_seq=1, start_at=t),
        ])
        assert all(code == 0 for code, _ in r1), r1
        assert r1[0][1]["pid"] != r1[1][1]["pid"]
        assert sum(1 for _, res in r1 if res["ok"]) == 1, r1
        assert sum(res["vendor_hits"] for _, res in r1) == 1, r1
        print(f"SCENARIO_1_SAME_CALL PASS pids={[res['pid'] for _, res in r1]} hits=1")

    if batch in ("all", "s2_3"):
        # 场景 2 & 3：先完成 1..3，再由两个独立 Worker 竞争第 4 次（仅一个成功），再竞争第 5 次（全部拒绝）。
        for seq in (1, 2, 3):
            code, res = _spawn_worker(mk("fourth_and_fifth", "claim_dispatch_complete", requested_seq=seq))
            assert code == 0 and res["ok"] and res["call_seq"] == seq, (code, res)
        t = time.time() + 0.4
        r2 = _run_parallel_workers([
            mk("fourth_and_fifth", "claim_dispatch_complete", start_at=t),
            mk("fourth_and_fifth", "claim_dispatch_complete", start_at=t),
        ])
        assert all(code == 0 for code, _ in r2), r2
        assert r2[0][1]["pid"] != r2[1][1]["pid"]
        assert sum(1 for _, res in r2 if res["ok"]) == 1, r2
        assert sum(res["vendor_hits"] for _, res in r2) == 1, r2
        print(f"SCENARIO_2_FOURTH_RACE PASS pids={[res['pid'] for _, res in r2]} hits=1")

        t = time.time() + 0.4
        r3 = _run_parallel_workers([
            mk("fourth_and_fifth", "claim_dispatch_complete", start_at=t),
            mk("fourth_and_fifth", "claim_dispatch_complete", start_at=t),
        ])
        assert all(code == 0 and not res["ok"] and res["vendor_hits"] == 0 for code, res in r3), r3
        print(f"SCENARIO_3_FIFTH_ALL_REJECTED PASS pids={[res['pid'] for _, res in r3]} hits=0")

    if batch in ("all", "s4_5", "s4"):
        # 场景 4 & 5：Worker A 认领 call_seq=1 后硬崩溃（exit=99），额度不返还；Worker B 重启后重复认领 call_seq=1 被拒，自动认领只能拿到 call_seq=2。
        crash_code, _ = _spawn_worker(mk("crash_and_restart", "crash_after_claim"))
        assert crash_code == 99, crash_code
    if batch in ("all", "s4_5", "s5"):
        c5a, res5a = _spawn_worker(mk("crash_and_restart", "claim_dispatch_complete", requested_seq=1))
        assert c5a == 0 and not res5a["ok"] and res5a["code"] == "EXECUTION_ALREADY_EXISTS" and res5a["vendor_hits"] == 0, res5a
        c5b, res5b = _spawn_worker(mk("crash_and_restart", "claim_dispatch_complete"))
        assert c5b == 0 and res5b["ok"] and res5b["call_seq"] == 2 and res5b["vendor_hits"] == 1, res5b
        print(f"SCENARIO_4_5_CRASH_NO_REFUND_AND_RESTART_REJECT PASS crash_exit=99 dup_code={res5a['code']} next_seq={res5b['call_seq']}")

    if batch in ("all", "s6"):
        # 场景 6：Worker A 在 HTTP 已派发后断连崩溃（exit=98），Worker B 重试必须被拒绝且不产生二次供应商 HTTP。
        drop_code, drop_res = _spawn_worker(mk("inflight_drop", "crash_after_http_dispatch"))
        assert drop_code == 98 and drop_res.get("vendor_hits") == 1, (drop_code, drop_res)
        c6, res6 = _spawn_worker(mk("inflight_drop", "claim_dispatch_complete"))
        assert c6 == 0 and not res6["ok"] and res6["code"] == "EXECUTION_SCOPE_DENIED" and res6["vendor_hits"] == 0, res6
        print(f"SCENARIO_6_INFLIGHT_DROP_NO_REDISPATCH PASS drop_exit=98 worker_b_code={res6['code']} worker_b_hits=0")

    if batch in ("all", "s7"):
        # 场景 7：两个不同 Execution 由两个独立 Worker 并发各跑满 4 次，互不干扰。
        t = time.time() + 0.4
        r7 = _run_parallel_workers([
            mk("exec_a", "run_four_calls", start_at=t),
            mk("exec_b", "run_four_calls", start_at=t),
        ])
        assert all(code == 0 and res["ok"] and res["seqs"] == [1, 2, 3, 4] and res["vendor_hits"] == 4 for code, res in r7), r7
        print(f"SCENARIO_7_INDEPENDENT_EXECUTIONS PASS pids={[res['pid'] for _, res in r7]}")

    if batch in ("all", "s8a"):
        # 场景 8a：两个独立 Worker 各发 100 次并发请求（合计 200 次）重复认领同一 call_seq=1。
        t = time.time() + 0.4
        r8a = _run_parallel_workers([
            mk("burst_same_seq", "burst_claim", count=100, requested_seq=1, start_at=t),
            mk("burst_same_seq", "burst_claim", count=100, requested_seq=1, start_at=t),
        ])
        ok8a = [seq for _, res in r8a for seq in res["ok_seqs"]]
        rej8a = sum(res["rejected_count"] for _, res in r8a)
        assert ok8a == [1] and rej8a == 199, (ok8a, rej8a)
        print(f"SCENARIO_8A_200_SAME_SEQ_BURST PASS pids={[res['pid'] for _, res in r8a]} ok={ok8a} rejected={rej8a}")

    if batch in ("all", "s8b"):
        # 场景 8b：两个独立 Worker 各发 100 次并发请求（合计 200 次）竞争自动额度 1..4。
        t = time.time() + 0.4
        r8b = _run_parallel_workers([
            mk("burst_auto_seq", "burst_claim", count=100, start_at=t),
            mk("burst_auto_seq", "burst_claim", count=100, start_at=t),
        ])
        ok8b = sorted(seq for _, res in r8b for seq in res["ok_seqs"])
        rej8b = sum(res["rejected_count"] for _, res in r8b)
        assert ok8b == [1, 2, 3, 4] and rej8b == 196, (ok8b, rej8b)
        print(f"SCENARIO_8B_200_AUTO_SEQ_BURST PASS pids={[res['pid'] for _, res in r8b]} ok={ok8b} rejected={rej8b}")

    if batch in ("all", "s9"):
        # 场景 9：已撤销 Grant 重放被真实授权层明确拦截（403 EXECUTION_GRANT_INVALID），供应商 HTTP=0。
        c9, res9 = _spawn_worker(mk("grant_replay", "claim_dispatch_complete"))
        assert c9 == 0 and not res9["ok"] and res9["status"] == 403 and res9["code"] == "EXECUTION_GRANT_INVALID" and res9["vendor_hits"] == 0, res9
        print(f"SCENARIO_9_GRANT_REPLAY_BLOCKED PASS status={res9['status']} code={res9['code']} hits=0")

    print("LITE04C01_CROSS_WORKER_PASS")


if __name__ == "__main__":
    if "--worker" in sys.argv:
        task_data = json.loads(sys.stdin.read())
        out = asyncio.run(_run_worker_task(task_data))
        print(json.dumps(out))
    else:
        config = json.loads(sys.stdin.read())
        _orchestrate(config)
