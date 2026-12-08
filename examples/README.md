# Example services

Three small services that show how a team plugs into Tidepool. Each folder stands in for its own repo:
it has a `tide.yaml` at the root, a `Dockerfile`, and a build workflow in `.github/workflows/`
(`example-<service>.yml`, path-filtered to the folder).

| Service | What it shows |
|---|---|
| [`payments-api`](payments-api) | Spring Boot, Postgres with Flyway migrations (`--migrate-only`), Kafka consumer and producer |
| [`orders-api`](orders-api) | REST, Postgres migrations and seed data, Redis cache, Kafka, calls `payments-api` |
| [`web`](web) | Static frontend that reads its backend URL from an env var at startup |

The flow: `web` → `POST /orders` on `orders-api` → `order-created` on Kafka → `payments-api` records the
payment → `order-paid` → `orders-api` marks the order paid.

Bring them all up with one command: `/tide up web` (web requires orders-api, which requires payments-api).

Build one locally (Gradle runs inside Docker, no JDK needed):

```bash
docker build -t payments-api:main examples/payments-api
```

`docs/local-dev.md` runs all three in a local k3d cluster.
