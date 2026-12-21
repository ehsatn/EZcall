#!/usr/bin/env bash
# Local benchmark for ezcall-guard.
# Requirements: bash, cargo, curl, node (>=18). Does not touch committed data.
set -euo pipefail
cd "$(dirname "$0")/.."

PORT="${PORT:-18089}"
HOST="${HOST:-127.0.0.1}"
ADMIN_TOKEN="${EZCALL_GUARD_ADMIN_TOKEN:-bench-admin-token}"
SIGNING_KEY="${EZCALL_GUARD_SIGNING_KEY:-0707070707070707070707070707070707070707070707070707070707070707}"
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/ezcall-guard-bench.XXXXXX")"
DB_PATH="$TMP_DIR/guard.sqlite3"
LOG_PATH="$TMP_DIR/server.log"
SEED_FILE="$TMP_DIR/seed.json"
SERVER_PID=""

cleanup() {
  if [[ -n "$SERVER_PID" ]] && kill -0 "$SERVER_PID" 2>/dev/null; then
    kill -TERM "$SERVER_PID" 2>/dev/null || true
    wait "$SERVER_PID" 2>/dev/null || true
  fi
  rm -rf "$TMP_DIR"
}
trap cleanup EXIT

if [[ "${SKIP_BUILD:-0}" != "1" ]]; then
  echo "# building release binary" >&2
  cargo build --release --offline >&2
fi
BIN="./target/release/ezcall-guard"
[[ -x "$BIN" ]] || { echo "missing $BIN" >&2; exit 1; }

HOST="$HOST" PORT="$PORT" \
EZCALL_GUARD_DB="$DB_PATH" \
EZCALL_GUARD_ADMIN_TOKEN="$ADMIN_TOKEN" \
EZCALL_GUARD_SIGNING_KEY="$SIGNING_KEY" \
EZCALL_GUARD_TRUST_PROXY=1 \
EZCALL_GUARD_REPORT_RATE_CAPACITY=1000000000 \
EZCALL_GUARD_REPORT_RATE_REFILL_PER_SEC=1000000 \
EZCALL_GUARD_LOOKUP_RATE_CAPACITY=1000000000 \
EZCALL_GUARD_LOOKUP_RATE_REFILL_PER_SEC=1000000 \
EZCALL_GUARD_SNAPSHOT_RATE_CAPACITY=1000000000 \
EZCALL_GUARD_SNAPSHOT_RATE_REFILL_PER_SEC=1000000 \
EZCALL_GUARD_ADMIN_FAIL_RATE_CAPACITY=1000000000 \
EZCALL_GUARD_ADMIN_FAIL_RATE_REFILL_PER_SEC=1000000 \
"$BIN" >"$LOG_PATH" 2>&1 &
SERVER_PID=$!

BASE_URL="http://$HOST:$PORT"
for _ in $(seq 1 100); do
  if curl -fsS "$BASE_URL/health" >/dev/null 2>&1; then break; fi
  sleep 0.05
done
curl -fsS "$BASE_URL/health" >/dev/null

echo "# seeding 5000 directory entries" >&2
node - "$SEED_FILE" <<'NODE'
const fs = require('node:fs')
const entries = []
for (let i = 0; i < 5000; i++) {
  const n = String(i).padStart(7, '0')
  entries.push({
    number: `+98912${n}`,
    label: i % 5 === 0 ? 'Telemarketer' : i % 7 === 0 ? 'Bank' : `Entry ${i}`,
    category: i % 5 === 0 ? 'telemarketer' : i % 7 === 0 ? 'verified' : 'business',
    spam_count: i % 11 === 0 ? 3 : 0,
    not_spam_count: i % 13 === 0 ? 2 : 0,
    updated_at: 1700000000 + i,
  })
}
fs.writeFileSync(process.argv[2], JSON.stringify({ entries }))
NODE
curl -fsS -X POST "$BASE_URL/v1/admin/import" \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H 'Content-Type: application/json' \
  --data-binary "@$SEED_FILE" | head -c 200; echo

echo "# warmup snapshot" >&2
curl -fsS "$BASE_URL/v1/snapshot/latest" >/dev/null

run_case() {
  local mode="$1" count="$2" concurrency="$3"
  BASE_URL="$BASE_URL" MODE="$mode" COUNT="$count" CONCURRENCY="$concurrency" node scripts/load.mjs
}

run_case lookup_batch 400 16
run_case lookup_single 2000 16
run_case report 1000 8
run_case snapshot 200 4

# Cross-check with plain curl too.
echo "# curl single lookup sample" >&2
curl -fsS -o /dev/null -w '{"curl_lookup_batch100_seconds":%{time_total}}\n' \
  -X POST "$BASE_URL/v1/lookup" \
  -H 'Content-Type: application/json' \
  -H 'X-Forwarded-For: 203.0.113.99' \
  --data-binary "$(node -e 'const a=[];for(let i=0;i<100;i++)a.push(`+98912${String(i).padStart(7,"0")}`);console.log(JSON.stringify({numbers:a}))')"

echo "# server privacy check: log lines should contain no phone numbers" >&2
if grep -Eq '98[0-9]{10}|\+98' "$LOG_PATH"; then
  echo "ERROR: phone number-like text found in logs" >&2
  exit 1
fi
echo "# server log lines: $(wc -l < "$LOG_PATH") (no raw numbers found)" >&2
