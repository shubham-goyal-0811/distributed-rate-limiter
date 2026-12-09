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

## Layout

```
gateway/              Spring Cloud Gateway app (Java 21, Maven)
  src/main/resources/scripts/   the Lua scripts, one per algorithm
deploy/nginx-lb/      nginx load balancer in front of the gateway instances
deploy/upstream/      mock upstream (nginx returning a fixed response)
docker-compose.yml    full local environment: 4 gateway instances, nginx, Redis, upstream
scripts/              smoke test, cross-instance check, (later) benchmark runners
.github/workflows/    CI
```

## Run

```bash
docker compose up --build --wait
curl -i -H "X-API-Key: free-demo-key" http://localhost:8080/anything
```

The `X-Gateway-Instance` response header shows which gateway instance served the request.

| Path | Algorithm | Identity |
|---|---|---|
| `/public/**` | token bucket | API key if sent, otherwise client IP |
| `/fixed-window/**` | fixed window | API key |
| `/sliding-log/**` | sliding window log | API key |
| `/sliding-counter/**` | sliding window counter | API key |
| everything else | token bucket | API key |

Demo keys: `free-demo-key` (FREE, 100/min), `paid-demo-key` (PAID, 1000/min).
Anonymous callers on `/public/**` get 20/min per IP.

## Build and test

```bash
cd gateway
./mvnw verify                      # 100 tests; Redis tests use Testcontainers
cd ..
./scripts/cross-instance-check.sh  # against a fresh `docker compose up` stack
```

## Results so far

These are correctness results. Latency and throughput numbers will come from the k6
benchmarks in a later milestone; none are claimed here.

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

### Algorithm behaviour at window boundaries

Pinned down by tests with a limit of 5 per 2 s window, aligned to Redis' clock:

| Scenario | Fixed window | Sliding log | Sliding counter |
|---|---|---|---|
| 5 requests late in a window, then more 600 ms later in the next window | 5 more admitted (10 in ~600 ms) | 0 admitted | 0 admitted |
| 5 requests at the very end of a window, then more 1.1 s later | — | 0 admitted (exact) | 2–3 admitted (approximation; estimate 2.5) |

The fixed window's 2x burst at a boundary and the sliding counter's approximation are
known trade-offs, kept visible as tests rather than hidden.
