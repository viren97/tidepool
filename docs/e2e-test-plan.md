# End-to-end test plan

How to check that Tidepool meets MVP.md §1's definition of done on a real cluster. There are three layers:

| Layer | Where | Runs |
|---|---|---|
| Unit and integration tests | `./gradlew build integrationTest` (Postgres and k3s in Testcontainers) | Every PR (CI) |
| Smoke test | [`scripts/e2e/smoke.sh`](../scripts/e2e/smoke.sh): create → READY → URLs → refresh → extend → delete through the API | By hand: locally ([local-dev.md](local-dev.md)) or on the test EKS with the **e2e** workflow |
| Acceptance checklist | The table below, by a person with Slack and a browser | Before a release, on the test EKS |

## Smoke test

`smoke.sh` talks to the REST API as user `e2e` (the `X-Tidepool-User` header), so the install must have
`e2e.trustUserHeader: true` in its Helm values. **Only on a test install**: with it on, anyone who can reach the
API can act as anyone. It needs `curl`, `jq` and `kubectl` pointed at the env cluster.

```bash
TIDEPOOL_URL=http://localhost:8080 scripts/e2e/smoke.sh web
```

Variables: `E2E_NAMESPACE` (default `e2e-<hhmmss>`), `E2E_READY_TIMEOUT` (seconds, default 1200),
`E2E_CURL_OPTS` (e.g. `-k` for a self-signed certificate), `E2E_USER`. On failure it deletes the env it created.

### On the test EKS (GitHub Actions)

The **e2e** workflow (`.github/workflows/e2e.yml`) runs only when started by hand (**Actions → e2e → Run
workflow**) with the cluster name, region, Tidepool's namespace and the service to bring up. It assumes the
role in the repo variable `E2E_ROLE_ARN` with GitHub OIDC, port-forwards to `svc/tidepool-server` and runs the
smoke test. It never installs or changes infrastructure; the cluster and Tidepool must already be there
(setup guide, MVP.md §6).

The role needs `eks:DescribeCluster`, and an EKS access entry that can port-forward in Tidepool's namespace and
read namespaces and pods.

## Acceptance checklist

Run on the test EKS with the example services (`examples/`) built and pushed. Tick each row with the date.

| # | MVP §1 | Steps | Expected |
|---|---|---|---|
| 1 | Deploy | `/tide up orders-api web --name accept-1` with images in ECR | Namespace `accept-1`; Postgres, Kafka, Redis only; migrate and seed Jobs succeed; payments-api, orders-api, web in that order; `READY` in under 5 min |
| 1b | Deploy | Open `https://web-accept-1.<domain>`, place an order | Order shows CREATED, then PAID within seconds (Kafka round trip) |
| 2 | Many envs | Run the smoke test 10 times in parallel with different `E2E_NAMESPACE` | All pass; `kubectl get ns -l app.kubernetes.io/managed-by=tidepool` lists 10; an orders-api pod can't reach another env's Postgres (`nc -z postgres.<other-ns>.svc 5432` fails) |
| 3 | Builds | Push a branch to orders-api, immediately `/tide up orders-api:<branch> --name accept-3` | `WAITING_FOR_BUILD` with the current job/step and run link, then continues to `READY` when the run succeeds |
| 3b | Builds | Same with a branch whose build fails | `FAILED` with the run link |
| 3c | Builds | `/tide up orders-api:pr-<n> --build` for a PR with no run | A run starts (workflow_dispatch with `tag`), env waits for it |
| 4 | UI | Sign in with Slack; list, create (form), env page, refresh, extend, keep, delete, logs with follow | Each works; the env page updates live; URLs open |
| 5 | Slack | Every command in MVP §8; buttons on the thread message | One thread message per env, edited in place; buttons act; `#tidepool-status` gets created/waiting/ready/failed/expiring/deleted lines in one thread per env |
| 5b | TTL | `/tide up web --ttl 1h`, wait | `expiring` line before, env deleted after |
| 6 | Off-hours | Schedule with `end` a few minutes ahead; one env plain, one with `--recreate-morning`, one kept with `/tide keep <ns> --tonight` | Warning 30 min before (or at creation if later) with a mention; plain env destroyed (`SLEEPING_DESTROYED`), kept env untouched, morning one `READY` again before `start` with the same digests; nightly summary in `#tidepool-status` |
| 6b | Off-hours | `/tide schedule <ns> --set always-on` | No destroy that night |
| J1 | Failures | Break a migration (bad SQL in seed) and `/tide up` | `FAILED` at the migrate Job with a readable reason; fix the image, press **Retry** → resumes from the failed step |
