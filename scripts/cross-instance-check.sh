#!/usr/bin/env bash
# Cross-instance correctness against a running `docker compose up` stack.
#
# For each algorithm's route, fires BURST concurrent requests for one FREE-tier caller
# (limit 100/min) through the nginx load balancer, which spreads them over all gateway
# instances. Because every instance shares one Redis bucket, the fleet must admit the
# limit, not limit x instances.
#
#   lower bound: LIMIT                (nothing wrongly rejected)
#   upper bound: LIMIT + token refill during the burst (token bucket only accrues
#                LIMIT/60 per second; the window algorithms stay at exactly LIMIT)
#
# Every response must also be decided by Redis: one answered by a failure mode (it carries
# X-RateLimit-Fallback) means a check timed out or Redis failed, which this check must not hide.
#
# Each route gets its own bucket (route id is part of the key). Run on a fresh stack.
# Needs curl >= 7.84 for %header{}.
set -euo pipefail

BASE_URL="${BASE_URL:-http://localhost:8080}"
API_KEY="${API_KEY:-free-demo-key}"
LIMIT="${LIMIT:-100}"
BURST="${BURST:-300}"
PARALLEL="${PARALLEL:-50}"

failed=0
for path in /anything /fixed-window/x /sliding-log/x /sliding-counter/x; do
  # Window algorithms reset at minute boundaries (epoch-aligned, Redis clock). A burst that
  # straddles one would legitimately admit twice. Redis runs on this host's clock, so
  # start each burst early in a minute.
  sec=$(date +%-S)
  if (( sec > 30 )); then
    echo "Waiting $((61 - sec)) s for the next minute to start..."
    sleep $((61 - sec))
  fi

  start=$(date +%s%N)
  # One line per request: status|X-RateLimit-Fallback
  results=$(seq 1 "$BURST" | xargs -P "$PARALLEL" -I{} \
    curl -s -o /dev/null -w '%{http_code}|%header{x-ratelimit-fallback}\n' -H "X-API-Key: $API_KEY" "$BASE_URL$path")
  elapsed_ms=$(( ($(date +%s%N) - start) / 1000000 ))

  ok=$(grep -c '^200|' <<<"$results" || true)
  limited=$(grep -c '^429|' <<<"$results" || true)
  other=$(( BURST - ok - limited ))
  fallback=$(grep -vc '|$' <<<"$results" || true)
  max=$(( LIMIT + (LIMIT * elapsed_ms + 59999) / 60000 ))

  verdict=PASS
  if (( ok < LIMIT || ok > max || other > 0 || fallback > 0 )); then verdict=FAIL; failed=1; fi
  printf '%-20s %4d x 200  %4d x 429  %d other  %d fallback  in %5d ms  (allowed %d..%d)  %s\n' \
    "$path" "$ok" "$limited" "$other" "$fallback" "$elapsed_ms" "$LIMIT" "$max" "$verdict"
  if (( other > 0 || fallback > 0 )); then
    # status|fallback mode, with counts: says what went wrong.
    grep -v -e '^200|$' -e '^429|$' <<<"$results" | sort | uniq -c | sed 's/^/    /'
  fi
done

exit "$failed"
