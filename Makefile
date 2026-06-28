# URL Shortener — local stack orchestration.
#
# `make app-up` brings the whole application up from a cold machine: it starts the Docker
# daemon if it isn't running, ensures the local .env exists, builds the images, starts
# Postgres + Redis + the shortener service, and waits until the API reports healthy.
#
# Override host ports inline, e.g.  make app-up SHORTENER_HOST_PORT=8081 POSTGRES_HOST_PORT=5433

# Prefer the Docker Compose v2 plugin; fall back to the legacy binary if that's all that's present.
COMPOSE := $(shell docker compose version >/dev/null 2>&1 && echo "docker compose" || echo "docker-compose")

# Load host-port overrides from the root .env — the same file Compose reads for ${...} interpolation
# — so the URL we poll and print matches the port the stack is actually published on. A missing file
# is fine (the - prefix); values here win over the defaults below because those use ?=.
-include .env

# Host port the shortener API is published on (mirrors docker-compose.yml's default).
SHORTENER_HOST_PORT ?= 8080
SHORTENER_URL := http://localhost:$(SHORTENER_HOST_PORT)

# Scenario name for `make scenario` (greenfield | brownfield | ambiguous).
NAME ?= greenfield

.DEFAULT_GOAL := help
.PHONY: help app-up app-down app-restart app-rebuild app-logs app-status scenario clean ensure-docker ensure-env wait-health

help: ## Show this help
	@echo "URL Shortener — make targets:"
	@grep -E '^[a-zA-Z_-]+:.*?## .*$$' $(MAKEFILE_LIST) \
		| awk 'BEGIN {FS = ":.*?## "}; {printf "  \033[36m%-14s\033[0m %s\n", $$1, $$2}'

app-up: ensure-docker ensure-env ## Build + start the full stack and wait until healthy
	@echo "→ Building and starting the stack (postgres, redis, shortener-service)…"
	@$(COMPOSE) up -d --build
	@$(MAKE) --no-print-directory wait-health
	@echo ""
	@echo "✓ Application is up:"
	@echo "    Health  : $(SHORTENER_URL)/actuator/health"
	@echo "    Swagger : $(SHORTENER_URL)/swagger-ui.html"
	@echo "    Metrics : $(SHORTENER_URL)/actuator/prometheus"
	@echo ""
	@$(COMPOSE) ps

app-down: ## Stop the stack (keeps data volumes)
	@$(COMPOSE) down

app-restart: app-down app-up ## Restart the stack

app-rebuild: ensure-docker ## Rebuild images from scratch (no cache) and start
	@$(COMPOSE) build --no-cache
	@$(MAKE) --no-print-directory app-up

app-logs: ## Tail logs from all services (Ctrl-C to stop)
	@$(COMPOSE) logs -f

app-status: ## Show container status
	@$(COMPOSE) ps

scenario: ensure-docker ## Run a governed orchestrator scenario one-shot (NAME=greenfield)
	@$(COMPOSE) up -d redis
	@$(COMPOSE) --profile orchestrator run --rm orchestrator $(NAME)

clean: ## Stop the stack and DELETE data volumes (destructive)
	@$(COMPOSE) down -v

# ── internal helpers ────────────────────────────────────────────────────────

ensure-docker: ## Ensure the Docker daemon is running, starting it if needed
	@if docker info >/dev/null 2>&1; then \
		echo "✓ Docker daemon is running"; \
	else \
		echo "… Docker daemon not running — attempting to start it"; \
		if command -v colima >/dev/null 2>&1; then \
			colima start; \
		elif [ "$$(uname)" = "Darwin" ] && [ -d "/Applications/Docker.app" ]; then \
			open -a Docker; \
		elif command -v systemctl >/dev/null 2>&1; then \
			sudo systemctl start docker || true; \
		else \
			echo "✗ Could not auto-start Docker — please start it manually." >&2; exit 1; \
		fi; \
		printf "  waiting for Docker to be ready"; \
		for i in $$(seq 1 60); do \
			if docker info >/dev/null 2>&1; then echo " — ready"; break; fi; \
			printf "."; sleep 2; \
			if [ "$$i" -eq 60 ]; then echo ""; echo "✗ Docker did not become ready in 120s" >&2; exit 1; fi; \
		done; \
	fi

ensure-env: ## Create the root .env from .env.example if it is missing
	@if [ ! -f .env ]; then \
		cp .env.example .env && echo "✓ Created .env from .env.example"; \
	else \
		echo "✓ .env present"; \
	fi

wait-health: ## Poll the shortener health endpoint until it is healthy
	@printf "→ Waiting for shortener-service to report healthy"
	@for i in $$(seq 1 60); do \
		if curl -fsS $(SHORTENER_URL)/actuator/health >/dev/null 2>&1; then \
			echo " — healthy"; exit 0; \
		fi; \
		printf "."; sleep 2; \
	done; \
	echo ""; \
	echo "⚠ shortener-service is not healthy yet (waited 120s). It may still be starting —" >&2; \
	echo "  check 'make app-logs' or 'make app-status'." >&2
