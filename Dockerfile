# syntax=docker/dockerfile:1
#
# Multi-stage build: stage 1 has the full JDK and Maven and compiles the jar; stage 2 starts from a
# small JRE-only image and copies in just the result. Compilers, Maven and sources never ship.
#
#   docker build -t zerosum .

# ---------- Stage 1: build ----------
FROM eclipse-temurin:21-jdk-alpine AS build
WORKDIR /src

# Dependencies first: this layer is rebuilt only when pom.xml changes, not on every code edit.
# The cache mount keeps ~/.m2 between builds without putting it in the image.
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -q dependency:go-offline

COPY src/ src/
# Tests run in CI (they need Docker for Testcontainers), so skip compiling and running them here.
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -q -Dmaven.test.skip=true package \
 && java -Djarmode=tools -jar target/zerosum-*.jar extract --layers --destination /extracted \
 && mv /extracted/application/zerosum-*.jar /extracted/application/app.jar

# ---------- Stage 2: run ----------
FROM eclipse-temurin:21-jre-alpine

# A fixed, unprivileged user with no home: if the app is ever compromised, it is not root and cannot
# rewrite its own code (/app stays root-owned). Only the settlement folder is writable.
RUN addgroup -S -g 10001 zerosum \
 && adduser -S -D -H -u 10001 -G zerosum zerosum \
 && mkdir -p /app/settlement-files \
 && chown zerosum:zerosum /app/settlement-files
WORKDIR /app

# Spring Boot's layers, least-often-changed first, so a code change re-ships only the last small layer.
COPY --from=build /extracted/dependencies/ ./
COPY --from=build /extracted/spring-boot-loader/ ./
COPY --from=build /extracted/snapshot-dependencies/ ./
COPY --from=build /extracted/application/ ./

USER 10001:10001
EXPOSE 8080

# Size the heap from the container's memory limit; crash fast (and get restarted) on OutOfMemoryError.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError" \
    LEDGER_SETTLEMENT_DIR=/app/settlement-files

# Docker marks the container healthy only when Spring Boot's health endpoint says UP (database reachable).
HEALTHCHECK --interval=10s --timeout=3s --start-period=60s --retries=3 \
  CMD wget -qO- http://127.0.0.1:8080/actuator/health | grep -q '"status":"UP"' || exit 1

# Exec form: java is PID 1, so `docker stop` (SIGTERM) reaches it and Spring shuts down gracefully.
ENTRYPOINT ["java", "-jar", "app.jar"]
