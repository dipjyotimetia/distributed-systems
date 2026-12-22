# Banking Application Makefile

# Configuration
REGISTRY ?= ghcr.io/dipjyotimetia/distributed-systems
IMAGE_TAG ?= $(shell ./scripts/version.sh tag)
NAMESPACE ?= banking-app
KUSTOMIZE_DIR ?= kubernetes/base
SERVICES = accounts-service transactions-service api-gateway payments-service user-service ai-service fraud-service notification-service disputes-service kyc-service cards-service openbanking-service

# Default target
.PHONY: help
.DEFAULT_GOAL := help

# Docker related targets
.PHONY: build-backend build-frontend build-all
build-backend:
	./gradlew bootJar

build-frontend:
	@echo "Building frontend..."
	cd frontend && npm ci && npm run build

build-all: build-backend build-frontend

# Docker image targets
.PHONY: docker-build docker-push docker-build-push
docker-build:
	@echo "Building Docker images with version: $(IMAGE_TAG)..."
	@for service in $(SERVICES); do \
		echo "Building Docker image for $$service..."; \
		docker build -t $(REGISTRY)/$$service:$(IMAGE_TAG) $$(case "$$service" in accounts-service|api-gateway|payments-service|transactions-service) printf "%s" "-f backend/$$service/Dockerfile ." ;; *) printf "%s" "backend/$$service/" ;; esac) || exit $$?; \
	done
	@echo "Building Docker image for frontend..."
	docker build -t $(REGISTRY)/frontend:$(IMAGE_TAG) frontend/

docker-push:
	@echo "Pushing Docker images to $(REGISTRY)..."
	@for service in $(SERVICES) frontend; do \
		echo "Pushing $$service..."; \
		docker push $(REGISTRY)/$$service:$(IMAGE_TAG); \
	done

docker-build-push: docker-build docker-push

# Local development with versioned images
.PHONY: docker-build-versioned docker-clean-versioned
docker-build-versioned:
	@echo "Building versioned Docker images for local development..."
	@VERSION_TAG=$$(./scripts/version.sh tag); \
	for service in $(SERVICES); do \
		echo "Building Docker image for $$service with tag: $$VERSION_TAG..."; \
		docker build -t $(REGISTRY)/$$service:$$VERSION_TAG $$(case "$$service" in accounts-service|api-gateway|payments-service|transactions-service) printf "%s" "-f backend/$$service/Dockerfile ." ;; *) printf "%s" "backend/$$service/" ;; esac) || exit $$?; \
	done
	@VERSION_TAG=$$(./scripts/version.sh tag); \
	echo "Building Docker image for frontend with tag: $$VERSION_TAG..."; \
	docker build -t $(REGISTRY)/frontend:$$VERSION_TAG frontend/
	@echo "Versioned images built successfully!"
	@echo "Current version: $(shell ./scripts/version.sh get)"
	@echo "Image tag: $(shell ./scripts/version.sh tag)"

docker-clean-versioned:
	@echo "Cleaning versioned Docker images..."
	@VERSION_TAG=$$(./scripts/version.sh tag); \
	for service in $(SERVICES) frontend; do \
		echo "Removing $$service:$$VERSION_TAG..."; \
		docker rmi $(REGISTRY)/$$service:$$VERSION_TAG 2>/dev/null || true; \
	done

# Test targets
.PHONY: test-backend test-frontend test-all test-e2e validate-e2e
test-backend:
	./gradlew test

test-frontend:
	@echo "Running frontend tests..."
	cd frontend && npm ci && npm test -- --coverage --watchAll=false

test-e2e:
	@echo "🎭 Running Playwright E2E tests..."
	@cd frontend && ./run-e2e.sh

test-e2e-ui:
	@echo "🎭 Running Playwright E2E tests with UI..."
	@cd frontend && npm run test:e2e:ui

test-e2e-debug:
	@echo "🎭 Running Playwright E2E tests in debug mode..."
	@cd frontend && npm run test:e2e:headed

test-e2e-k8s:
	@echo "🎭 Running Playwright E2E tests against Kubernetes..."
	@echo "📡 Setting up port-forward to frontend service..."
	@kubectl port-forward -n banking-app service/frontend-nodeport 30080:80 &
	@sleep 3
	@BASE_URL=http://localhost:30080 cd frontend && ./run-e2e.sh
	@pkill -f "kubectl port-forward.*frontend-nodeport" || true

validate-e2e: test-e2e

test-all: test-backend test-frontend test-e2e

# Offline WireMock replay gates. No vendor API key required.
# SERVICE= selects the matrix leg (default: api-gateway). Examples:
#   make replay-gate
#   make replay-gate SERVICE=accounts-service
.PHONY: replay-validation
replay-validation:
	./scripts/replay/replay-service.sh user-service

.PHONY: replay-gate
replay-gate:
	./scripts/replay/replay-service.sh $(or $(SERVICE),api-gateway)

# Post-quantum hygiene guard (TLS 1.3 floor, hybrid curves, no sub-3072 RSA) plus its self-test.
.PHONY: check-pqc
check-pqc:
	bash tests/pqc/check-pqc-test.sh
	bash scripts/check-pqc.sh

# Manual ML-DSA-65 mTLS experiment (needs OpenSSL >= 3.5; skips with a message otherwise).
.PHONY: pqc-mldsa-spike
pqc-mldsa-spike:
	sh scripts/certs/mldsa-spike.sh

# Enable the tracked pre-commit hook (runs offline replay for changed services with suites).
.PHONY: install-git-hooks
install-git-hooks:
	git config core.hooksPath .githooks
	@echo "Git hooks enabled (core.hooksPath=.githooks)."

# Kubernetes targets - Consolidated
.PHONY: k8s-deploy observability-deploy provider-isolation-deploy k8s-cleanup k8s-status
k8s-deploy:
	@echo "Deploying banking application to Kubernetes..."
	kubectl apply -k $(KUSTOMIZE_DIR)/

observability-deploy:
	@echo "Deploying observability stack..."
	kubectl apply -k kubernetes/observability/

provider-isolation-deploy:
	@echo "Deploying with provider-isolation overlay (provider-fixtures mocks)..."
	kubectl apply -k kubernetes/overlays/provider-isolation/

k8s-cleanup:
	@echo "Cleaning up all Kubernetes resources..."
	kubectl delete -k kubernetes/overlays/provider-isolation/ || true
	kubectl delete -k kubernetes/observability/ || true
	kubectl delete -k $(KUSTOMIZE_DIR)/ || true

k8s-status:
	@echo "Checking deployment status..."
	kubectl get all -n $(NAMESPACE)
	@echo "\nPod status:"
	kubectl get pods -n $(NAMESPACE) -o wide
	@echo "\nService endpoints:"
	kubectl get svc -n $(NAMESPACE)

# Development targets
.PHONY: dev-up dev-down dev-logs dev-reset
dev-up:
	@echo "Starting development environment..."
	docker-compose up -d

dev-down:
	@echo "Stopping development environment..."
	docker-compose down

dev-logs:
	docker-compose logs -f

dev-reset: dev-down
	@echo "Resetting development environment..."
	docker-compose down -v
	docker-compose up -d

# Default stack + Artemis clearing + payments overlays in one command. Plain `docker compose up` is unchanged.
# Needs the overlays' required variables (BANKING_MQ_APP_PASSWORD, BANKING_PAYMENTS_*, ...). For the optional SFTP
# server add COMPOSE_PROFILES=sftp BANKING_SFTP_ENABLED=true BANKING_SFTP_PASSWORD=... (docs/iso20022-and-file-exchange.md).
ALL_COMPOSE = docker compose -f docker-compose.yml -f docker-compose.mq.yml -f docker-compose.payments.yml
.PHONY: up-all down-all sftp-dev-hostkey
# Dev-only SFTP host key (git-ignored, NOT for production): creates .sftp-dev/ssh_host_ed25519_key once and prints the
# BANKING_SFTP_HOST_KEY_SHA256 line that clients pin. The sftp service mounts the key, so the fingerprint is stable.
sftp-dev-hostkey:
	@mkdir -p .sftp-dev
	@[ -f .sftp-dev/ssh_host_ed25519_key ] || ssh-keygen -q -t ed25519 -N '' -C 'banking-dev-sftp (not for production)' -f .sftp-dev/ssh_host_ed25519_key
	@echo "export BANKING_SFTP_HOST_KEY_SHA256=$$(ssh-keygen -lf .sftp-dev/ssh_host_ed25519_key.pub | awk '{print $$2}')"

up-all:
	$(ALL_COMPOSE) up -d --build

down-all:
	$(ALL_COMPOSE) down

# Testing and debugging targets
.PHONY: logs port-forward test-deployment
logs:
	@echo "Fetching logs from all services..."
	kubectl logs -n $(NAMESPACE) -l app.kubernetes.io/name=banking-app --tail=100 -f

port-forward:
	@echo "Port forwarding API Gateway to localhost:8080..."
	kubectl port-forward -n $(NAMESPACE) service/api-gateway 8080:8080

test-deployment:
	@echo "Testing deployment with E2E test client..."
	kubectl apply -f kubernetes/testing/test-client-job.yaml
	@echo "Waiting for test job to complete..."
	kubectl wait --for=condition=complete job/banking-e2e-test -n $(NAMESPACE) --timeout=300s
	kubectl logs -n $(NAMESPACE) job/banking-e2e-test
	kubectl delete job/banking-e2e-test -n $(NAMESPACE)

# CI/CD targets
.PHONY: ci-test ci-build ci-deploy pre-commit
ci-test: test-all

ci-build: build-all docker-build-push

ci-deploy: ci-build k8s-deploy

# Pre-commit validation
pre-commit:
	@echo "🔍 Running pre-commit validation..."
	@if [ -n "$(shell git diff --cached --name-only | grep -E '^frontend/')" ] || [ -n "$(shell git diff --name-only | grep -E '^frontend/')" ]; then \
		echo "⚠️  Frontend changes detected. Running E2E validation..."; \
		$(MAKE) test-e2e; \
	else \
		echo "✅ No frontend changes detected. Skipping E2E validation."; \
	fi
	@echo "✅ Pre-commit validation completed successfully!"

# Version management targets
.PHONY: version version-info version-bump version-set update-k8s-version
version:
	@./scripts/version.sh get

version-info:
	@./scripts/version.sh info

version-bump:
	@if [ -z "$(BUMP_TYPE)" ]; then \
		echo "Usage: make version-bump BUMP_TYPE=<patch|minor|major>"; \
		exit 1; \
	fi
	@./scripts/version.sh bump $(BUMP_TYPE)

version-set:
	@if [ -z "$(VERSION)" ]; then \
		echo "Usage: make version-set VERSION=<version>"; \
		exit 1; \
	fi
	@./scripts/version.sh set $(VERSION)

update-backend-version:
	@./scripts/version.sh update-backend

update-frontend-version:
	@./scripts/version.sh update-frontend

update-k8s-version:
	@./scripts/version.sh update-k8s

# Utility targets
.PHONY: clean help
clean:
	./gradlew clean
	cd frontend && rm -rf .next node_modules || true

help:
	@echo "Banking Application Makefile - Available targets:"
	@echo ""
	@echo "Build & Test:"
	@echo "  build-backend       - Build all backend services"
	@echo "  build-frontend      - Build frontend application"
	@echo "  build-all          - Build all services"
	@echo "  docker-build       - Build Docker images"
	@echo "  docker-push        - Push Docker images to registry"
	@echo "  docker-build-push  - Build and push Docker images"
	@echo "  docker-build-versioned - Build Docker images with current version tag"
	@echo "  docker-clean-versioned - Remove versioned Docker images"
	@echo "  test-backend       - Run backend tests"
	@echo "  test-frontend      - Run frontend tests"
	@echo "  test-e2e           - Run Playwright E2E tests (automated user journey)"
	@echo "  test-e2e-ui        - Run E2E tests with Playwright UI"
	@echo "  test-e2e-debug     - Run E2E tests in headed browser mode"
	@echo "  test-e2e-k8s       - Run E2E tests against Kubernetes deployment"
	@echo "  validate-e2e       - Validate E2E tests (alias for test-e2e)"
	@echo "  test-all           - Run all tests (backend, frontend, e2e)"
	@echo "  replay-validation  - user-service WireMock + Postgres replay gate"
	@echo "  replay-gate        - WireMock offline replay (SERVICE=api-gateway|user-service|accounts-service|transactions-service|notification-service|ai-service)"
	@echo "  perf-smoke         - k6 smoke gate against a running stack (also perf-load, perf-stress, perf-statements; see tests/performance/k6/README.md)"
	@echo "  perf-slo           - k6 SLO journeys with docs/slos.md thresholds (PROFILE=smoke|load)"
	@echo "  perf-stack-up      - Start the Compose services the k6 suite needs, with the performance overlay"
	@echo ""
	@echo "Local stack:"
	@echo "  up-all             - Default stack + MQ clearing + payments overlays (down-all stops it)"
	@echo ""
	@echo "Kubernetes:"
	@echo "  k8s-deploy         - Deploy banking application to Kubernetes"
	@echo "  observability-deploy - Deploy observability stack (Grafana, Prometheus, Jaeger)"
	@echo "  provider-isolation-deploy - Deploy with provider-fixtures third-party mocks"
	@echo "  k8s-cleanup        - Clean up all Kubernetes resources"
	@echo "  k8s-status         - Check deployment status"
	@echo ""
	@echo "Reliability:"
	@echo "  chaos-compose      - Toxiproxy fault injection on a Compose stack, asserts ledger/outbox invariants"
	@echo "  check-reliability  - Static checks for SLO rules, chaos, backup and load assets"
	@echo "  dr-restore-drill   - Restore the latest Postgres backup into a scratch DB and check integrity"
	@echo ""
	@echo "Testing & Debugging:"
	@echo "  generate-openapi-temporal - Regenerate Temporal OpenAPI clients"
	@echo "  logs               - Fetch logs from all services"
	@echo "  port-forward       - Port forward API Gateway to localhost:8080"
	@echo "  test-deployment    - Run E2E test against deployment"
	@echo ""
	@echo "Development:"
	@echo "  dev-up             - Start development environment (Docker Compose)"
	@echo "  dev-down           - Stop development environment"
	@echo "  dev-logs           - Show development logs"
	@echo "  dev-reset          - Reset development environment"
	@echo ""
	@echo "CI/CD:"
	@echo "  ci-test            - Run CI tests"
	@echo "  ci-build           - Run CI build and push"
	@echo "  ci-deploy          - Run full CI/CD pipeline"
	@echo "  pre-commit         - Run pre-commit validation"
	@echo ""
	@echo "Version Management:"
	@echo "  version            - Get current version"
	@echo "  version-info       - Show version information"
	@echo "  version-bump       - Bump version (BUMP_TYPE=<patch|minor|major>)"
	@echo "  version-set        - Set version (VERSION=<version>)"
	@echo "  update-frontend-version - Sync frontend/simulation-client package.json version from VERSION file"
	@echo "  update-k8s-version - Update Kubernetes manifests with current version"
	@echo ""
	@echo "Utilities:"
	@echo "  clean              - Clean build artifacts"
	@echo "  help               - Show this help"
	@echo ""
	@echo "Environment Variables:"
	@echo "  REGISTRY           - Docker registry (default: ghcr.io/dipjyotimetia/distributed-systems)"
	@echo "  IMAGE_TAG          - Docker image tag (default: latest)"
	@echo "  NAMESPACE          - Kubernetes namespace (default: banking-app)"
	@echo "  KUSTOMIZE_DIR      - Kustomize directory (default: kubernetes/base)"
.PHONY: generate-openapi-temporal
generate-openapi-temporal:
	bash scripts/generate-openapi-temporal-clients.sh

.PHONY: test-integration-temporal test-integration-temporal-ui
test-integration-temporal:
	bash tests/integration/temporal/run.sh

test-integration-temporal-ui:
	TEMPORAL_TEST_UI_PORT="$${TEMPORAL_TEST_UI_PORT:-8233}" bash tests/integration/temporal/run.sh

.PHONY: test-integration-simulation
test-integration-simulation:
	bash tests/integration/temporal/run-simulation.sh

.PHONY: test-integration-payments
test-integration-payments:
	bash tests/integration/temporal/run-payments.sh

.PHONY: test-integration-payments-kind
test-integration-payments-kind:
	bash tests/integration/temporal/run-payments-kind.sh

# --- Performance tests (Grafana k6) ------------------------------------------------------
# Runs the TypeScript suite in tests/performance/k6 through the pinned grafana/k6 image, so
# nothing needs installing. Start the stack first (make perf-stack-up). Details and thresholds:
# tests/performance/k6/README.md
#
#   make perf-smoke                      # 1-2 VUs, about a minute: the CI gate
#   make perf-load RATE=30 HOLD=10m      # ramping-arrival-rate, 60/30/10 mix
#   make perf-stress                     # stepped arrival rate, finds the knee
#   make perf-statements                 # Temporal statement-job throughput (needs statement-worker)
#   make perf-slo [PROFILE=load HOLD=10m] # SLO journeys (docs/slos.md); steady traffic for chaos runs
#
# Results: tests/performance/k6/results/<scenario>-summary.json (gitignored).
K6_VERSION ?= 2.4.0
K6_DIGEST ?= sha256:d41bb79cd8de5a7ad619b53570e3712633e8bff0937010a5c6c57a4747e7a276
K6_IMAGE ?= grafana/k6:$(K6_VERSION)@$(K6_DIGEST)
PERF_DIR := tests/performance/k6
PERF_COMPOSE := docker compose -f docker-compose.yml -f $(PERF_DIR)/compose.perf.yml
# Services the suite exercises (Compose adds their dependencies: postgres, redis, redpanda).
PERF_SERVICES ?= user-service accounts-service transactions-service fraud-service api-gateway provider-fixtures prometheus grafana

# Docker Desktop (macOS) runs containers in a VM, where --network host is the VM's network and
# not the Mac's, so reach the published ports through host.docker.internal. On Linux, host
# networking makes localhost work. To run on the Compose network instead, set
# PERF_DOCKER_NETWORK=<project>_banking-network BASE_URL=http://api-gateway:8080 PROMETHEUS_URL=http://prometheus:9090
ifeq ($(shell uname -s),Darwin)
PERF_HOST ?= host.docker.internal
PERF_NETWORK_FLAGS ?= $(if $(PERF_DOCKER_NETWORK),--network $(PERF_DOCKER_NETWORK),)
else
PERF_HOST ?= localhost
PERF_NETWORK_FLAGS ?= $(if $(PERF_DOCKER_NETWORK),--network $(PERF_DOCKER_NETWORK),--network host)
endif
BASE_URL ?= http://$(PERF_HOST):8080
PROMETHEUS_URL ?= http://$(PERF_HOST):9090
# Extra k6 flags, e.g. PERF_K6_ARGS="--out experimental-prometheus-rw" (see the README).
PERF_K6_ARGS ?=

# Tunables forwarded to k6 only when set in the environment or on the make command line.
PERF_ENV_VARS := PROFILE USERS VUS DURATION RATE RAMP_UP HOLD RAMP_DOWN PRE_VUS MAX_VUS STEP_RATES STEP_SECONDS \
	CURRENCY SEED_AMOUNT PASSWORD SETUP_BATCH PACE_MS THINK_SECONDS POLL_OUTCOME POLL_TIMEOUT_MS POLL_INTERVAL_MS \
	DRAIN_TIMEOUT_S MAX_OLDEST_SECONDS REQUIRE_PROMETHEUS STATEMENT_TIMEOUT_MS STATEMENT_POLL_MS \
	LOGIN_RATE TOKEN_TTL_MS SLO_LOGIN_P95_MS SLO_READ_P95_MS SLO_TRANSFER_P95_MS SLO_STATEMENT_P95_MS SLO_ERROR_RATE \
	READ_P95_MS SUBMIT_P95_MS POSTED_P95_MS STATEMENT_READY_P95_MS STATEMENT_CREATE_P95_MS STATEMENT_DOWNLOAD_P95_MS \
	K6_PROMETHEUS_RW_SERVER_URL K6_PROMETHEUS_RW_TREND_STATS K6_PROMETHEUS_RW_PUSH_INTERVAL
PERF_ENV_FLAGS = $(foreach v,$(PERF_ENV_VARS),$(if $(filter undefined,$(origin $(v))),,-e $(v)='$($(v))'))

# $(1) = script name without extension. --user keeps result files owned by the caller on Linux.
# k6's JSON summary embeds setup() data, which here is the test users' bearer tokens, so the
# export is stripped of it afterwards. k6's exit code (99 = a threshold failed) is preserved.
define perf_run
	@mkdir -p $(PERF_DIR)/results
	@status=0; \
	docker run --rm $(PERF_NETWORK_FLAGS) --user "$$(id -u):$$(id -g)" \
		-v "$(CURDIR)/$(PERF_DIR):/k6:ro" -v "$(CURDIR)/$(PERF_DIR)/results:/k6/results" -w /k6 \
		-e BASE_URL='$(BASE_URL)' -e PROMETHEUS_URL='$(PROMETHEUS_URL)' $(PERF_ENV_FLAGS) \
		$(K6_IMAGE) run --summary-export=/k6/results/$(1)-summary.json $(PERF_K6_ARGS) /k6/$(1).ts || status=$$?; \
	if [ -f "$(PERF_DIR)/results/$(1)-summary.json" ]; then \
		python3 -c 'import json,sys; p=sys.argv[1]; d=json.load(open(p)); d.pop("setup_data",None); json.dump(d,open(p,"w"),indent=2)' \
			"$(PERF_DIR)/results/$(1)-summary.json" || echo "warning: could not strip setup_data (bearer tokens) from $(1)-summary.json" >&2; \
	fi; \
	exit $$status
endef

.PHONY: perf-smoke perf-load perf-stress perf-statements perf-slo perf-stack-up perf-stack-down perf-pull perf-image
# Pull the pinned k6 image, retrying registry flakes (CI does this before the run).
perf-pull:
	bash scripts/ci/docker-pull-retry.sh $(K6_IMAGE)

# Prints the pinned image reference, for workflows that run k6 directly.
perf-image:
	@echo $(K6_IMAGE)

perf-smoke:
	$(call perf_run,smoke)

perf-load:
	$(call perf_run,load)

perf-stress:
	$(call perf_run,stress)

perf-statements:
	$(call perf_run,statement-jobs)

perf-slo:
	$(call perf_run,slo)

# The overlay turns off transactions-service's error-spike filter and points transfer
# screening at a local compliance fixture; without it transfers cannot post.
# Add statement-worker (and its Temporal dependency) with PERF_SERVICES="... statement-worker".
perf-stack-up:
	$(PERF_COMPOSE) up -d --build $(PERF_SERVICES)

perf-stack-down:
	$(PERF_COMPOSE) down --volumes --remove-orphans

# Reliability evidence: chaos, SLO/DR asset checks. Load tests are the k6 perf-* targets above.
# See docs/chaos-testing.md, docs/slos.md and docs/disaster-recovery.md.
.PHONY: chaos-compose check-reliability dr-restore-drill
chaos-compose:
	bash tests/chaos/run.sh

check-reliability:
	bash scripts/ci/check-reliability-assets.sh

dr-restore-drill:
	bash scripts/dr/restore-drill.sh
