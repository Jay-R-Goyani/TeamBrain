# TeamBrain developer entry point.
#
# Targets that are not implemented yet fail (non-zero exit) and say so.
# They must never print success for work they did not do.

.DEFAULT_GOAL := help
SHELL := /bin/sh

# All infrastructure commands go through this, so the project name, compose
# file and .env location are always the same.
COMPOSE := docker compose --env-file .env -f infra/docker-compose.yml

# Seconds `infra-up` waits for every service to report healthy.
INFRA_WAIT_TIMEOUT ?= 180

# The core application is built with its own Gradle wrapper (no global Gradle).
GRADLE := cd apps/core && ./gradlew

# Usage: $(call not_implemented,<target>,<milestone>)
define not_implemented
	@echo "make $(1): NOT IMPLEMENTED YET (planned for $(2))." >&2
	@echo "See docs/project-progress.md for current status." >&2
	@exit 1
endef

.PHONY: help up down seed test eval \
        infra-up infra-down infra-ps infra-logs infra-check infra-config infra-reset \
        app-build app-test app-modules app-run app-check \
        require-env

help: ## List available targets
	@echo "TeamBrain make targets:"
	@echo ""
	@awk 'BEGIN {FS = ":.*## "} /^[a-zA-Z_-]+:.*## / {printf "  %-13s %s\n", $$1, $$2}' $(MAKEFILE_LIST)
	@echo ""
	@echo "Targets marked [not implemented] exit with an error until their milestone lands."
	@echo "Infrastructure guide: docs/runbooks/local-infrastructure.md"
	@echo "Core application guide: apps/core/README.md"

# --- Local infrastructure (M1-B) ----------------------------------------------

require-env:
	@if [ ! -f .env ]; then \
		echo "Missing .env. Create it from the template first:" >&2; \
		echo "    cp .env.example .env" >&2; \
		exit 1; \
	fi

infra-config: require-env ## Validate .env + compose file (prints errors only)
	@$(COMPOSE) config --quiet && echo "Compose configuration is valid."

infra-up: infra-config ## Start infrastructure and wait until every service is healthy
	$(COMPOSE) up --detach --wait --wait-timeout $(INFRA_WAIT_TIMEOUT)
	@echo ""
	@echo "Infrastructure is up and healthy. Run 'make infra-check' for full verification."

infra-down: require-env ## Stop and remove containers (data volumes are KEPT)
	$(COMPOSE) down

infra-ps: require-env ## Show container state, health and ports
	$(COMPOSE) ps --all

infra-logs: require-env ## Follow logs (all services, or SERVICE=postgres|redis|kafka|seaweedfs)
	$(COMPOSE) logs --follow --tail=100 $(SERVICE)

infra-check: ## Verify every service does real work; PASS/FAIL per check
	@./infra/scripts/check.sh

infra-reset: ## DESTRUCTIVE: delete all local infrastructure data (asks to confirm)
	@./infra/scripts/reset.sh

up: infra-up ## Alias for infra-up

down: infra-down ## Alias for infra-down

# --- Core application (M1-C) ---------------------------------------------------

app-build: ## Compile, run all tests, and package apps/core (build/libs/*.jar)
	$(GRADLE) build

app-test: ## Run all apps/core tests (incl. Spring Modulith verification)
	$(GRADLE) test

app-modules: ## Run only the Spring Modulith boundary tests; diagrams -> apps/core/build/spring-modulith-docs
	$(GRADLE) test --tests 'com.teambrain.ModularityTests' --tests 'com.teambrain.ModuleBoundaryEnforcementTests'

app-run: ## Run apps/core locally on 127.0.0.1:8080 (SERVER_PORT to change; Ctrl+C to stop)
	$(GRADLE) bootRun

app-check: ## Smoke-check a RUNNING apps/core (start it with app-run first); PASS/FAIL
	@./apps/core/scripts/check.sh

test: app-test ## Run all test suites (currently: apps/core)

# --- Not implemented yet ------------------------------------------------------

seed: ## [not implemented] Load the synthetic Acme dataset
	$(call not_implemented,seed,a later milestone)

eval: ## [not implemented] Run retrieval, answer and permission evaluations
	$(call not_implemented,eval,a later milestone)
