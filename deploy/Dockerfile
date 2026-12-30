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
    RESTFS_BIND= \
    RESTFS_ROOT=/data/objects \
    RESTFS_LOG_DIRECTORY=/data/state/logs \
    RESTFS_SQLITE_PATH=/data/state/restfs.db \
    RESTFS_CONSOLE_SECURE_COOKIE=false \
    SPRING_CONFIG_ADDITIONAL_LOCATION=optional:file:/etc/restfs/ \
    JAVA_TOOL_OPTIONS="-Djava.awt.headless=true -XX:MaxRAMPercentage=65 -XX:+ExitOnOutOfMemoryError"

COPY --from=server-builder /restfs.jar /opt/restfs/restfs.jar
COPY --chmod=755 deploy/entrypoint.sh /opt/restfs/start

USER 10001:10001
EXPOSE 7378
HEALTHCHECK --start-period=90s --interval=20s --timeout=5s \
  CMD wget -Y off -qO- "http://127.0.0.1:${SERVER_PORT:-7378}/actuator/health/readiness" > /dev/null || wget -Y off -qO- "http://[::1]:${SERVER_PORT:-7378}/actuator/health/readiness" > /dev/null || exit 1
ENTRYPOINT ["/opt/restfs/start"]
