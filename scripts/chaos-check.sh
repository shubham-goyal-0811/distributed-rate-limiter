#!/usr/bin/env bash
# Redis outage and recovery, against a running `docker compose up` stack.
#
#   1. Kill Redis. Every demo route must keep answering, as its failure mode says:
#        /sliding-log/**      FAIL_OPEN       every request forwarded (200)
#        /fixed-window/**     FAIL_CLOSED     every request refused (503 + Retry-After)
#        /sliding-counter/**  LOCAL_FALLBACK  each instance admits limit / 4 = 25 per caller,
#                                             so the fleet still admits about the real 100
#      and every one of those responses must say so in X-RateLimit-Fallback.
#   2. Start Redis again. All instances must go back to Redis decisions on their own, and
#      the script reports how long that took.
#
# Uses the FREE demo caller (100/min) on paths no other check touches. Redis restarts empty
# (no persistence in this stack), which is fine here. Needs curl >= 7.84 for %header{}.
set -euo pipefail

BASE_URL="${BASE_URL:-http://localhost:8080}"
API_KEY="free-demo-key"
LIMIT=100
INSTANCES=4
REQUESTS=40
BURST=200
PARALLEL=25
RECOVERY_TIMEOUT_S=60

failed=0
check() { # check <description> <condition result: 0 = pass>
  if [[ "$2" == 0 ]]; then echo "PASS  $1"; else echo "FAIL  $1"; failed=1; fi
}

# One line per request: status|serving instance|X-RateLimit-Fallback|RateLimit-Limit|seconds.
fire() { # fire <path> <count> <parallel>
  seq 1 "$2" | xargs -P "$3" -I{} curl -s -o /dev/null -H "X-API-Key: $API_KEY" \
    -w '%{http_code}|%header{x-gateway-instance}|%header{x-ratelimit-fallback}|%header{ratelimit-limit}|%{time_total}\n' \
    "$BASE_URL$1"
}
count() { grep -c "$1" <<<"$2" || true; }
p99_ms() { awk -F'|' '{print $5 * 1000}' <<<"$1" | sort -n | awk '{v[NR]=$1} END {i=int(NR*0.99); if (i<1) i=1; printf "%.0f", v[i]}'; }

results=$(fire /sliding-log/chaos-baseline 8 1)
check "baseline: Redis decides (no fallback header on 8 responses)" \
  "$([[ $(awk -F'|' '$1 == 200 && $3 == ""' <<<"$results" | grep -c .) == 8 ]]; echo $?)"

echo "Killing Redis..."
docker compose kill redis >/dev/null 2>&1
killed_at=$(date +%s)
sleep 1

# FAIL_OPEN
results=$(fire /sliding-log/chaos "$REQUESTS" 10)
check "FAIL_OPEN: $REQUESTS/$REQUESTS forwarded with fallback header (got $(count '^200|[^|]*|FAIL_OPEN|' "$results")), p99 $(p99_ms "$results") ms" \
  "$([[ $(count '^200|[^|]*|FAIL_OPEN|' "$results") == "$REQUESTS" ]]; echo $?)"

# FAIL_CLOSED
results=$(fire /fixed-window/chaos "$REQUESTS" 10)
check "FAIL_CLOSED: $REQUESTS/$REQUESTS refused with 503 (got $(count '^503|[^|]*|FAIL_CLOSED|' "$results")), p99 $(p99_ms "$results") ms" \
  "$([[ $(count '^503|[^|]*|FAIL_CLOSED|' "$results") == "$REQUESTS" ]]; echo $?)"

# LOCAL_FALLBACK: 4 instances x 25. Round-robin under concurrency is near even, not exact,
# and each local bucket refills 25/min during the burst, so allow a small band around 100.
start=$(date +%s%N)
results=$(fire /sliding-counter/chaos "$BURST" "$PARALLEL")
elapsed_ms=$(( ($(date +%s%N) - start) / 1000000 ))
ok=$(count '^200|' "$results")
limited=$(count '^429|' "$results")
marked=$(count '|LOCAL_FALLBACK|25|' "$results")
instances=$(awk -F'|' '{print $2}' <<<"$results" | sort -u | grep -c . || true)
min=$(( LIMIT * 9 / 10 ))
max=$(( LIMIT + (LIMIT * elapsed_ms + 59999) / 60000 ))
check "LOCAL_FALLBACK: admitted $ok of $BURST across $instances instances (allowed $min..$max), $limited x 429, p99 $(p99_ms "$results") ms" \
  "$([[ "$ok" -ge "$min" && "$ok" -le "$max" && $((ok + limited)) == "$BURST" && "$instances" == "$INSTANCES" ]]; echo $?)"
check "LOCAL_FALLBACK: every response reports the local limit 25 ($marked/$BURST)" \
  "$([[ "$marked" == "$BURST" ]]; echo $?)"
awk -F'|' '$1 == 200 {print $2}' <<<"$results" | sort | uniq -c | sed 's/^/        admitted by /'

echo "Starting Redis again (down for $(( $(date +%s) - killed_at )) s)..."
docker compose start redis >/dev/null 2>&1
started_at=$(date +%s%N)

# Recovered = 8 sequential requests (round-robin: every instance twice) all decided by Redis.
recovered=0
while (( ($(date +%s%N) - started_at) / 1000000000 < RECOVERY_TIMEOUT_S )); do
  results=$(fire /sliding-log/chaos-recovery 8 1)
  if [[ $(awk -F'|' '$1 == 200 && $3 == ""' <<<"$results" | grep -c .) == 8 ]]; then
    recovered=1
    break
  fi
  sleep 0.5
done
recovery_ms=$(( ($(date +%s%N) - started_at) / 1000000 ))
instances=$(awk -F'|' '{print $2}' <<<"$results" | sort -u | grep -c . || true)
check "recovery: all $instances instances back on Redis ${recovery_ms} ms after Redis was started" \
  "$([[ "$recovered" == 1 && "$instances" == "$INSTANCES" ]]; echo $?)"

exit "$failed"
