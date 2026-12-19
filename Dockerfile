# syntax=docker/dockerfile:1

# ==============================================================================
# Stage 1: Build Spring Boot executable JAR and extract layered contents
# ==============================================================================
FROM eclipse-temurin:27-jdk-alpine AS builder
WORKDIR /build

# Copy Maven Wrapper and POM first to maximize Docker layer caching
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
RUN sed -i 's/\r$//' mvnw && chmod +x mvnw && ./mvnw -B dependency:go-offline

# Copy application sources and package JAR
COPY src/ src/
RUN ./mvnw -B clean package -DskipTests \
    && APP_JAR="$(find target -maxdepth 1 -type f -name '*.jar' ! -name '*.original' | head -n 1)" \
    && java -Djarmode=tools -jar "${APP_JAR}" extract --layers --launcher --destination /build/extracted

# ==============================================================================
# Stage 2: Minimal hardened JRE 27 runtime with non-root user and healthcheck
# ==============================================================================
FROM eclipse-temurin:27-jre-alpine AS runtime
WORKDIR /app

# Create dedicated non-root system group and user
RUN addgroup -S -g 10001 travelapi \
    && adduser -S -u 10001 -G travelapi -H -D -s /sbin/nologin travelapi \
    && chown -R travelapi:travelapi /app

# Copy extracted Spring Boot layers in order from least to most frequently changed
COPY --from=builder --chown=travelapi:travelapi /build/extracted/dependencies/ ./
COPY --from=builder --chown=travelapi:travelapi /build/extracted/spring-boot-loader/ ./
COPY --from=builder --chown=travelapi:travelapi /build/extracted/snapshot-dependencies/ ./
COPY --from=builder --chown=travelapi:travelapi /build/extracted/application/ ./
COPY --chown=travelapi:travelapi mapping.json /app/mapping.json
COPY --chown=travelapi:travelapi --chmod=0755 shard-migrate.sh /app/shard-migrate.sh

ENV SERVER_PORT=4567 \
    JAVA_OPTS="-XX:+UseContainerSupport -XX:InitialRAMPercentage=25.0 -XX:MaxRAMPercentage=75.0 -XX:+ExitOnOutOfMemoryError"

USER travelapi:travelapi

EXPOSE 4567

HEALTHCHECK --interval=15s --timeout=5s --start-period=30s --retries=5 \
    CMD wget --no-verbose --tries=1 -O - "http://127.0.0.1:${SERVER_PORT:-4567}/health" | grep -q '"status":"healthy"' || exit 1

ENTRYPOINT ["sh", "-c", "exec java ${JAVA_OPTS} org.springframework.boot.loader.launch.JarLauncher"]
