# Local setup guide

Run all of Tidepool on a laptop, with no AWS, GitHub or Slack account. It runs the real server, deployer and job
runner against a k3d cluster, with the three example services in [`examples/`](../examples). The screenshots are
from a run from scratch on 2026-12-08 (macOS, Apple silicon). [test-results.md](test-results.md) has the
results.

## What runs where

The `local` Spring profile (backlog L1a) swaps only these:

| On AWS | Locally |
|---|---|
| EKS, Traefik behind an NLB with TLS | k3d (k3s) with its built-in Traefik on `localhost:80`, plain `http` |
| ECR | A `registry:2` container on `localhost:5001` (`k3d-tidepool-registry:5001` inside the cluster) |
| `tide.yaml` read from each service's GitHub repo | `examples/<service>/tide.yaml`; `image` is pointed at the local registry |
| GitHub Actions builds | `scripts/local/build.sh <service> <tag>` by hand; `--build` fails with that hint |
| Sign in with Slack | Dev login: any name, no password |
| RDS | Postgres in Docker on `localhost:5433` |
| Slack bot | Off; [step 9](#9-see-the-slack-messages-without-slack) shows its messages without a workspace |

## 0. Prerequisites

```bash
brew install colima docker docker-buildx k3d kubectl jq
```

You also need JDK 21 (for Gradle) and about 8 GiB of free RAM for the VM. `docker-buildx` is optional; without it,
`docker build` prints a "legacy builder" warning and still works.

## 1. Start the cluster, registry and database

```bash
scripts/local/up.sh
```

This starts colima (4 CPU, 8 GiB), creates the registry and the k3d cluster `tidepool` with Traefik on port 80,
starts Postgres for the server, then builds the three example images and pushes them as `main`. It's safe to run
again: each piece is created only when missing.

![down.sh then up.sh from scratch](testing/local-setup/1-down-up.jpg)

This run took 19 s because colima and Docker's build cache were already there. On a new machine, the first image
builds take a few minutes, mostly Gradle inside the example Dockerfiles.

Check what's running:

```bash
k3d cluster list && kubectl get nodes && curl -s localhost:5001/v2/_catalog
```

![Cluster, registry and containers](testing/local-setup/3-cluster.jpg)

## 2. Start Tidepool

```bash
scripts/local/server.sh
```

This runs the server from source with the `local` profile. Flyway creates the schema, and the `Local mode: …`
warning confirms where tide.yaml files and images come from. It's ready in a few seconds after Gradle compiles.

![Server startup](testing/local-setup/2-server.jpg)

## 3. Sign in

Open <http://localhost:8080> and sign in with any name. Envs you create are owned by that name.

![Sign in](testing/ui-sign-in.jpg)

![Empty env list](testing/ui-env-list-empty.jpg)

## 4. Create an env

Click **New env**, tick `web` and give it a name. The tag field suggests the tags in the registry. `web`'s
`tide.yaml` requires `orders-api`, which requires `payments-api`, Postgres, Kafka and Redis. All of them come
along on their own.

![New env form](testing/ui-new-env.jpg)

The env page follows the job. The status card refreshes on each event, and polls every 30 s while a step runs.

| Queued | Deploying | Ready |
|---|---|---|
| ![Queued](testing/ui-env-queued.jpg) | ![Deploying](testing/ui-env-deploying.jpg) | ![Ready](testing/ui-env-ready.jpg) |

It took 3m58s here. Kafka and Postgres start first, then payments-api's migrate Job and payments-api, then
orders-api's migrate and seed, orders-api, and web.

## 5. Look at it in the cluster

```bash
kubectl get ns -l app.kubernetes.io/managed-by=tidepool
kubectl -n checkout-demo get pods,svc,ingress
```

![The env's namespace](testing/local-setup/4-env-in-cluster.jpg)

Env URLs are `http://<service>-<namespace>.tide.localhost`. Anything under `*.localhost` resolves to `127.0.0.1`,
so no `/etc/hosts` entry is needed.

## 6. Use the example app

Open `http://web-checkout-demo.tide.localhost` and place an order. It's `CREATED` in orders-api, which publishes
`order-created` to Kafka. payments-api consumes it and publishes `order-paid`, and the order turns `PAID` a few
seconds later.

| Placing an order | Seconds later |
|---|---|
| ![Placing](testing/example-order-placing.jpg) | ![Paid](testing/example-web-orders-paid.jpg) |

## 7. Logs and actions

Each service has a **logs** link. **Follow** streams new lines.

![Logs](testing/ui-logs.jpg)

**Extend**, **Keep tonight**, **Refresh images**, **Refresh and reset data** and **Delete** are on the env
page. Each shows a notice and adds an event.

![Extend](testing/ui-extend.jpg)

## 8. A branch build, a failure and a retry

Ask for a tag that isn't in the registry, e.g. `web:feature-cart`. The env fails at `images` with a readable
reason and a **Retry from failed step** button.

![Failed env](testing/ui-env-failed.jpg)

Build that tag the way CI would push it, then press **Retry**:

```bash
scripts/local/build.sh web feature-cart
```

![build.sh](testing/local-setup/5-build-tag.jpg)

The job resumes from `images`, skipping `resolve`, and the env becomes READY with `web:feature-cart`. Its
database is its own: none of `checkout-demo`'s orders are in it.

![Retried and ready](testing/ui-env-retried-ready.jpg)

![Both envs](testing/ui-env-list.jpg)

The tag only names the image. Locally the code is always the current `examples/<service>` folder.

## 9. See the Slack messages without Slack

The bot's messages come from code that only talks to Slack through the `SlackApi` interface. `SlackPreviewIT` runs
the real commands, thread messages and `#tidepool-status` lines against a recording fake and writes them as an
HTML page:

```bash
./gradlew :server:integrationTest --tests '*SlackPreviewIT'
open server/build/slack-preview/index.html
```

Text and buttons are exactly what would be sent; the look only approximates Slack. A copy is in
[testing/slack-messages.html](testing/slack-messages.html).

| `/tide` commands | Thread message, edited in place |
|---|---|
| ![Commands](testing/slack/commands.jpg) | ![Thread](testing/slack/thread-message.jpg) |
| **`/tide help`** | **`#tidepool-status`** |
| ![Help](testing/slack/help.jpg) | ![Status channel](testing/slack/status-channel.jpg) |

To try the real bot, create a Slack app in a test workspace (MVP.md §6.4). Then export
`TIDEPOOL_SLACK_APPTOKEN` and `TIDEPOOL_SLACK_BOTTOKEN` (Spring's env-var form of `tidepool.slack.app-token` and
`bot-token`) before `server.sh`. Socket Mode needs no public URL.

## 10. Smoke test

```bash
TIDEPOOL_URL=http://localhost:8080 scripts/e2e/smoke.sh web
```

This goes through the API: create → READY → URLs answer → refresh → extend → delete. The `local` profile trusts
the `X-Tidepool-User` header the script sends. [Output of a passing run](testing/smoke-run.log).

## Stop

```bash
scripts/local/down.sh
```

This deletes the cluster with every env, the registry with its images, and the Postgres container.
`--stop-vm` also stops colima. Stopping only the server (Ctrl-C) leaves envs running; the reconciler catches up
when it starts again.

## Troubleshooting

| Symptom | Fix |
|---|---|
| `Cannot connect to the Docker daemon` | `colima start`, or export `DOCKER_HOST=unix://$HOME/.colima/default/docker.sock` |
| Env `FAILED` at `images`: "No image and no build for …" | `scripts/local/build.sh <service> <tag>`, then **Retry** ([step 8](#8-a-branch-build-a-failure-and-a-retry)) |
| `Can't reach the local registry at http://localhost:5001` | `scripts/local/up.sh` (the registry container stopped) |
| Pods in `ImagePullBackOff` | The cluster pulls from `k3d-tidepool-registry:5001`; `up.sh` creates the cluster with `--registry-use` for it. Recreate with `down.sh` then `up.sh` if the cluster predates the registry |
| URL gives 502/504 | Pod not ready yet, or a NetworkPolicy blocks Traefik: the `local` profile sets `traefik-namespace: kube-system` |
| URL gives `404 page not found` (plain text) | No route yet: the Ingress is created when the service deploys. `kubectl -n <ns> get ingress` |
| Orders stay `CREATED` | `kubectl -n <ns> get pod kafka-0`. If `OOMKilled`, the server predates backlog L1b's heap fix; refresh the env |
| Server fails on start with a Postgres error | `docker start tidepool-postgres`; it listens on 5433 so it doesn't clash with a local 5432 |
| Env page looks stuck | It refreshes on events and every 30 s; reload, or check `curl -H 'X-Tidepool-User: <you>' localhost:8080/api/v1/envs/<ns>` |
