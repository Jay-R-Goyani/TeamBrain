.DEFAULT_GOAL := help
SHELL := /bin/sh

COMPOSE := docker compose --env-file .env -f infra/docker-compose.yml
GRADLE := cd apps/core && ./gradlew
INFRA_WAIT_TIMEOUT ?= 180

# Python 3.10+ for the Kayzen generator (Faker needs it). Override with PYTHON=...
PYTHON ?= $(shell for p in python3.13 python3.12 python3.11 python3.10 python3.14 python3; do \
	command -v $$p >/dev/null 2>&1 && $$p -c 'import sys; sys.exit(sys.version_info < (3, 10))' 2>/dev/null \
	&& { command -v $$p; break; }; done)
KAYZEN_VENV := kayzen/.venv
KAYZEN_PY := $(KAYZEN_VENV)/bin/python
KAYZEN_DATA := kayzen/generated/kayzen-technology
KAYZEN_SEED ?= 42
HANDBOOK_DIR := $(CURDIR)/.data/gitlab-handbook
# the handbook is GitLab's content, not Kayzen's: only added to the Kayzen workspace when asked for
INCLUDE_HANDBOOK ?= false
HANDBOOK_URL := https://gitlab.com/gitlab-com/content-sites/handbook.git
# one-off tasks run the app without the web server or scheduler, then exit
# the local profile is named explicitly: application.yaml's `spring.profiles.default: local` isn't taking
# effect (Spring Boot 4.1.3 starts on "default"), and ProductionGuard then refuses the dev settings
APP_TASK = $(GRADLE) -q bootRun --args="--spring.profiles.active=local --spring.main.web-application-type=none \
	--teambrain.connectors.scheduler.enabled=false --teambrain.kayzen.data-dir=$(CURDIR)/$(KAYZEN_DATA) $(1)"

# Placeholder targets fail loudly instead of pretending to work.
define not_implemented
	@echo "make $(1): not implemented yet (planned for $(2))." >&2
	@exit 1
endef

.PHONY: help up down seed ingest test eval require-env kayzen-venv kayzen-generate kayzen-test kayzen-verify \
        handbook-clone handbook-update admin-token connectors-test connectors-check test-live-connectors \
        permissions-test permissions-leak-test permissions-performance-test \
        indexing-test search-test answer-test graph-test agent-test evaluation evaluation-live evaluation-heldout evaluation-heldout-live web-install web-dev web-build web-test e2e docs-screenshots \
        search-performance-test reindex user-token \
        infra-up infra-down infra-ps infra-logs infra-check infra-config infra-reset \
        app-build app-test app-modules app-run app-check app-run-observed observability-up observability-down

help: ## Show this help
	@awk 'BEGIN {FS = ":.*## "} /^[a-zA-Z_-]+:.*## / {printf "  %-16s %s\n", $$1, $$2}' $(MAKEFILE_LIST)

require-env:
	@test -f .env || { echo "No .env found. Run: cp .env.example .env" >&2; exit 1; }

# Infrastructure

infra-config: require-env ## Validate .env and the compose file
	@$(COMPOSE) config --quiet && echo "Compose config OK."

infra-up: infra-config ## Start the stack and wait until everything is healthy
	$(COMPOSE) up --detach --wait --wait-timeout $(INFRA_WAIT_TIMEOUT)

infra-down: require-env ## Stop the stack (data is kept)
	$(COMPOSE) down

infra-ps: require-env ## Show containers, health and ports
	$(COMPOSE) ps --all

infra-logs: require-env ## Follow logs (SERVICE=postgres|redis|kafka|seaweedfs for one)
	$(COMPOSE) logs --follow --tail=100 $(SERVICE)

infra-check: ## Check every service actually works
	@./infra/scripts/check.sh

infra-reset: ## Delete ALL local infrastructure data (asks first)
	@./infra/scripts/reset.sh

up: infra-up ## Same as infra-up
down: infra-down ## Same as infra-down

# Core app

app-build: ## Compile, test and package apps/core
	$(GRADLE) build

app-test: ## Run apps/core tests (includes module checks)
	$(GRADLE) test

app-modules: ## Run only the Spring Modulith module tests
	$(GRADLE) test --tests 'com.teambrain.ModularityTests' --tests 'com.teambrain.ModuleBoundaryEnforcementTests'

app-run: ## Run apps/core on 127.0.0.1:8080
	$(GRADLE) bootRun --args="--spring.profiles.active=local"

app-run-observed: ## Run apps/core with metrics on 127.0.0.1:8081 and traces to the local Tempo
	$(GRADLE) bootRun --args="--spring.profiles.active=local,observability"

observability-up: ## Start Prometheus, Tempo and Grafana (http://localhost:13000)
	$(COMPOSE) --profile observability up --detach --wait --wait-timeout $(INFRA_WAIT_TIMEOUT) prometheus tempo grafana
	@echo "Grafana http://localhost:13000 · Prometheus http://localhost:19090 · OTLP http://localhost:14318"

observability-down: ## Stop Prometheus, Tempo and Grafana (data is kept)
	$(COMPOSE) --profile observability stop prometheus tempo grafana

app-check: ## Smoke-test a running apps/core
	@./apps/core/scripts/check.sh

# Kayzen Technology data

$(KAYZEN_PY): kayzen/requirements.txt kayzen/requirements-dev.txt
	@test -n "$(PYTHON)" || { echo "Need Python 3.10+ (set PYTHON=/path/to/python3)" >&2; exit 1; }
	$(PYTHON) -m venv $(KAYZEN_VENV)
	$(KAYZEN_PY) -m pip install -q -r kayzen/requirements-dev.txt
	@touch $(KAYZEN_PY)

kayzen-venv: $(KAYZEN_PY) ## Create the Python venv for the Kayzen generator

kayzen-generate: $(KAYZEN_PY) ## Generate the Kayzen dataset (deterministic, replaces previous output)
	cd kayzen && .venv/bin/python -m kayzen_gen generate --seed $(KAYZEN_SEED) --out generated/kayzen-technology --overwrite \
		$(if $(wildcard kayzen/local-people.json),--people local-people.json)

kayzen-test: $(KAYZEN_PY) ## Lint and test the Kayzen generator
	cd kayzen && .venv/bin/ruff check . && .venv/bin/ruff format --check . && .venv/bin/python -m pytest -q

kayzen-verify: require-env $(KAYZEN_PY) ## Check Postgres and Keycloak match the generated users/groups
	cd kayzen && .venv/bin/python -m kayzen_gen verify --data generated/kayzen-technology

seed: require-env kayzen-generate ## Generate Kayzen data, load users/groups into Postgres and Keycloak
	$(call APP_TASK,--teambrain.task=seed)
	cd kayzen && .venv/bin/python -m kayzen_gen keycloak-sync --data generated/kayzen-technology
	cd kayzen && .venv/bin/python -m kayzen_gen verify --data generated/kayzen-technology

# MCP server (apps/mcp-server; needs uv)

MCP := cd apps/mcp-server && uv run --locked

.PHONY: mcp-test mcp-run mcp-login

mcp-test: ## Lint and test the MCP server (no network, no Docker)
	$(MCP) ruff check . && uv run --locked ruff format --check . && uv run --locked python -m pytest -q

mcp-run: ## Run the MCP server on stdio, as an MCP client starts it (TEAMBRAIN_TOKEN=... skips login)
	$(MCP) teambrain-mcp

mcp-login: ## Sign in to TeamBrain for the MCP server (device code; saves a refresh token for your user)
	$(MCP) teambrain-mcp login

# Python workers (uv manages each worker's Python and venv: https://docs.astral.sh/uv/)

WORKER := cd workers/sensitive-data &&
REQUIRE_UV = @command -v uv >/dev/null 2>&1 || { echo "Need uv: https://docs.astral.sh/uv/getting-started/installation/" >&2; exit 1; }

.PHONY: worker-test worker-run worker-up worker-down

worker-test: ## Lint and test the sensitive-data worker
	$(REQUIRE_UV)
	$(WORKER) uv run ruff check . && uv run ruff format --check . && uv run pytest -q

worker-run: require-env ## Run the sensitive-data worker on this machine (local Kafka/Keycloak, core on :8080)
	$(REQUIRE_UV)
	$(WORKER) TEAMBRAIN_ENV_FILE=$(CURDIR)/.env uv run sensitive-data

worker-up: infra-config ## Start the sensitive-data worker in Docker (profile "workers"; core on the host)
	$(COMPOSE) --profile workers up --detach --build sensitive-data

worker-down: require-env ## Stop the sensitive-data worker container
	$(COMPOSE) --profile workers stop sensitive-data

# Documents

handbook-clone: ## Clone the public GitLab handbook into .data/ (~150 MB, pages only)
	@if [ -d "$(HANDBOOK_DIR)/.git" ]; then \
		echo "Already cloned at $(HANDBOOK_DIR); use 'make handbook-update' to pull changes."; \
	else \
		git clone --filter=blob:none --sparse --single-branch --branch main $(HANDBOOK_URL) $(HANDBOOK_DIR) && \
		git -C $(HANDBOOK_DIR) sparse-checkout set content/handbook; \
	fi

handbook-update: ## Pull the latest handbook changes into the local clone
	git -C $(HANDBOOK_DIR) pull --ff-only

ingest: require-env ## Register the Kayzen connector and sync it once (INCLUDE_HANDBOOK=true adds the cloned handbook)
	$(call APP_TASK,--teambrain.task=ingest --teambrain.handbook.repo-path=$(HANDBOOK_DIR) --teambrain.ingest.include-handbook=$(INCLUDE_HANDBOOK))

# Connectors

admin-token: require-env ## Print an admin API token from Keycloak (client teambrain-admin-cli)
	@./apps/core/scripts/admin-token.sh

connectors-test: ## Run the connector tests (fake Google/Atlassian/Slack APIs, no network)
	$(GRADLE) test --tests 'com.teambrain.connectors.*' --tests 'com.teambrain.admin.*' --tests 'com.teambrain.identity.*'

connectors-check: require-env ## Check every connector of the running app: authorized, last sync OK
	@./apps/core/scripts/connectors-check.sh

test-live-connectors: ## Opt-in tests against real accounts (set TB_LIVE_* vars; see docs/connectors/README.md)
	$(GRADLE) liveTest

permissions-test: kayzen-generate ## Permission tests: principals, cache, filters, late checks, Kayzen truth oracle, leak suite
	$(GRADLE) test --tests 'com.teambrain.permissions.*' --tests '*SourcePermissionCheckTests' \
		--tests '*RevocationFreshnessTests' --tests '*PermissionAdminApiTests'
	@cat apps/core/build/reports/permission-leak-summary.txt apps/core/build/reports/revocation-freshness.txt 2>/dev/null || true

permissions-leak-test: ## Randomized permission leak suite only (jqwik, >= 10,000 checks vs an independent oracle)
	$(GRADLE) test --tests '*PermissionLeakPropertyTests'
	@cat apps/core/build/reports/permission-leak-summary.txt

permissions-performance-test: ## Measure principalsOf / visibleDocuments latency (report: apps/core/build/reports)
	$(GRADLE) performanceTest

test: kayzen-generate app-test kayzen-test worker-test web-test ## Run all tests (Java, Python, web unit tests)

eval: evaluation ## Alias for make evaluation

# M4: indexing, search, answers, web app

WEB := cd apps/web &&

indexing-test: ## Extraction, chunking, embeddings and the indexing pipeline
	$(GRADLE) test --tests 'com.teambrain.indexing.*'

search-test: ## Permission-aware hybrid search: security, relevance, filters, previews, HTTP contract
	$(GRADLE) test --tests 'com.teambrain.search.*'

answer-test: ## Grounded answers: citations, prompt injection, conversations, revocation
	$(GRADLE) test --tests 'com.teambrain.answers.*'

graph-test: kayzen-generate ## Knowledge graph: extraction, evidence, permissions, Kayzen truth, exploration
	$(GRADLE) test --tests 'com.teambrain.graph.*'

agent-test: ## Agents and approved actions: planner, tools, limits, cancellation, injection, approvals, audit
	$(GRADLE) test --tests 'com.teambrain.agents.*'

evaluation: kayzen-generate ## Search/answer evaluation, deterministic models (report: evals/results/<run>/report.md)
	$(GRADLE) evaluation

evaluation-live: kayzen-generate ## Same with local models via Ollama (nomic-embed-text + TB_EVAL_LLM_MODEL)
	cd apps/core && TB_EVAL_EMBEDDINGS=ollama TB_EVAL_LLM=ollama ./gradlew evaluation

# held-out set on the real GitLab handbook: measurement only, no floors, never tuned against (evals/datasets/gitlab-handbook-heldout-v1)
HELDOUT = cd apps/core && HANDBOOK_REPO_PATH=$(HANDBOOK_DIR) TB_REQUIRE_HANDBOOK=true

evaluation-heldout: ## Held-out eval on the real GitLab handbook, deterministic models (needs make handbook-clone)
	$(HELDOUT) ./gradlew evaluationHeldout

evaluation-heldout-live: ## Same with Ollama (nomic-embed-text + TB_EVAL_LLM_MODEL); TB_HELDOUT_SECTIONS=a,b for a subset
	$(HELDOUT) TB_EVAL_EMBEDDINGS=ollama TB_EVAL_LLM=ollama ./gradlew evaluationHeldout

search-performance-test: ## Keyword/vector/hybrid/permission-filter latency (report: apps/core/build/reports)
	$(GRADLE) performanceTest --tests '*SearchPerformanceTests'

reindex: require-env ## Re-index every document of a tenant (TENANT=kayzen) in the running app
	@curl -fsS -X POST -H "Authorization: Bearer $$(apps/core/scripts/admin-token.sh)" \
		"http://127.0.0.1:$${SERVER_PORT:-8080}/api/v1/admin/indexing/reindex?tenant=$${TENANT:-kayzen}"; echo

user-token: require-env ## Print an access token for an Kayzen user (USER_EMAIL=...; needs TEAMBRAIN_DEMO_PASSWORD)
	@apps/core/scripts/user-token.sh "$${USER_EMAIL:?set USER_EMAIL=someone@kayzen.tech}"

web-install: ## Install the web app's dependencies
	$(WEB) npm ci

web-dev: ## Run the web app on http://localhost:5173 (API proxied to TEAMBRAIN_API, default :8080)
	$(WEB) npm run dev

web-build: ## Type-check, lint and build the web app
	$(WEB) npm run typecheck && npm run lint && npm run build

web-test: ## Web unit tests (vitest)
	$(WEB) npm test

e2e: require-env ## Browser end-to-end tests against the running stack (make up, make app-run, make web-dev)
	$(WEB) TB_E2E_PASSWORD="$$(grep -E '^TEAMBRAIN_DEMO_PASSWORD=' ../../.env | cut -d= -f2-)" npx playwright test

docs-screenshots: require-env ## README screenshots from the running stack into docs/images (TB_E2E_ADMIN_USER for the trace view)
	$(WEB) TB_E2E_PASSWORD="$$(grep -E '^TEAMBRAIN_DEMO_PASSWORD=' ../../.env | cut -d= -f2-)" npx playwright test -c playwright.screenshots.config.ts

# Staging / single-host deployment (infra/deploy; docs/operations/deployment.md)

DEPLOY := docker compose -f infra/deploy/docker-compose.yml --env-file infra/deploy/.env

.PHONY: deploy-build deploy-up deploy-down deploy-smoke deploy-seed deploy-backup deploy-restore load-test evaluation-kayzen

deploy-build: ## Build the core and web images (EXTRA_CA_CERT=pem behind a TLS-inspecting proxy)
	$(DEPLOY) build

deploy-up: ## Start the deployment stack and wait until healthy
	$(DEPLOY) up -d --wait --wait-timeout 400

deploy-down: ## Stop the deployment stack (volumes kept)
	$(DEPLOY) down

deploy-smoke: ## Check a running deployment end to end
	./infra/deploy/scripts/smoke.sh

deploy-seed: kayzen-generate ## Load (or reset) the Kayzen demo company in the deployment
	./infra/deploy/scripts/seed-demo.sh

deploy-backup: ## Back up both databases and the document store (BACKUP_DIR=...)
	./infra/deploy/scripts/backup.sh

deploy-restore: ## Restore a backup: make deploy-restore BACKUP=backups/<timestamp> (destructive)
	./infra/deploy/scripts/restore.sh "$(BACKUP)" --yes

load-test: require-env ## Latency/throughput of the running local app (ANSWERS=true adds LLM scenarios)
	python3 evals/load/load_test.py --password "$$(grep -E '^TEAMBRAIN_DEMO_PASSWORD=' .env | cut -d= -f2-)" \
		$(if $(filter true,$(ANSWERS)),--answers)

evaluation-kayzen: kayzen-generate ## Product evaluation on the Kayzen company only (TB_EVAL_LLM=ollama for the local model)
	$(GRADLE) evaluation --tests '*KayzenEvaluationTests'
