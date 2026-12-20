"""经标准输入输出连接测试 JVM。仅测试进程持有本次服务密钥及 Worker 管道。"""
import os
from pathlib import Path
import secrets
import subprocess
import sys


def send(process, line):
    process.stdin.write(line + "\n")
    process.stdin.flush()


def receive(process):
    line = process.stdout.readline()
    if not line:
        raise RuntimeError("测试子进程提前退出")
    return line.strip()


def main():
    root = Path(__file__).resolve().parents[1]
    env = {k: v for k, v in os.environ.items() if k.upper() in {"SYSTEMROOT", "PATH", "TEMP", "TMP", "USERPROFILE"}}
    incoming, outgoing = secrets.token_hex(24), secrets.token_hex(24)
    env.update(PYTHONPATH=str(root), PYTHONUTF8="1", PEER_PORT="55921",
               PYTHON_TO_JAVA_SERVICE_KEY=incoming, JAVA_TO_PYTHON_SERVICE_KEY=outgoing)
    peer = None
    passed = False
    with subprocess.Popen(sys.argv[1:], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                          text=True, encoding="utf-8") as java:
        try:
            send(java, incoming)
            send(java, outgoing)
            for raw in java.stdout:
                if not raw.startswith("PEER "):
                    print(raw.rstrip(), flush=True)
                    passed |= raw.strip() == "LITE02_PASS"
                    continue
                command = raw.strip().split(" ", 1)[1]
                if command == "start":
                    assert peer is None
                    peer = subprocess.Popen([sys.executable, "-B", "tests/lite02_peer.py"], cwd=root, env=env,
                                            stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, encoding="utf-8")
                    assert receive(peer) == "55921"
                    send(java, str(peer.pid))
                elif command == "kill":
                    assert peer.poll() is None
                    peer.kill()
                    peer.wait(timeout=5)
                    send(java, str(peer.pid))
                    peer = None
                else:
                    send(peer, "http://127.0.0.1:55922" if command == "connect" else command)
                    send(java, receive(peer))
            if java.wait() or not passed:
                raise SystemExit(1)
        finally:
            if peer is not None and peer.poll() is None:
                peer.kill()
                peer.wait(timeout=5)
            if java.poll() is None:
                java.terminate()


if __name__ == "__main__":
    main()
