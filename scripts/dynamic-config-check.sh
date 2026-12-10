#!/usr/bin/env bash
# Dynamic config across the cluster, against a running `docker compose up` stack.
#
#   1. The admin API refuses a request without the token.
#   2. A limit override is set with one PUT through the load balancer, so it reaches ONE
#      gateway instance; pub/sub must carry it to the other three.
#   3. A concurrent burst through nginx (round-robin over all instances) must admit exactly
#      the new limit, and every response, from every instance, must report it.
#   4. DELETE restores the configured limit on every instance.
#
# Uses the PAID demo client on the sliding-log route: an exact rolling window (no boundary
# effects) and a bucket no other check touches. Needs curl >= 7.84 for %header{}.
set -euo pipefail

BASE_URL="${BASE_URL:-http://localhost:8080}"
ADMIN_TOKEN="${ADMIN_TOKEN:-local-admin-token}"
API_KEY="paid-demo-key"
CLIENT_ID="demo-paid"
ROUTE_ID="sliding-log"
PATH_UNDER_TEST="/sliding-log/dynamic-check"
CONFIGURED_LIMIT=1000
NEW_LIMIT=20
BURST=100
PARALLEL=25
INSTANCES=4
OVERRIDE_URL="$BASE_URL/admin/limits/clients/$CLIENT_ID/routes/$ROUTE_ID"

failed=0
check() { # check <description> <condition result: 0 = pass>
  if [[ "$2" == 0 ]]; then echo "PASS  $1"; else echo "FAIL  $1"; failed=1; fi
}

# One line per request: status|serving instance|RateLimit-Limit.
burst() { # burst <count> <parallel>
  seq 1 "$1" | xargs -P "$2" -I{} curl -s -o /dev/null -H "X-API-Key: $API_KEY" \
    -w '%{http_code}|%header{x-gateway-instance}|%header{ratelimit-limit}\n' "$BASE_URL$PATH_UNDER_TEST"
}

code=$(curl -s -o /dev/null -w '%{http_code}' "$BASE_URL/admin/limits")
check "admin API without token -> 401 (got $code)" "$([[ "$code" == 401 ]]; echo $?)"

code=$(curl -s -o /dev/null -w '%{http_code}' -X PUT "$OVERRIDE_URL" \
  -H "X-Admin-Token: $ADMIN_TOKEN" -H 'Content-Type: application/json' \
  -d "{\"limit\":$NEW_LIMIT,\"period\":\"1m\"}")
check "PUT override $CLIENT_ID on $ROUTE_ID = $NEW_LIMIT/min -> 200 (got $code)" "$([[ "$code" == 200 ]]; echo $?)"

# Pub/sub delivers in milliseconds; 1 s leaves room for a slow CI runner. (The periodic
# resync is 30 s, so a pass here cannot come from it.)
sleep 1

results=$(burst "$BURST" "$PARALLEL")
ok=$(grep -c '^200|' <<<"$results" || true)
limited=$(grep -c '^429|' <<<"$results" || true)
instances=$(awk -F'|' '{print $2}' <<<"$results" | sort -u | grep -c . || true)
wrong_limit=$(awk -F'|' -v l="$NEW_LIMIT" '$3 != l' <<<"$results" | grep -c . || true)

check "burst of $BURST admitted exactly $NEW_LIMIT (got $ok x 200, $limited x 429)" \
  "$([[ "$ok" == "$NEW_LIMIT" && "$limited" == $((BURST - NEW_LIMIT)) ]]; echo $?)"
check "responses came from all $INSTANCES instances (got $instances)" "$([[ "$instances" == "$INSTANCES" ]]; echo $?)"
check "every response reported RateLimit-Limit $NEW_LIMIT ($wrong_limit did not)" "$([[ "$wrong_limit" == 0 ]]; echo $?)"
if [[ "$wrong_limit" != 0 ]]; then
  awk -F'|' -v l="$NEW_LIMIT" '$3 != l' <<<"$results" | sort | uniq -c
fi

code=$(curl -s -o /dev/null -w '%{http_code}' -X DELETE "$OVERRIDE_URL" -H "X-Admin-Token: $ADMIN_TOKEN")
check "DELETE override -> 204 (got $code)" "$([[ "$code" == 204 ]]; echo $?)"
sleep 1

# Sequential, so nginx's round-robin visits every instance.
results=$(burst $((INSTANCES * 2)) 1)
instances=$(awk -F'|' '{print $2}' <<<"$results" | sort -u | grep -c . || true)
restored=$(awk -F'|' -v l="$CONFIGURED_LIMIT" '$1 == 200 && $3 == l' <<<"$results" | grep -c . || true)
check "after DELETE all $INSTANCES instances back to $CONFIGURED_LIMIT ($restored/$((INSTANCES * 2)) responses, $instances instances)" \
  "$([[ "$restored" == $((INSTANCES * 2)) && "$instances" == "$INSTANCES" ]]; echo $?)"

exit "$failed"
