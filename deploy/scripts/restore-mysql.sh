#!/usr/bin/env sh
# 从逻辑备份恢复 MySQL。必须显式确认，默认不执行。
set -eu

if [ "${RESTORE_CONFIRM:-}" != "YES" ]; then
    echo "Refusing to restore. Set RESTORE_CONFIRM=YES only after isolating the target." >&2
    exit 2
fi
if [ "$#" -ne 1 ] || [ ! -f "$1" ]; then
    echo "Usage: RESTORE_CONFIRM=YES $0 <backup.sql>" >&2
    exit 2
fi

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
DEPLOY_DIR=$(dirname "$SCRIPT_DIR")
PROJECT_NAME="${COMPOSE_PROJECT_NAME:-shoppilot}"

echo "Restoring $1 into project $PROJECT_NAME"
docker compose -p "$PROJECT_NAME" -f "$DEPLOY_DIR/compose.yaml" exec -T mysql sh -c \
    'export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"; exec mysql -uroot --default-character-set=utf8mb4' <"$1"

echo "Restore finished. Re-run migrate.sh --check; for a new instance, run --apply to recreate the least-privilege app user."