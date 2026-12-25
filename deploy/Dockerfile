# syntax=docker/dockerfile:1
# 多阶段一体化轻量镜像：构建 restfs-console 前端与 restfs-server 后端，并将控制台打包进单个 JAR。

# ── Stage 1: 构建前端控制台 (restfs-console) ────────────────────────────────────
FROM --platform=$BUILDPLATFORM node:22-alpine AS console-builder
WORKDIR /src
COPY package*.json ./
COPY restfs-console/package.json restfs-console/
COPY restfs-sdk-js/package.json restfs-sdk-js/
RUN --mount=type=cache,target=/root/.npm npm ci --no-audit --no-fund
COPY restfs-console/index.html restfs-console/tsconfig.json restfs-console/vite.config.ts restfs-console/
COPY restfs-console/src/ restfs-console/src/
COPY restfs-console/public/ restfs-console/public/
COPY restfs-sdk-js/tsconfig.json restfs-sdk-js/
COPY restfs-sdk-js/src/ restfs-sdk-js/src/
RUN npm run build

# ── Stage 2: 构建后端服务 (restfs-server + 内嵌 console) ────────────────────────
FROM --platform=$BUILDPLATFORM maven:3.9-eclipse-temurin-21-alpine AS server-builder
WORKDIR /src/restfs-server
COPY restfs-server/pom.xml restfs-server/LICENSE ./
COPY restfs-server/src/main/ src/main/
COPY --from=console-builder /src/restfs-console/dist/ /src/restfs-console/dist/
RUN --mount=type=cache,target=/root/.m2 mvn -B -Pconsole -DskipTests package \
 && cp target/*.jar /restfs.jar

# ── Stage 3: 轻量运行时镜像 (JRE 21 Alpine) ─────────────────────────────────────
FROM eclipse-temurin:21-jre-alpine AS runtime
RUN mkdir -p /data/objects /data/tmp /data/state /etc/restfs /opt/restfs \
 && chown -R 10001:10001 /data

WORKDIR /opt/restfs
ENV TZ=UTC \
    SPRING_PROFILES_ACTIVE=prod \
    RESTFS_BIND=0.0.0.0 \
    RESTFS_ROOT=/data/objects \
    RESTFS_SQLITE_PATH=/data/state/restfs.db \
    RESTFS_CONSOLE_SECURE_COOKIE=false \
    SPRING_CONFIG_ADDITIONAL_LOCATION=optional:file:/etc/restfs/ \
    JAVA_TOOL_OPTIONS="-Djava.awt.headless=true -XX:MaxRAMPercentage=65 -XX:+ExitOnOutOfMemoryError"

COPY --from=server-builder /restfs.jar /opt/restfs/restfs.jar
COPY --chmod=755 <<'EOF' /opt/restfs/start
#!/bin/sh
set -eu
umask 077

# 未显式指定 RESTFS_DB_TYPE 时：配置了 DB_HOST 或 DB_PASSWORD 则启用 MySQL，否则默认 SQLite。
if [ -z "${RESTFS_DB_TYPE:-}" ]; then
    if [ -n "${DB_HOST:-}" ] || [ -n "${DB_PASSWORD:-}" ]; then
        RESTFS_DB_TYPE=mysql
    else
        RESTFS_DB_TYPE=sqlite
    fi
fi
export RESTFS_DB_TYPE

case "$RESTFS_DB_TYPE" in
    sqlite)
        # 仅在首次启动时自动生成缺失密钥，严禁覆盖已有主密钥导致历史密文无法解密。
        provision() {
            if [ ! -e "$1" ]; then
                tmp=$(mktemp /data/state/.secret.XXXXXX)
                head -c 32 /dev/urandom | base64 | tr '/+' '_-' | tr -d '=' > "$tmp"
                test "$(wc -c < "$tmp")" -eq 44
                ln "$tmp" "$1" || test -f "$1"
                rm -f "$tmp"
            fi
            test "$(wc -c < "$1")" -eq 44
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
        export SPRING_SQL_INIT_MODE="${RESTFS_SQL_INIT_MODE:-never}"
        ;;
    *)
        echo "RESTFS_DB_TYPE must be sqlite or mysql" >&2
        exit 1
        ;;
esac

exec java -Djava.io.tmpdir=/data/tmp -jar /opt/restfs/restfs.jar "$@"
EOF

USER 10001:10001
EXPOSE 7378
HEALTHCHECK --start-period=90s --interval=20s --timeout=5s \
  CMD wget -qO- "http://127.0.0.1:${SERVER_PORT:-7378}/actuator/health/readiness" > /dev/null || exit 1
ENTRYPOINT ["/opt/restfs/start"]
