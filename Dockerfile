# Build stage: compile with the Gradle wrapper (no host toolchain needed).
# The output is plain JVM jars, the same for every CPU, so it always runs on the builder's own
# platform: Gradle under QEMU emulation (arm64 on an amd64 runner) takes over 30 minutes.
FROM --platform=$BUILDPLATFORM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
# Download Gradle and dependencies in their own layer so code changes rebuild fast.
RUN ./gradlew --no-daemon -q dependencies > /dev/null
COPY schema schema
COPY src src
# Gradle-cache jars can be owner-only; the runtime user must be able to read them.
RUN ./gradlew --no-daemon -q installDist -x test && chmod -R a+rX build/install

# Runtime stage: JRE only, non-root, one writable volume.
# The full Temurin JRE includes java.desktop (ImageIO/AWT) for photo thumbnails; bin/garage-server
# passes -Djava.awt.headless=true (build.gradle.kts), so no display or fonts are needed.
# Defaults to uid 10001, but any uid/gid works (TrueNAS uses 568:568) as long as it can write /data:
# the app writes only under GARAGE_DATA_DIR (temp files in /data/tmp), never to the root filesystem.
FROM eclipse-temurin:21-jre
LABEL org.opencontainers.image.title="Vectura Garage Server" \
      org.opencontainers.image.description="Self-hosted web dashboard for the Vectura Garage Android app" \
      org.opencontainers.image.source="https://github.com/fearmikey/Vectura-Garage-Server" \
      org.opencontainers.image.licenses="MIT"
RUN groupadd --system --gid 10001 garage \
 && useradd --system --uid 10001 --gid 10001 --home-dir /data --no-create-home garage \
 && mkdir -p /data && chown 10001:10001 /data
COPY --from=build /src/build/install/garage-server /app
ENV GARAGE_DATA_DIR=/data \
    GARAGE_PORT=8080 \
    JAVA_OPTS="-XX:MaxRAMPercentage=75 -Djava.io.tmpdir=/data/tmp -Dorg.sqlite.tmpdir=/data/tmp"
USER 10001:10001
VOLUME /data
EXPOSE 8080
# curl ships with the temurin base image. Shell form so $GARAGE_PORT is expanded at run time.
HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
    CMD curl -fsS -o /dev/null "http://127.0.0.1:${GARAGE_PORT:-8080}/healthz" || exit 1
# Create the temp dir before the JVM starts (it is inside the /data volume).
ENTRYPOINT ["/bin/sh", "-c", "mkdir -p /data/tmp && exec /app/bin/garage-server"]
