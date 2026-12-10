# Distributed API Rate Limiter

A rate-limiting gateway built from first principles on Spring Cloud Gateway and Redis (Lua),
enforcing per-client, per-route limits consistently across N stateless gateway instances.

> Work in progress. Built milestone by milestone; full docs, architecture diagram and
> performance benchmarks land in later milestones.

## What works so far

- Four algorithms, each one atomic Lua script in Redis, selectable per route:
  token bucket, fixed window, sliding window log, sliding window counter.
- Caller identity per route: API key (`X-API-Key` → client and tier), client IP
  (trusted-proxy aware `X-Forwarded-For`, IPv6 bucketed per /64), or key-else-IP.
- Per-tier limits (ANONYMOUS / FREE / PAID) with per-route overrides.
- `RateLimit-Limit`, `RateLimit-Remaining`, `RateLimit-Reset` on every response;
  `429` with `Retry-After` and a JSON body when limited; `401` for missing or unknown keys.
- Every Redis key carries a TTL; all scripts use Redis `TIME`, never the instance's clock.
- Limits changeable at runtime through `/admin/limits`, with no restart: per client, per
  client and route, or per route and tier. Stored in Redis, pushed to every instance by
  pub/sub (details below).
- A chosen behaviour per route when Redis is down or slow: fail open, fail closed, or an
  in-memory limit per instance. Every check has a 20 ms timeout inside a circuit breaker
  (details below).

## Layout

```
gateway/              Spring Cloud Gateway app (Java 21, Maven)
  src/main/resources/scripts/   the Lua scripts, one per algorithm
deploy/nginx-lb/      nginx load balancer in front of the gateway instances
deploy/upstream/      mock upstream (nginx returning a fixed response)
docker-compose.yml    full local environment: 4 gateway instances, nginx, Redis, upstream
scripts/              smoke test, cross-instance, dynamic-config and chaos checks, (later) benchmarks
.github/workflows/    CI
```

## Run

```bash
docker compose up --build --wait
curl -i -H "X-API-Key: free-demo-key" http://localhost:8080/anything
```

The `X-Gateway-Instance` response header shows which gateway instance served the request.

| Path | Algorithm | Identity | If Redis is down |
|---|---|---|---|
| `/public/**` | token bucket | API key if sent, otherwise client IP | local fallback |
| `/fixed-window/**` | fixed window | API key | fail closed |
| `/sliding-log/**` | sliding window log | API key | fail open |
| `/sliding-counter/**` | sliding window counter | API key | local fallback |
| everything else | token bucket | API key | local fallback |

Demo keys: `free-demo-key` (FREE, 100/min), `paid-demo-key` (PAID, 1000/min).
Anonymous callers on `/public/**` get 20/min per IP.

## Changing limits at runtime

```bash
TOKEN=local-admin-token   # compose default; set ADMIN_TOKEN for anything non-local

# demo-free gets 5/min on /fixed-window/**, on every instance, from the next request on
curl -X PUT http://localhost:8080/admin/limits/clients/demo-free/routes/fixed-window   -H "X-Admin-Token: $TOKEN" -H 'Content-Type: application/json'   -d '{"limit": 5, "period": "1m"}'

curl -H "X-Admin-Token: $TOKEN" http://localhost:8080/admin/limits          # list
curl -X DELETE -H "X-Admin-Token: $TOKEN"   http://localhost:8080/admin/limits/clients/demo-free/routes/fixed-window  # undo
```

| Endpoint (`PUT` to set, `DELETE` to remove) | Applies to |
|---|---|
| `/admin/limits/clients/{clientId}/routes/{routeId}` | one client on one route |
| `/admin/limits/clients/{clientId}` | one client on every route |
| `/admin/limits/routes/{routeId}/tiers/{tier}` | every caller of one tier on one route |

The most specific limit wins: client + route, then client, then route + tier (Redis), then
route + tier (`application.yml`), then the tier default (`application.yml`). Clients are
addressed by client id, never by API key. Unknown route or client ids are rejected (404), so a
typo can't create an override that silently never applies. Only the limit and period are
dynamic; a route's algorithm and identity mode stay in `application.yml`, since switching
algorithm would discard every caller's current state.

How a change reaches every instance:

1. The admin call writes the override to one Redis hash (`rl:config:overrides`), then
   publishes on `rl:config:changed`.
2. Every instance is subscribed and reloads the whole hash into an immutable in-memory
   snapshot. Requests only read that snapshot, so overrides add no Redis call per request.
3. Pub/sub is fire-and-forget: a message sent while an instance is disconnected is lost. So
   each instance also reloads when its subscription (re)starts, and every 30 s
   (`ratelimiter.overrides.resync-interval`). That interval is the longest a missed change
   can go unseen.
4. If Redis is down when an instance starts, it starts on the `application.yml` limits
   after at most 5 s and catches up once Redis is back.

The admin API needs `X-Admin-Token` (`ADMIN_TOKEN`). With no token configured it is disabled
(403), so a deployment that forgets one is closed rather than open.

## When Redis is down or slow

Every rate check runs under a 20 ms timeout (Resilience4j `TimeLimiter`) inside a circuit
breaker. When a check errors, times out, or the breaker is open, the route's failure mode
answers instead (`ratelimiter.routes.<id>.failure-mode`):

| Failure mode | Response | Use it when |
|---|---|---|
| `FAIL_OPEN` (default) | forwarded, no `RateLimit-*` headers | an outage of the limiter must not become an outage of the API |
| `FAIL_CLOSED` | `503` with `Retry-After` | unlimited traffic is worse than none (e.g. an expensive or abusable endpoint) |
| `LOCAL_FALLBACK` | an in-memory token bucket on each instance at limit / N, with its own headers and `429` | you want to keep limiting, approximately |

Responses decided this way carry `X-RateLimit-Fallback: <mode>`. `FAIL_CLOSED` answers 503,
not 429: the caller didn't exceed anything, the limiter can't tell.

- **Circuit breaker.** Once at least 20 of the last 50 calls were made and half of them
  failed, the breaker opens and checks skip Redis for 5 s, so during an outage requests get the
  fallback at once instead of each waiting out the timeout. Then 5 trial calls decide whether
  to close it. Each instance has its own breaker.
- **Warm-up before ready.** The first rate check in a fresh JVM is slow (class loading, cold
  Lettuce and Reactor code paths, a NOSCRIPT round trip on a fresh Redis): 42–63 ms per gateway
  on the 4-instance stack, measured locally on 2026-12-10, well over the 20 ms timeout. A real
  request would get its route's failure mode, e.g. a 503 on a `FAIL_CLOSED` route. So each
  instance runs every limiter 100 times (`ratelimiter.warm-up.checks`) before it reports
  ready, through a throwaway guard with a 2 s timeout that can't trip the real breaker.
- **No replay.** Lettuce normally buffers commands while it reconnects and sends them later.
  Here it rejects them, so a burst of stale checks is never replayed into Redis afterwards. It
  retries the connection at least every second, so recovery doesn't wait on a long backoff.
- **`LOCAL_FALLBACK` is an approximation.** N is `ratelimiter.fallback.instances` (compose
  sets 4). The fleet stays near the real limit only if the load balancer spreads each caller
  evenly; each instance starts with a full bucket when the outage begins. The in-memory map is
  bounded: refilled buckets are swept, and past 100,000 buckets new callers are rejected.
- **A timed-out check may still run in Redis** after the gateway stopped waiting, using up
  quota the caller didn't get. That errs toward rejecting more, never toward admitting more.
- Readiness does not depend on Redis: whether to serve without it is the failure mode's call.
- This stack runs Redis without persistence, so a restarted Redis comes back empty: counters
  reset, and overrides set through `/admin/limits` are gone. In production that calls for
  persistence (AOF) or a replica.

## Build and test

```bash
cd gateway
./mvnw verify                      # 156 tests; Redis tests use Testcontainers
cd ..
./scripts/cross-instance-check.sh  # against a fresh `docker compose up` stack
./scripts/dynamic-config-check.sh  # same stack: an override set on one instance applies on all
./scripts/chaos-check.sh           # same stack: kills and restarts Redis
```

## Results so far

Correctness results, behaviour with Redis down, and an indicative latency for a single rate
check (last section). Gateway-level latency and throughput under load will come from the k6
benchmarks in a later milestone.

### Instances sharing Redis admit exactly the limit

`ConcurrencyCorrectnessTest` (runs in CI): 4 limiter instances, each with its own Redis
connection like separate gateway pods, and 64 threads sending 2,000 requests at one caller
with a limit of 200 per hour.

| Algorithm | Admitted | Over-admission |
|---|---|---|
| Token bucket | 200 / 2,000 | 0 |
| Fixed window | 200 / 2,000 | 0 |
| Sliding window log | 200 / 2,000 | 0 |
| Sliding window counter | 200 / 2,000 | 0 |

The test also asserts that every admitted request saw a different `remaining` value, so no
two instances ever acted on the same stale count.

For contrast, the control test `naiveReadThenWriteFromJavaOverAdmits` runs the same load
against a check done in Java (`GET`, compare, then `SET`) instead of in one script.
Measured locally on 2026-12-09:

| Naive GET-compare-SET | Admitted | Stored count at the end |
|---|---|---|
| 64 threads, 4 instances (5 runs) | **2,000 / 2,000** each run | 58 and 65 (two runs that printed it) |
| 1 thread (sanity check) | 200 / 2,000 | 200 |

With one thread the naive logic is correct. Under concurrency, instances read the same old
count and overwrite each other's increments: 2,000 requests were admitted while the stored
count only reached 58–65, so over 1,900 updates were lost. The test asserts over-admission and that
the stored count lags what was admitted. A single Lua script per check is what prevents this.

### End to end through the load balancer

`scripts/cross-instance-check.sh` (runs in CI): 300 concurrent requests per route for one
FREE caller (100/min), through nginx round-robin across all 4 gateway instances.
Measured locally on 2026-12-09 (Docker Desktop on Windows 11, Redis 7.4):

| Route | 200 | 429 | Burst duration | Allowed range |
|---|---|---|---|---|
| token bucket (`/anything`) | 113 | 187 | 8.5 s | 100–115 |
| fixed window | 100 | 200 | 8.4 s | 100–114 |
| sliding window log | 100 | 200 | 8.7 s | 100–115 |
| sliding window counter | 100 | 200 | 8.1 s | 100–114 |

The window algorithms admit exactly the limit. The token bucket's extra 13 are expected:
it refills continuously at 100/min, which adds about 14 tokens over an 8.5 s burst. Without
a shared counter, 4 instances would admit up to 400. The burst duration is dominated by
starting 300 `curl` processes from a shell, so it is not a latency measurement.

Re-run on 2026-12-10 with the 20 ms timeout and circuit breaker (see "When Redis is down or
slow") in the request path, same setup:

| Route | 200 | 429 | Burst duration | Allowed range |
|---|---|---|---|---|
| token bucket (`/anything`) | 114 | 186 | 8.8 s | 100–115 |
| fixed window | 100 | 200 | 12.0 s | 100–120 |
| sliding window log | 100 | 200 | 10.2 s | 100–117 |
| sliding window counter | 100 | 200 | 8.3 s | 100–114 |

Re-run again after adding the startup warm-up: 114 / 100 / 100 / 100 admitted (allowed ranges
100–116, 100–115, 100–116, 100–115; bursts 8.9–9.1 s). The script now also fails if any
response was decided by a fallback instead of Redis; there were none.

No circuit breaker changed state during these bursts (none logged a transition), so every
one of these requests was decided by Redis, not by a fallback.

### A limit change reaches every instance

`scripts/dynamic-config-check.sh` (runs in CI) sets an override of 20/min for one client
through the load balancer, so the `PUT` lands on one instance. After a 1 s pause, 100
concurrent requests go through nginx round-robin to all 4 instances.
Measured locally on 2026-12-10 (same setup as above):

| Check | Result |
|---|---|
| Admitted after the override | 20 of 100 (80 rejected with 429) |
| Instances that served the burst | 4 of 4 |
| Responses reporting `RateLimit-Limit: 20` | 100 of 100, allowed and rejected |
| After `DELETE`, responses reporting the configured 1000 | 8 of 8, from all 4 instances |

The periodic resync is 30 s, so the change could only have arrived within the 1 s pause by
pub/sub. `OverrideSyncTest` checks the same thing between two instances in-process, with the
resync set to one hour, and separately checks that the resync alone picks up a change whose
message was lost.

### Redis killed and restarted

`scripts/chaos-check.sh` (runs in CI) kills the Redis container under the 4-instance stack,
checks each failure mode through nginx, then starts Redis again.
Measured locally on 2026-12-10 (same setup as above), 5 runs on a freshly started stack:

| While Redis is down | Result (each of the 5 runs) | p99 per request |
|---|---|---|
| `FAIL_OPEN` (`/sliding-log`), 40 requests | 40 forwarded, all marked `FAIL_OPEN` | 9–11 ms |
| `FAIL_CLOSED` (`/fixed-window`), 40 requests | 40 × `503`, all marked `FAIL_CLOSED` | 6–8 ms |
| `LOCAL_FALLBACK` (`/sliding-counter`), 200 concurrent | 108 admitted: 27 per instance, 92 × `429` | 9–13 ms |

`LOCAL_FALLBACK` admitted 25 per instance (100 / 4) plus about 2 tokens each refilled during
the ~5 s burst; the check allows 90 up to 100 plus that refill. The p99s are `curl`'s total
time from a shell, so they include process start-up; they show no request waited for a
timeout, not what the gateway adds.

After Redis was started again, all 4 instances were back on Redis decisions after 0.5–1.6 s
in 4 of those runs and 5.0 s in the fifth. In the 4 runs where it was checked, every
instance's circuit breaker went `OPEN → HALF_OPEN → CLOSED` (the script now checks this on
every run). One more run, on a stack that had already been through an outage, took 4.5 s.
Recovery time depends on when the breaker's 5 s open wait ends relative to Redis coming back,
so it varies from run to run.

`RedisOutageTest` (runs in CI) covers the other kind of outage: Redis paused (`docker pause`),
so the connection stays up but nothing answers and every check runs into the timeout. It
checks each failure mode, that the breaker opens and then answers without waiting for the
timeout, and that it closes again once Redis resumes.

### Algorithm behaviour at window boundaries

Pinned down by tests with a limit of 5 per 2 s window, aligned to Redis' clock:

| Scenario | Fixed window | Sliding log | Sliding counter |
|---|---|---|---|
| 5 requests late in a window, then more 600 ms later in the next window | 5 more admitted (10 in ~600 ms) | 0 admitted | 0 admitted |
| 5 requests at the very end of a window, then more 1.1 s later | — | 0 admitted (exact) | 2–3 admitted (approximation; estimate 2.5) |

The fixed window's 2x burst at a boundary and the sliding counter's approximation are
known trade-offs, kept visible as tests rather than hidden.

### Time taken by one rate check (indicative)

`CheckLatencyBenchmark` (opt-in, not part of the normal build) times one rate check from
Java: the call through Lettuce, the network hop to Redis, the Lua script, and the reply
mapped to a decision. A plain Redis `PING` over the same connection is the baseline for
the network round trip alone. 5,000 warm-up calls, then 20,000 measured sequential calls
per row, all on the allowed path.

```bash
cd gateway
./mvnw test -Dtest=CheckLatencyBenchmark -Dbenchmark=true
```

Measured on 2026-12-09: AMD Ryzen 5 5600H, 14 GB RAM, Windows 11, Redis 7.4 in Docker
Desktop (Testcontainers), JVM on the host. Ranges are across 3 runs, in microseconds:

| Operation | p50 | p90 | p99 | p99.9 |
|---|---|---|---|---|
| Redis `PING` (network round trip only) | 493–506 | 548–578 | 709–774 | 1,103–1,254 |
| Token bucket check | 644–645 | 715–717 | 911–924 | 1,360–1,473 |
| Fixed window check | 643–649 | 716–728 | 889–987 | 1,380–1,450 |
| Sliding window log check | 648–659 | 718–759 | 902–992 | 1,346–1,540 |
| Sliding window counter check | 642–652 | 714–735 | 883–958 | 1,284–1,510 |

How to read this:

- **The round trip dominates.** A check costs about 0.65 ms at the median here, and about
  0.5 ms of that is the bare round trip to Redis. Redis in Docker Desktop on Windows sits
  behind a VM network hop, so this round trip is larger than you'd typically see with
  Redis on the same network as the gateway. Your figure will be roughly your own Redis round
  trip plus the difference shown here.
- **The script itself adds about 0.15 ms at the median**, including argument encoding and
  reply decoding. The four algorithms are within run-to-run noise of each other.
- **Not measured here:** latency under concurrent load, and what the gateway adds to a full
  HTTP request with vs. without the limiter. Those come from the k6 benchmarks in a later
  milestone.
