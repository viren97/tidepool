# Test results

The latest full run, on 2026-12-08, of everything that can run without a real AWS account. How each layer works
is in [e2e-test-plan.md](e2e-test-plan.md). Every CI run also publishes its own results: see the run's summary
and its **test-reports** artifact (README "Testing").

## 1. Unit and integration tests

`./gradlew test integrationTest` on macOS (Apple silicon, colima). Integration tests use Postgres 17 and k3s in
Testcontainers. Made with [`scripts/ci/test-summary.sh`](../scripts/ci/test-summary.sh):

| Module | Task | Tests | Failed | Skipped | Time (s) |
|---|---|---:|---:|---:|---:|
| core | test | 165 | 0 | 0 | 1 |
| server | integrationTest | 55 | 0 | 0 | 162 |
| server | test | 116 | 0 | 0 | 4 |
| examples/orders-api | test | 1 | 0 | 0 | 0 |
| examples/payments-api | test | 1 | 0 | 0 | 0 |

**338 tests, 0 failed.**

## 2. Local end to end (k3d)

Setup: [local-dev.md](local-dev.md). colima 0.10.3, k3d 5.9.0 (k3s v1.36.4), the three `examples/` services
built from this commit and pushed to the local registry.

| # | Check | Result |
|---|---|---|
| 1 | `scripts/local/up.sh` from nothing | Pass. Cluster, registry, Postgres and the three images |
| 2 | Smoke test `smoke.sh web`: create → READY → URLs → refresh → extend → delete | **Pass** ([output](testing/smoke-run.log)). READY in about 2½ min with Postgres, Kafka, Redis, both migrate Jobs, payments-api, orders-api, web, in that order |
| 3 | `web` pulls in `orders-api` and `payments-api` and only the deps they declare | Pass. One namespace with exactly those pods |
| 4 | Example app: place an order in `http://web-<ns>.tide.localhost` | **Pass after a fix.** The order turns PAID in a few seconds over Kafka ([screenshot](testing/example-web-orders-paid.jpg)). First run: orders stayed CREATED; see "Found" |
| 5 | UI: sign in, list, new-env form, env page with live job steps, logs, actions | Pass ([local-dev.md](local-dev.md) steps 3–8) |
| 6 | Refresh redeploys in dependency order and re-runs the migrate Jobs | Pass (step 2's output) |
| 7 | Missing image tag (`web:nope`) | Pass. `FAILED` at `images`: "No image and no build for web:nope. Retry with --build. Newest tags: main" |

### Found

- **Kafka was OOMKilled in every env** (fixed in backlog L1b). The `apache/kafka` image defaults to a 1 GiB
  heap; the namespace LimitRange gives containers 512Mi. The broker restarted about every minute, consumers
  kept disconnecting, and no order ever became PAID. It would have happened on EKS too. Now
  `KAFKA_HEAP_OPTS=-Xms256m -Xmx256m`, with a unit test.
- On macOS bash 3.2 the smoke test's inline JSON was split by brace expansion (400 from the API). Fixed in L1b.
- `GET /envs` shows a whitelabel 405 (the list is `/`). Listed in MVP.md §11 v1.0.x with the other follow-ups.

### Second run from scratch, through the UI

`down.sh`, then `up.sh` and `server.sh`, then everything through the browser as a sample user. Each step with
its screenshots is in the [local setup guide](local-dev.md).

| # | Check | Result |
|---|---|---|
| 8 | `down.sh` then `up.sh` on a machine that had run it before | Pass. 19 s with colima and the build cache warm ([transcript](testing/local-setup/transcript.txt)) |
| 9 | Server starts on the empty database | Pass. Flyway applies 5 migrations; started in 2.2 s |
| 10 | Create `web` from the **New env** form; the tag field suggests `main` from the registry | Pass. READY in 3m58s |
| 11 | Order placed in the shop's own form | Pass. CREATED, then PAID a few seconds later |
| 12 | Logs with **Follow**, **Extend** notice and event | Pass |
| 13 | `web:feature-cart` before it's built, then `build.sh web feature-cart` and **Retry from failed step** | Pass. FAILED at `images` with the reason; the retry resumed at `images` and reached READY |
| 14 | Two envs are isolated | Pass. `cart-feature` has its own seeded orders and none of `checkout-demo`'s |

Found: the env page's live updates didn't include the `retried` event, so after **Retry** the page caught up only
on its 30 s poll. Fixed in backlog L4.

## 3. Slack bot, without Slack

`SlackPreviewIT` runs the real `/tide` commands, the requester's thread message in each state, the off-hours
warning and the `#tidepool-status` lines through a recording fake Slack API. It renders them to
[testing/slack-messages.html](testing/slack-messages.html). Text and buttons are what the bot sends; the look only
approximates Slack.

| Commands | Thread message | Status channel |
|---|---|---|
| ![Commands](testing/slack/commands.jpg) | ![Thread](testing/slack/thread-message.jpg) | ![Status](testing/slack/status-channel.jpg) |

Found: `/tide up order-api` (a typo) answers "Creating asha-order-main" and only fails when the job resolves
the service. Checking names against the catalog before queueing is in MVP.md §11 v1.0.x.

## 4. Not run yet

- **Slack in a real workspace** (Socket Mode connection, button clicks, mentions): integration tests and the
  preview above use a fake Slack API. Needs a test workspace (acceptance checklist rows 5–6).
- **GitHub builds** (waiting for a run, `--build` dispatch): integration tests with a fake GitHub only. Needs the
  example workflows pushing to a real ECR (rows 3–3c).
- **AWS** (Terraform apply, EKS, ECR, NLB/TLS, RDS): validated in CI with `terraform validate` and Helm lint
  only. The **e2e** workflow runs the same smoke test on a test EKS once one exists.
- **Off-hours destroy and morning recreate on a real clock**: integration tests with a fixed clock only (row 6).
