#!/usr/bin/env bash
# Smoke test against a running `docker compose up` stack:
#   1. the LB eventually returns 200 from the mock upstream
#   2. requests are spread across all 4 gateway instances
set -euo pipefail

BASE_URL="${BASE_URL:-http://localhost:8080}"
EXPECTED_INSTANCES="${EXPECTED_INSTANCES:-4}"
API_KEY="${API_KEY:-paid-demo-key}"

echo "Waiting for $BASE_URL ..."
for _ in $(seq 1 60); do
  # Wait until every instance is up, not just the first one nginx reaches.
  ok=0
  for _ in $(seq 1 "$EXPECTED_INSTANCES"); do
    code=$(curl -s -H "X-API-Key: $API_KEY" -o /dev/null -w '%{http_code}' "$BASE_URL/anything" || true)
    [[ "$code" == "200" ]] && ok=$((ok + 1))
  done
  [[ "$ok" == "$EXPECTED_INSTANCES" ]] && break
  sleep 2
done

body=$(curl -sf -H "X-API-Key: $API_KEY" "$BASE_URL/anything")
[[ "$body" == '{"status":"ok"}' ]] || { echo "Unexpected body: $body"; exit 1; }

instances=$(for _ in $(seq 1 40); do
  curl -s -H "X-API-Key: $API_KEY" -D - -o /dev/null "$BASE_URL/anything" | tr -d '\r' | awk -F': ' 'tolower($1)=="x-gateway-instance"{print $2}'
done | sort -u)

count=$(printf '%s\n' "$instances" | grep -c . || true)
echo "Instances seen: $(echo $instances)"
[[ "$count" == "$EXPECTED_INSTANCES" ]] || { echo "Expected $EXPECTED_INSTANCES instances, saw $count"; exit 1; }

echo "Smoke test passed."
