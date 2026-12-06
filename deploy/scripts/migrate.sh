#!/usr/bin/env sh
# ShopPilot AI 数据库迁移包装脚本。
# 只执行 database/migrations 下既有脚本，不修改迁移内容。
# 默认 --check 只检查；--apply 需要 MIGRATION_CONFIRM=APPLY，并先做逻辑备份。
set -eu

MODE="${1:---check}"
if [ "$#" -gt 1 ]; then
    echo "Usage: $0 [--check|--require-ready|--apply]" >&2
    exit 2
fi
MYSQL_HOST="${MYSQL_HOST:-mysql}"
MYSQL_PORT="${MYSQL_PORT:-3306}"
MYSQL_DATABASE="${MYSQL_DATABASE:-shop_pilot}"
MYSQL_ROOT_USER="${MYSQL_ROOT_USER:-root}"
MYSQL_ROOT_PASSWORD="${MYSQL_ROOT_PASSWORD:?MYSQL_ROOT_PASSWORD is required}"
MYSQL_APP_USER="${MYSQL_APP_USER:-shop_pilot_app}"
MYSQL_APP_PASSWORD="${MYSQL_APP_PASSWORD:-}"
MIGRATIONS_DIR="${MIGRATIONS_DIR:-/migrations}"
MIGRATION_BACKUP_DIR="${MIGRATION_BACKUP_DIR:-/backups}"

case "$MYSQL_DATABASE" in
    *[!A-Za-z0-9_]*) echo "MYSQL_DATABASE must contain only letters, digits and underscore" >&2; exit 2 ;;
esac
case "$MYSQL_APP_USER" in
    *[!A-Za-z0-9_]*) echo "MYSQL_APP_USER must contain only letters, digits and underscore" >&2; exit 2 ;;
esac
if [ "$MYSQL_DATABASE" != "shop_pilot" ]; then
    echo "V001 uses USE \`shop_pilot\`; set MYSQL_DATABASE=shop_pilot for this migration set." >&2
    exit 2
fi
if [ "$MODE" != "--check" ] && [ "$MODE" != "--require-ready" ] && [ "$MODE" != "--apply" ]; then
    echo "Usage: $0 [--check|--require-ready|--apply]" >&2
    exit 2
fi

export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"

mysql_root() {
    mysql --protocol=TCP -h "$MYSQL_HOST" -P "$MYSQL_PORT" -u "$MYSQL_ROOT_USER" \
        --default-character-set=utf8mb4 --batch --skip-column-names -e "$1"
}

mysql_exec() {
    mysql --protocol=TCP -h "$MYSQL_HOST" -P "$MYSQL_PORT" -u "$MYSQL_ROOT_USER" \
        -D "$MYSQL_DATABASE" --default-character-set=utf8mb4
}

wait_for_mysql() {
    attempt=0
    until mysql_root "SELECT 1" >/dev/null 2>&1; do
        attempt=$((attempt + 1))
        if [ "$attempt" -ge 60 ]; then
            echo "MySQL did not become reachable within 60 seconds" >&2
            exit 1
        fi
        sleep 1
    done
}

table_exists() {
    [ "$(mysql_root "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$MYSQL_DATABASE' AND table_name='$1';")" = "1" ]
}

column_exists() {
    [ "$(mysql_root "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='$MYSQL_DATABASE' AND table_name='$1' AND column_name='$2';")" = "1" ]
}

table_count() {
    mysql_root "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$MYSQL_DATABASE';"
}

all_tables() {
    for table in "$@"; do
        table_exists "$table" || return 1
    done
    return 0
}

trigger_count() {
    mysql_root "SELECT COUNT(*) FROM information_schema.triggers WHERE trigger_schema='$MYSQL_DATABASE' AND event_object_table IN ('clarification_transition','execution_context_snapshot');"
}

apply_sql() {
    file="$MIGRATIONS_DIR/$1"
    if [ ! -f "$file" ]; then
        echo "Missing migration file: $file" >&2
        exit 1
    fi
    echo "Applying $1"
    {
        printf "SET time_zone = '+00:00';\n"
        cat "$file"
    } | mysql_exec
}

ensure_database_and_user() {
    mysql_root "CREATE DATABASE IF NOT EXISTS \`$MYSQL_DATABASE\` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;"
    mysql_root "ALTER DATABASE \`$MYSQL_DATABASE\` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;"
    if [ "$MODE" != "--apply" ]; then
        return 0
    fi
    case "$MYSQL_APP_PASSWORD" in
        *[!A-Za-z0-9._-]*|'')
            echo "MYSQL_APP_PASSWORD must be 16-128 chars of A-Z a-z 0-9 . _ - for this wrapper" >&2
            exit 2 ;;
    esac
    if [ "${#MYSQL_APP_PASSWORD}" -lt 16 ] || [ "${#MYSQL_APP_PASSWORD}" -gt 128 ]; then
        echo "MYSQL_APP_PASSWORD must be 16-128 chars" >&2
        exit 2
    fi
    mysql_root "CREATE USER IF NOT EXISTS '$MYSQL_APP_USER'@'%' IDENTIFIED BY '$MYSQL_APP_PASSWORD';"
    mysql_root "ALTER USER '$MYSQL_APP_USER'@'%' IDENTIFIED BY '$MYSQL_APP_PASSWORD';"
    mysql_root "GRANT SELECT, INSERT, UPDATE, DELETE ON \`$MYSQL_DATABASE\`.* TO '$MYSQL_APP_USER'@'%';"
    mysql_root "FLUSH PRIVILEGES;"
}

wait_for_mysql

if [ "$(table_count)" = "0" ]; then
    V1=0
elif all_tables merchant sys_user product orders order_item refund conversation agent_execution chat_message knowledge_document; then
    V1=1
else
    echo "Database is non-empty but does not match the V001 table set; stop and review manually." >&2
    exit 3
fi

if column_exists agent_execution execution_source; then V2=1; else V2=0; fi
if table_exists agent_tool_receipt; then V3=1; else V3=0; fi
if all_tables session_clarification execution_turn_binding clarification_transition execution_context_snapshot \
    && [ "$(trigger_count)" = "2" ]; then V4=1; else V4=0; fi

echo "Database: $MYSQL_DATABASE"
echo "V001 initial schema: $([ "$V1" = 1 ] && echo applied || echo pending)"
echo "V002 execution source: $([ "$V2" = 1 ] && echo applied || echo pending)"
echo "V003 tool receipt: $([ "$V3" = 1 ] && echo applied || echo pending)"
echo "V004 trusted turn context: $([ "$V4" = 1 ] && echo applied || echo pending)"

if [ "$MODE" = "--require-ready" ]; then
    if [ "$V1" = 1 ] && [ "$V2" = 1 ] && [ "$V3" = 1 ] && [ "$V4" = 1 ]; then
        echo "Schema is ready."
        exit 0
    fi
    echo "Schema is not ready; run migrate.sh --apply before starting the business services." >&2
    exit 6
fi

if [ "$MODE" = "--check" ]; then
    exit 0
fi

if [ "${MIGRATION_CONFIRM:-}" != "APPLY" ]; then
    echo "Refusing to apply: set MIGRATION_CONFIRM=APPLY after reviewing the plan and backup." >&2
    exit 4
fi

ensure_database_and_user
mkdir -p "$MIGRATION_BACKUP_DIR"
backup="$MIGRATION_BACKUP_DIR/pre-migration-$(date -u +%Y%m%dT%H%M%SZ).sql"
echo "Creating logical backup: $backup"
mysqldump --protocol=TCP -h "$MYSQL_HOST" -P "$MYSQL_PORT" -u "$MYSQL_ROOT_USER" \
    --default-character-set=utf8mb4 --single-transaction --quick --routines --events \
    --databases "$MYSQL_DATABASE" >"$backup"
test -s "$backup"

if [ "$V1" = 0 ]; then apply_sql V001__initial_schema.sql; fi
if [ "$V2" = 0 ]; then apply_sql V002__add_execution_source.sql; fi
if [ "$V3" = 0 ]; then apply_sql V003__add_agent_tool_receipt.sql; fi
if [ "$V4" = 0 ]; then apply_sql V004__add_trusted_turn_context.sql; fi

if ! all_tables merchant sys_user product orders order_item refund conversation agent_execution chat_message knowledge_document; then
    echo "Post-check failed: V001 tables are incomplete." >&2
    exit 5
fi
if ! column_exists agent_execution execution_source; then
    echo "Post-check failed: V002 column is missing." >&2
    exit 5
fi
if ! table_exists agent_tool_receipt; then
    echo "Post-check failed: V003 table is missing." >&2
    exit 5
fi
if ! all_tables session_clarification execution_turn_binding clarification_transition execution_context_snapshot \
    || [ "$(trigger_count)" != "2" ]; then
    echo "Post-check failed: V004 objects are incomplete." >&2
    exit 5
fi

echo "Migration completed. Backup retained at: $backup"
echo "Verify the application health and run V004 review tools before production use."