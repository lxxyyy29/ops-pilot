# syntax=docker/dockerfile:1
# ============================================================
# OpsPilot Backend 多阶段构建 Dockerfile
# 在仓库根目录执行：docker build -f opspilot-bootstrap/Dockerfile -t opspilot-backend:0.1.0 .
# ============================================================
FROM maven:3.9-eclipse-temurin-17 AS builder
WORKDIR /build

COPY pom.xml .
COPY opspilot-common/pom.xml opspilot-common/
COPY opspilot-alert/pom.xml opspilot-alert/
COPY opspilot-rag/pom.xml opspilot-rag/
COPY opspilot-gov/pom.xml opspilot-gov/
COPY opspilot-agent/pom.xml opspilot-agent/
COPY opspilot-bootstrap/pom.xml opspilot-bootstrap/

COPY opspilot-common opspilot-common
COPY opspilot-alert opspilot-alert
COPY opspilot-rag opspilot-rag
COPY opspilot-gov opspilot-gov
COPY opspilot-agent opspilot-agent
COPY opspilot-bootstrap opspilot-bootstrap
# 复用 BuildKit Maven 缓存卷，避免升版或改 pom 触发全量重拉（含无用的 site 插件依赖）
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -pl opspilot-bootstrap -am clean package -DskipTests

FROM eclipse-temurin:17-jre-alpine AS runtime
RUN apk add --no-cache git ca-certificates && \
    addgroup -S opspilot && adduser -S opspilot -G opspilot && \
    mkdir -p /var/lib/opspilot/git-sandbox /workspace/targets && \
    chown -R opspilot:opspilot /var/lib/opspilot /workspace/targets

WORKDIR /app
COPY --from=builder /build/opspilot-bootstrap/target/opspilot-bootstrap-*.jar /app/app.jar
USER opspilot

ENV JAVA_OPTS="-Xms256m -Xmx512m -XX:+UseG1GC" \
    SPRING_PROFILES_ACTIVE="docker"
EXPOSE 8080

HEALTHCHECK --interval=15s --timeout=5s --retries=5 \
    CMD wget -qO- http://127.0.0.1:8080/actuator/health | grep -q '"UP"' || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
