# syntax=docker/dockerfile:1
ARG JAVA_VERSION=25

# ---------- Stage 1: Build ----------
FROM eclipse-temurin:${JAVA_VERSION}-jdk AS build
WORKDIR /app

# Copy Maven wrapper and pom first so dependencies stay cached across source edits
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
RUN sed -i 's/\r$//' mvnw && chmod +x mvnw
RUN ./mvnw -B -DskipTests dependency:go-offline

# Copy source and build the fat JAR (exclude *.original)
COPY src/ src/
RUN ./mvnw -B -DskipTests package \
    && find target -maxdepth 1 -type f -name '*.jar' ! -name '*.original' -exec cp {} /app/app.jar \;

# ---------- Stage 2: Runtime ----------
FROM eclipse-temurin:${JAVA_VERSION}-jre AS runtime
WORKDIR /app

RUN groupadd --system app \
    && useradd --system --gid app --home-dir /app --no-create-home app

COPY --from=build --chown=app:app /app/app.jar /app/app.jar
USER app

# Cloud hosts typically inject PORT; defaults to 8080 locally
ENV PORT=8080
EXPOSE 8080

# Configure HTTP health check on /actuator/health in your cloud host (e.g., Render)
# so readiness verifies Spring MVC, PostgreSQL, and Redis together.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=65.0", "-Djava.security.egd=file:/dev/./urandom", "-jar", "/app/app.jar"]
