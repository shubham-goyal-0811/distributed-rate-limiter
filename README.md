# Distributed API Rate Limiter

A rate-limiting gateway built from first principles on Spring Cloud Gateway and Redis (Lua),
enforcing per-client, per-route limits consistently across N stateless gateway instances.

> Work in progress. Built milestone by milestone; full docs, architecture diagram and
> benchmark results land in later milestones.

## Layout

```
gateway/              Spring Cloud Gateway app (Java 21, Maven)
deploy/nginx-lb/      nginx load balancer in front of the gateway instances
deploy/upstream/      mock upstream (nginx returning a fixed response)
docker-compose.yml    full local environment
scripts/              smoke test and (later) benchmark runners
.github/workflows/    CI
```

## Run

```bash
docker compose up --build
curl -i http://localhost:8080/anything
```

The `X-Gateway-Instance` response header shows which gateway instance served the request.

## Build and test the gateway alone

```bash
cd gateway
./mvnw verify
```
