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
COPY deploy/sql/schema.sql /src/deploy/sql/schema.sql
COPY restfs-server/src/main/ src/main/
COPY --from=web /src/restfs-console/dist/ /src/restfs-console/dist/
RUN --mount=type=cache,target=/root/.m2 mvn -B -Pconsole -DskipTests package && cp target/*.jar /full.jar

FROM eclipse-temurin:21-jre-jammy AS runtime
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/* \
 && mkdir -p /data/objects /data/tmp /etc/restfs /opt/restfs && chown -R 10001:10001 /data
WORKDIR /opt/restfs
ENV TZ=UTC SPRING_PROFILES_ACTIVE=prod RESTFS_BIND=0.0.0.0 RESTFS_ROOT=/data/objects \
    SPRING_CONFIG_ADDITIONAL_LOCATION=optional:file:/etc/restfs/ \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=65 -XX:+ExitOnOutOfMemoryError"
USER 10001:10001
EXPOSE 9097
HEALTHCHECK --start-period=90s --interval=20s --timeout=5s CMD curl -fsS http://127.0.0.1:${SERVER_PORT:-9097}/actuator/health/readiness || exit 1
ENTRYPOINT ["java","-Djava.io.tmpdir=/data/tmp","-jar","/opt/restfs/restfs.jar"]

COPY --from=java /full.jar restfs.jar
