# syntax=docker/dockerfile:1

# ---------- Build stage ----------
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /workspace

# Cache dependencies first
COPY pom.xml .
RUN mvn -B -q dependency:go-offline

# Build the CLI (skip tests/static-analysis here; the suite gates `mvn verify` separately)
COPY src ./src
RUN mvn -B -q clean package -DskipTests

# ---------- Runtime stage ----------
FROM eclipse-temurin:21-jre AS runtime
WORKDIR /app

# Non-root runtime user. Scenario outputs are written under /app/docs/scenarios — bind-mount that
# path to persist artifacts/audit/metrics on the host.
RUN groupadd --system app && useradd --system --gid app app \
    && mkdir -p /app/docs/scenarios \
    && chown -R app:app /app/docs

COPY --from=build /workspace/target/*.jar app.jar
USER app

# No CMD: the scenario name is supplied at `docker compose run` time, e.g. `... orchestrator greenfield`.
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
