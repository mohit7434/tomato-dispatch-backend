# syntax=docker/dockerfile:1
ARG JAVA_VERSION=25

# ---------- Stage 1: Build ----------
FROM maven:3.9-eclipse-temurin-${JAVA_VERSION} AS build
WORKDIR /app

# Route Maven Central requests through Google's public GCS mirror to avoid 429 blocks on Render
RUN mkdir -p /root/.m2 && printf '%s\n' \
    '<settings><mirrors><mirror>' \
    '<id>google-maven-central</id>' \
    '<name>Google Maven Central mirror</name>' \
    '<url>https://maven-central.storage-download.googleapis.com/maven2/</url>' \
    '<mirrorOf>central</mirrorOf>' \
    '</mirror></mirrors></settings>' \
    > /root/.m2/settings.xml

COPY pom.xml ./
COPY src/ src/
RUN mvn -B -DskipTests -s /root/.m2/settings.xml package \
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
