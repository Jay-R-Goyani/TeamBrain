# syntax=docker/dockerfile:1
# TeamBrain sensitive-data worker. Build:
#   docker build -t teambrain/sensitive-data workers/sensitive-data
# Configuration comes only from environment variables (see workers/sensitive-data/README.md).

FROM ghcr.io/astral-sh/uv:0.11.5 AS uv

FROM python:3.13-slim AS build
COPY --from=uv /uv /usr/local/bin/uv
WORKDIR /app
ENV UV_COMPILE_BYTECODE=1 UV_LINK_MODE=copy UV_PYTHON_DOWNLOADS=never UV_PYTHON=/usr/local/bin/python3
# behind a TLS-inspecting proxy, its CA (build secret "extra_ca", PEM) is trusted for the build only
# dependencies first (confluent-kafka's wheel bundles librdkafka), so code changes don't re-install them
COPY pyproject.toml uv.lock ./
RUN --mount=type=secret,id=extra_ca,required=false --mount=type=cache,target=/root/.cache/uv \
    if [ -s /run/secrets/extra_ca ]; then export SSL_CERT_FILE=/run/secrets/extra_ca; fi; \
    uv sync --frozen --no-dev --no-install-project
COPY src ./src
RUN --mount=type=cache,target=/root/.cache/uv uv sync --frozen --no-dev --no-editable

FROM python:3.13-slim
RUN groupadd --system --gid 10001 teambrain && useradd --system --uid 10001 --gid teambrain teambrain
COPY --from=build /app/.venv /app/.venv
ENV PATH=/app/.venv/bin:$PATH \
    PYTHONUNBUFFERED=1
USER teambrain
# SIGTERM: finish the current document, commit finished offsets, leave the group
STOPSIGNAL SIGTERM
ENTRYPOINT ["sensitive-data"]
