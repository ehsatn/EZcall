SHELL := /bin/bash
NODE ?= node
PYTHON ?= python3

.PHONY: check check-js check-rust test-push test-services test-desktop install-js

# Install the JavaScript dependencies from committed lockfiles (network required).
install-js:
	cd services/relay && npm ci --no-audit --no-fund
	cd services/guard-edge && npm ci --no-audit --no-fund
	cd desktop && npm ci --ignore-scripts --no-audit --no-fund

test-push:
	$(NODE) --test services/push/server.test.cjs services/push/report-summary.test.cjs

test-services:
	cd services/relay && npm test
	cd services/guard-edge && npm test
	cd services/audio-test && $(PYTHON) -B -m unittest -v

test-desktop:
	$(NODE) --test desktop/tests/*.test.mjs
	cd desktop && cargo test --locked -p ezcall-protocol
	cd desktop && cargo test --locked -p ezcall-receiver
	cd desktop && cargo test --locked -p ezcall-desktop --lib

check-js: test-push test-services
	$(NODE) --test desktop/tests/*.test.mjs

check-rust:
	cd services/guard && cargo fmt --all -- --check
	cd services/guard && cargo clippy --locked --all-targets
	cd services/guard && cargo test --locked
	cd desktop && cargo fmt --all -- --check
	cd desktop && cargo clippy --locked --all-targets
	cd desktop && cargo test --locked -p ezcall-protocol
	cd desktop && cargo test --locked -p ezcall-receiver
	cd desktop && cargo test --locked -p ezcall-desktop --lib

check: check-js check-rust
