#!/bin/sh
# Python Agent 容器入口：知识库启用时等待同一网络命名空间内的 Qdrant。
# Qdrant 与 Agent 共享网络命名空间，以满足现有 QDRANT_URL 只允许 HTTPS 或回环 HTTP 的边界。
set -eu

if [ "${KNOWLEDGE_INDEX_ENABLED:-false}" = "true" ]; then
    attempts=0
    until python -c 'import socket; s = socket.create_connection(("127.0.0.1", 6333), 1); s.close()' 2>/dev/null; do
        attempts=$((attempts + 1))
        if [ "$attempts" -ge 60 ]; then
            echo "Qdrant did not become reachable at 127.0.0.1:6333 within 60 seconds" >&2
            exit 1
        fi
        sleep 1
    done
fi

exec "$@"