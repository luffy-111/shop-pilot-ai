# syntax=docker/dockerfile:1.7
# ShopPilot AI Python Agent 多阶段构建。
# uv 只用于根据现有 uv.lock 安装依赖，运行阶段使用固定 Python 3.11 运行时。
FROM ghcr.io/astral-sh/uv:0.9.1-python3.11-bookworm-slim AS uv

FROM python:3.11.14-slim-bookworm

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    UV_COMPILE_BYTECODE=1 \
    UV_LINK_MODE=copy \
    UV_CACHE_DIR=/tmp/uv-cache \
    UV_PROJECT_ENVIRONMENT=/opt/venv \
    PATH=/opt/venv/bin:$PATH

RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system --gid 10001 shoppilot \
    && useradd --system --uid 10001 --gid shoppilot --home-dir /app --shell /usr/sbin/nologin shoppilot

COPY --from=uv /usr/local/bin/uv /usr/local/bin/uvx /usr/local/bin/

WORKDIR /app

# 只复制锁定文件安装运行依赖；不安装 dev 依赖、不升级版本。
COPY pyproject.toml uv.lock ./
RUN uv sync --frozen --no-dev --no-install-project

COPY app ./app
COPY docker-entrypoint.sh /usr/local/bin/shoppilot-entrypoint
RUN chmod 0755 /usr/local/bin/shoppilot-entrypoint

USER shoppilot
EXPOSE 8000

HEALTHCHECK --interval=30s --timeout=5s --start-period=40s --retries=3 \
    CMD curl -fsS http://127.0.0.1:8000/health | grep -q '"status":"UP"'

ENTRYPOINT ["/usr/local/bin/shoppilot-entrypoint"]
CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8000", \
     "--timeout-graceful-shutdown", "30"]