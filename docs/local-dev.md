# Running Tidepool locally

Everything on a Mac or Linux laptop, without AWS, GitHub or Slack. It runs the real server, deployer and job
runner against a k3d cluster. Only three things are swapped, by the `local` Spring profile (backlog L1a):

| On AWS | Locally |
|---|---|
| EKS, Traefik behind an NLB with TLS | k3d (k3s) with its built-in Traefik on `localhost:80`, plain `http` |
| ECR | A `registry:2` container on `localhost:5001` (`k3d-tidepool-registry:5001` inside the cluster) |
| `tide.yaml` read from each service's GitHub repo | `examples/<service>/tide.yaml`; `image` is pointed at the local registry |
| GitHub Actions builds | `scripts/local/build.sh <service> <tag>` by hand; `--build` fails with that hint |
| Sign in with Slack | Dev login: any name, no password |
| RDS | Postgres in Docker on `localhost:5433` |

## Prerequisites

`brew install colima docker docker-buildx k3d kubectl jq`, plus JDK 21 for Gradle. About 8 GiB of RAM for the VM.
`docker-buildx` is optional; without it `docker build` falls back to the legacy builder with a warning.

## Start

```bash
scripts/local/up.sh
```

This starts colima (4 CPU, 8 GiB), the registry, the k3d cluster `tidepool`, and Postgres. It then builds and
pushes the three example images as `main`. It is safe to run again. The first run takes about 5 minutes, mostly
on Gradle inside the example image builds.

```bash
scripts/local/server.sh
```

That serves the UI and API on <http://localhost:8080>. Sign in with any name; envs you create are owned by that
name. Env URLs are `http://<service>-<namespace>.tide.localhost`; `*.localhost` resolves to `127.0.0.1` without
any `/etc/hosts` entry.

## Try it

- **UI**: **New env** → pick `web` → create. It resolves `orders-api` and `payments-api` as dependencies, creates
  Postgres, Kafka and Redis, runs the migrate and seed Jobs, and reaches `READY` in about 3 minutes.
- **The example app**: open `http://web-<ns>.tide.localhost` and place an order. It shows `CREATED`, then `PAID`
  a few seconds later, after payments-api has handled the Kafka event.
- **A branch build**: `scripts/local/build.sh orders-api feature-x`, then create an env with `orders-api:feature-x`.
  The tag only names the image; the code is always the current `examples/` folder.
- **Smoke test** (API only): `TIDEPOOL_URL=http://localhost:8080 scripts/e2e/smoke.sh web`. The `local` profile
  trusts the `X-Tidepool-User` header the script sends.
- **kubectl**: the context is `k3d-tidepool`; `kubectl get ns -l app.kubernetes.io/managed-by=tidepool`.

Slack is off locally: without `tidepool.slack.app-token` and `bot-token` there is no bot. To try it with a test
workspace app (MVP.md §6.4), export `TIDEPOOL_SLACK_APPTOKEN` and `TIDEPOOL_SLACK_BOTTOKEN` (Spring's env-var form)
before `server.sh`.

## Stop

```bash
scripts/local/down.sh
```

This deletes the cluster with every env, the registry with its images, and the Postgres container.
`--stop-vm` also stops colima. Stopping only the server (Ctrl-C) leaves envs running; the reconciler catches
up when it starts again.

## Troubleshooting

| Symptom | Fix |
|---|---|
| `Cannot connect to the Docker daemon` | `colima start`, or export `DOCKER_HOST=unix://$HOME/.colima/default/docker.sock` |
| Env `FAILED` at `images`: no image for the tag | `scripts/local/build.sh <service> <tag>`, then **Retry** |
| `Can't reach the local registry at http://localhost:5001` | `scripts/local/up.sh` (the registry container stopped) |
| Pods in `ImagePullBackOff` | The cluster pulls from `k3d-tidepool-registry:5001`; `up.sh` creates the cluster with `--registry-use` for it. Recreate with `down.sh` then `up.sh` if the cluster predates the registry |
| URL gives 502/504 | Pod not ready yet, or a NetworkPolicy blocks Traefik: the `local` profile sets `traefik-namespace: kube-system` |
| Orders stay `CREATED` | `kubectl -n <ns> get pod kafka-0`. If `OOMKilled`, the server predates backlog L1b's heap fix; refresh the env |
| Server fails on start with a Postgres error | `docker start tidepool-postgres`; it listens on 5433 so it doesn't clash with a local 5432 |

Notes from the first full local run (2026-12-08) are in [test-results.md](test-results.md).
