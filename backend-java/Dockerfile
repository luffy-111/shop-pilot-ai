# syntax=docker/dockerfile:1.7
# ShopPilot AI Java 后端多阶段构建。
# 构建阶段使用 Maven 3.9.15 + JDK 17；运行阶段仅保留 JRE 和非 root 用户。
FROM --platform=$BUILDPLATFORM maven:3.9.15-eclipse-temurin-17 AS build

WORKDIR /workspace

# 先复制依赖描述，利用 Docker 层缓存；不读取任何真实密钥。
COPY pom.xml ./
RUN mvn -B -ntp -Dmaven.test.skip=true dependency:go-offline

COPY src ./src
RUN mvn -B -ntp -Dmaven.test.skip=true package

FROM eclipse-temurin:17.0.18_8-jre-noble

# 健康检查需要 curl；运行镜像不包含构建工具。
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system --gid 10001 shoppilot \
    && useradd --system --uid 10001 --gid shoppilot --home-dir /app --shell /usr/sbin/nologin shoppilot

WORKDIR /app
COPY --from=build --chown=shoppilot:shoppilot /workspace/target/backend-java-0.0.1-SNAPSHOT.jar /app/app.jar

USER shoppilot
EXPOSE 8080

# 使用 application.properties 已开放的 Actuator health，不虚构路径。
HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
    CMD curl -fsS http://127.0.0.1:8080/actuator/health | grep -q '"status":"UP"'

# Spring Boot 负责处理 SIGTERM；配合 Compose 的 stop_grace_period 完成优雅关闭。
ENTRYPOINT ["java", \
    "-XX:MaxRAMPercentage=75.0", \
    "-XX:InitialRAMPercentage=25.0", \
    "-XX:+ExitOnOutOfMemoryError", \
    "-Djava.security.egd=file:/dev/./urandom", \
    "-Djdk.httpclient.disableRetryConnect=true", \
    "-Djdk.httpclient.enableAllMethodRetry=false", \
    "-jar", "/app/app.jar"]