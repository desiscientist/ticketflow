# syntax=docker/dockerfile:1.7
# One Dockerfile for every service: docker compose passes MODULE as a build arg.
# The build context is the repo root, so the parent pom.xml is available.

# ---- Stage 1: build the jar (Maven + full JDK; thrown away afterwards) ----
FROM maven:3.9-eclipse-temurin-21 AS build
ARG MODULE
WORKDIR /workspace
COPY . .
# The cache mount keeps ~/.m2 between builds, so dependencies download once.
# sharing=locked: Compose builds 5 images in parallel, and Maven's local repo
# is not safe for concurrent writers.
RUN --mount=type=cache,target=/root/.m2,sharing=locked \
    mvn -B -ntp -pl ${MODULE} -am package -DskipTests

# ---- Stage 2: small runtime image (JRE only, non-root user) ----
FROM eclipse-temurin:21-jre
ARG MODULE
# curl is only for the container health check.
RUN apt-get update \
 && apt-get install -y --no-install-recommends curl \
 && rm -rf /var/lib/apt/lists/* \
 && useradd --system --uid 1001 --no-create-home app
WORKDIR /app
COPY --from=build /workspace/${MODULE}/target/${MODULE}.jar app.jar
USER app
# Size the heap from the container memory limit, and die fast on OOM so Docker restarts us.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
