# syntax=docker/dockerfile:1
# TeamBrain web app, served by nginx, which also proxies /api to the core API.
#   docker build -t teambrain-web apps/web
# Runtime settings: OIDC_AUTHORITY, OIDC_CLIENT_ID (default teambrain-web), TEAMBRAIN_API_UPSTREAM,
# TEAMBRAIN_DNS_RESOLVER (Docker's embedded DNS by default; e.g. kube-dns's address elsewhere).

FROM node:24-alpine AS build
WORKDIR /src
COPY package.json package-lock.json ./
# behind a TLS-inspecting proxy: its CA as build secret "extra_ca" (PEM), for the build only
RUN --mount=type=cache,target=/root/.npm --mount=type=secret,id=extra_ca,required=false \
    if [ -s /run/secrets/extra_ca ]; then export NODE_EXTRA_CA_CERTS=/run/secrets/extra_ca; fi; \
    npm ci --no-audit --no-fund
COPY . .
RUN npm run build

FROM nginxinc/nginx-unprivileged:1.29-alpine
COPY --from=build /src/dist /usr/share/nginx/html
COPY docker/nginx.conf.template /etc/nginx/templates/default.conf.template
COPY --chmod=755 docker/15-teambrain-config.envsh /docker-entrypoint.d/15-teambrain-config.envsh
# only these are substituted, so nginx's own $variables stay intact
ENV NGINX_ENVSUBST_FILTER="^(TEAMBRAIN_API_UPSTREAM|TEAMBRAIN_DNS_RESOLVER|OIDC_ORIGIN)$" \
    TEAMBRAIN_API_UPSTREAM=http://core:8080 \
    TEAMBRAIN_DNS_RESOLVER=127.0.0.11
USER root
RUN chown -R nginx /usr/share/nginx/html
USER nginx
EXPOSE 8080
HEALTHCHECK --interval=15s --timeout=3s --retries=3 CMD wget -q -O /dev/null http://127.0.0.1:8080/healthz || exit 1
