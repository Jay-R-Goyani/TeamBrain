# syntax=docker/dockerfile:1
# TeamBrain core API. Build from the repo root:
#   docker build -f apps/core/Dockerfile -t teambrain-core apps/core
# Configuration comes only from environment variables (see docs/operations/deployment.md).

# the Gradle image ships the distribution: the build only fetches Maven dependencies (the wrapper
# would download Gradle itself, which some networks block)
FROM gradle:9.9-jdk25 AS build
WORKDIR /src
# behind a TLS-inspecting proxy, its CA (build secret "extra_ca", PEM) is trusted for the build only;
# it is never copied into the image
RUN --mount=type=secret,id=extra_ca,required=false \
    if [ -s /run/secrets/extra_ca ]; then \
      csplit -s -z -f /tmp/ca- /run/secrets/extra_ca '/-----BEGIN CERTIFICATE-----/' '{*}' && \
      for c in /tmp/ca-*; do keytool -importcert -noprompt -cacerts -storepass changeit -alias "extra-$(basename $c)" -file "$c" >/dev/null; done; \
    fi
# dependencies first, so source changes don't re-download them
COPY settings.gradle.kts build.gradle.kts ./
RUN --mount=type=cache,target=/home/gradle/.gradle gradle --no-daemon -q dependencies > /dev/null
COPY src/main src/main
RUN --mount=type=cache,target=/home/gradle/.gradle gradle --no-daemon -q bootJar \
    && cp build/libs/core-*.jar /app.jar \
    && java -Djarmode=tools -jar /app.jar extract --layers --launcher --destination /layers

FROM eclipse-temurin:25-jre
# Tesseract for scanned PDFs and images (teambrain.indexing.ocr); more languages: tesseract-ocr-<lang>
RUN apt-get update \
    && apt-get install -y --no-install-recommends tesseract-ocr tesseract-ocr-eng \
    && rm -rf /var/lib/apt/lists/*
RUN groupadd --system --gid 10001 teambrain && useradd --system --uid 10001 --gid teambrain teambrain
WORKDIR /app
# layered: libraries change rarely, the application layer every release
COPY --from=build /layers/dependencies/ ./
COPY --from=build /layers/spring-boot-loader/ ./
COPY --from=build /layers/snapshot-dependencies/ ./
COPY --from=build /layers/application/ ./
USER teambrain
ENV TEAMBRAIN_ENV_FILE=none \
    SERVER_ADDRESS=0.0.0.0 \
    SPRING_PROFILES_ACTIVE=prod \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
# 8080 API, 8081 management (health, metrics); publish only 8080
EXPOSE 8080 8081
HEALTHCHECK --interval=15s --timeout=5s --start-period=90s --retries=5 \
    CMD bash -c 'exec 3<>/dev/tcp/127.0.0.1/8081 && printf "GET /actuator/health/readiness HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n" >&3 && grep -q "\"UP\"" <&3'
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
