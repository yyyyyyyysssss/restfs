#!/bin/sh
set -eu
umask 077

# 两个数据库连接参数必须同时提供，避免拼写错误时意外初始化 SQLite。
if [ -z "${RESTFS_DB_TYPE:-}" ]; then
    if [ -n "${DB_HOST:-}" ] && [ -n "${DB_PASSWORD:-}" ]; then
        RESTFS_DB_TYPE=mysql
    elif [ -n "${DB_HOST:-}${DB_PASSWORD:-}" ]; then
        echo "Incomplete MySQL configuration. Set both DB_HOST and DB_PASSWORD or select RESTFS_DB_TYPE=sqlite." >&2
        exit 1
    else
        RESTFS_DB_TYPE=sqlite
    fi
fi
export RESTFS_DB_TYPE

writable() {
    if ! mkdir -p "$1" || [ ! -w "$1" ] || [ ! -x "$1" ]; then
        echo "RestFS needs write access to $1 (uid=$(id -u), gid=$(id -g)). Check the volume permissions." >&2
        exit 1
    fi
}

writable "$RESTFS_ROOT"
writable /data/tmp
if [ -n "${RESTFS_STAGING_DIRECTORY:-}" ]; then writable "$RESTFS_STAGING_DIRECTORY"; fi
if [ "${RESTFS_LOG_FILE_ENABLED:-false}" = true ]; then writable "$RESTFS_LOG_DIRECTORY"; fi

case "$RESTFS_DB_TYPE" in
    sqlite)
        writable /data/state
        writable "$(dirname "$RESTFS_SQLITE_PATH")"
        # 首次创建后复用卷内密钥。已有数据库缺少主密钥时禁止重新生成。
        provision() {
            if [ ! -e "$1" ]; then
                tmp=$(mktemp /data/state/.secret.XXXXXX)
                head -c 32 /dev/urandom | base64 | tr '/+' '_-' | tr -d '=' > "$tmp"
                test "$(wc -c < "$tmp")" -eq 44
                ln "$tmp" "$1" || test -f "$1"
                rm -f "$tmp"
            fi
            if ! grep -Eq '^[a-zA-Z0-9_-]{43}$' "$1" || [ "$(wc -c < "$1")" -gt 44 ]; then
                echo "Invalid secret file $1. Restore the original 43-character value." >&2
                exit 1
            fi
        }
        if [ -z "${RESTFS_MASTER_KEY:-}" ]; then
            if [ -s "$RESTFS_SQLITE_PATH" ] && [ ! -s /data/state/master-key ]; then
                echo "Restore the original RESTFS_MASTER_KEY or /data/state/master-key." >&2
                exit 1
            fi
            provision /data/state/master-key
            RESTFS_MASTER_KEY=$(cat /data/state/master-key)
            export RESTFS_MASTER_KEY
        fi
        if [ -z "${RESTFS_ADMIN_TOKEN:-}" ]; then
            provision /data/state/admin-token
            RESTFS_ADMIN_TOKEN=$(cat /data/state/admin-token)
            export RESTFS_ADMIN_TOKEN
            echo "Console login token: docker compose exec restfs cat /data/state/admin-token"
        fi
        ;;
    mysql)
        : "${RESTFS_MASTER_KEY:?Set RESTFS_MASTER_KEY}"
        : "${RESTFS_ADMIN_TOKEN:?Set RESTFS_ADMIN_TOKEN}"
        : "${DB_HOST:?Set DB_HOST}"
        : "${DB_PASSWORD:?Set DB_PASSWORD}"
        # MySQL 模式默认由用户自行执行 deploy/sql/mysql.sql 建表；如需自动建表可显式设置 RESTFS_SQL_INIT_MODE=always
        case "${RESTFS_SQL_INIT_MODE:-never}" in
            never|always) export SPRING_SQL_INIT_MODE="${RESTFS_SQL_INIT_MODE:-never}" ;;
            *) echo "RESTFS_SQL_INIT_MODE must be never or always" >&2; exit 1 ;;
        esac
        ;;
    *)
        echo "RESTFS_DB_TYPE must be sqlite or mysql" >&2
        exit 1
        ;;
esac

exec java -Djava.io.tmpdir=/data/tmp -jar /opt/restfs/restfs.jar "$@"
