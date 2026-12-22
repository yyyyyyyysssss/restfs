# syntax=docker/dockerfile:1
FROM --platform=$BUILDPLATFORM node:22-bookworm-slim AS web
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

FROM --platform=$BUILDPLATFORM maven:3.9-eclipse-temurin-21 AS java
WORKDIR /src/restfs-server
COPY restfs-server/pom.xml restfs-server/LICENSE ./
COPY restfs-server/src/main/ src/main/
COPY --from=web /src/restfs-console/dist/ /src/restfs-console/dist/
RUN --mount=type=cache,target=/root/.m2 mvn -B -Pconsole -DskipTests package && cp target/*.jar /full.jar

FROM eclipse-temurin:21-jre-jammy AS runtime
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/* \
 && mkdir -p /data/objects /data/tmp /data/state /etc/restfs /opt/restfs && chown -R 10001:10001 /data
WORKDIR /opt/restfs
ENV TZ=UTC SPRING_PROFILES_ACTIVE=prod RESTFS_BIND=0.0.0.0 RESTFS_ROOT=/data/objects \
    SPRING_CONFIG_ADDITIONAL_LOCATION=optional:file:/etc/restfs/ \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=65 -XX:+ExitOnOutOfMemoryError"
ENV RESTFS_SQLITE_PATH=/data/state/restfs.db RESTFS_CONSOLE_SECURE_COOKIE=false
COPY --from=java /full.jar restfs.jar
COPY --chmod=755 <<'EOF' /opt/restfs/start
#!/bin/sh
set -eu
umask 077

# Existing MySQL installations with DB_HOST keep using MySQL.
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
        # Only provision missing secrets on first boot. Never replace a lost encryption key.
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
        : "${DB_PASSWORD:?Set DB_PASSWORD}"
        export DB_HOST="${DB_HOST:-mysql:3306}"
        ;;
    *) echo "RESTFS_DB_TYPE must be sqlite or mysql" >&2; exit 1 ;;
esac
exec java -Djava.io.tmpdir=/data/tmp -jar /opt/restfs/restfs.jar "$@"
EOF
USER 10001:10001
EXPOSE 9097
HEALTHCHECK --start-period=90s --interval=20s --timeout=5s CMD curl -fsS http://127.0.0.1:${SERVER_PORT:-9097}/actuator/health/readiness || exit 1
ENTRYPOINT ["/opt/restfs/start"]
