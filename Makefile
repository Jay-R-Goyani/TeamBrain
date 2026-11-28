# TeamBrain developer entry point.
#
# Targets that are not implemented yet fail (non-zero exit) and say so.
# They must never print success for work they did not do.

.DEFAULT_GOAL := help
SHELL := /bin/sh

# Usage: $(call not_implemented,<target>,<milestone>)
define not_implemented
	@echo "make $(1): NOT IMPLEMENTED YET (planned for $(2))." >&2
	@echo "See docs/project-progress.md for current status." >&2
	@exit 1
endef

.PHONY: help up down seed test eval

help: ## List available targets
	@echo "TeamBrain make targets:"
	@echo ""
	@awk 'BEGIN {FS = ":.*## "} /^[a-zA-Z_-]+:.*## / {printf "  %-8s %s\n", $$1, $$2}' $(MAKEFILE_LIST)
	@echo ""
	@echo "Targets marked [not implemented] exit with an error until their milestone lands."

up: ## [not implemented] Start local infrastructure (Docker Compose)
	$(call not_implemented,up,M1-B)

down: ## [not implemented] Stop local infrastructure
	$(call not_implemented,down,M1-B)

seed: ## [not implemented] Load the synthetic Acme dataset
	$(call not_implemented,seed,a later milestone)

test: ## [not implemented] Run all test suites
	$(call not_implemented,test,the first milestone that adds code)

eval: ## [not implemented] Run retrieval, answer and permission evaluations
	$(call not_implemented,eval,a later milestone)
