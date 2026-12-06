#!/usr/bin/env sh
# 逻辑备份 MySQL。默认写入仓库根目录 backups/，该目录已被 Git 忽略。
set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
DEPLOY_DIR=$(dirname "$SCRIPT_DIR")
PROJECT_NAME="${COMPOSE_PROJECT_NAME:-shoppilot}"
OUT_DIR="${1:-$DEPLOY_DIR/../backups}"
STAMP=$(date -u +%Y%m%dT%H%M%SZ)
OUT_FILE="$OUT_DIR/mysql-$STAMP.sql"

mkdir -p "$OUT_DIR"
docker compose -p "$PROJECT_NAME" -f "$DEPLOY_DIR/compose.yaml" exec -T mysql sh -c \
    'export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"; exec mysqldump -uroot --default-character-set=utf8mb4 --single-transaction --quick --routines --events --databases "$MYSQL_DATABASE"' \
    >"$OUT_FILE"

test -s "$OUT_FILE"
echo "Backup written: $OUT_FILE"
echo "Restore only into an isolated database after review; never overwrite production without approval."