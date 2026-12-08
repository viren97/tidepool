# Tidepool build backlog

The MVP from [MVP.md](MVP.md), broken into **commit-sized chunks**. Each chunk:

- is **one commit**, small (aim for ≤ ~300 changed lines),
- leaves `./gradlew build` green,
- includes tests for any logic it adds,
- never creates or changes real cloud resources. Terraform is written and validated (`terraform validate`), never applied.

**Workflow:** every chunk goes on its own branch `chunk/<id>-<slug>` (e.g. `chunk/b3-namespace-naming`)
and gets its own pull request. Nothing is pushed straight to `main`. If an earlier chunk's PR is still
open, the next chunk is **stacked** on that branch (PR base = that branch), with at most 3 open chunk
PRs at a time. Merge stacked PRs oldest first, using **merge commit or rebase, not squash**, so the
PRs stacked on top don't conflict.

Chunks are done **top to bottom**. Ticking one: `- [x] … (YYYY-MM-DD)`.
If a chunk turns out bigger than ~300 lines, split it into `a`/`b` sub-items here and do only the first part.

Tests that need Docker (Testcontainers: Postgres, k3s) are tagged `integration`. They run in GitHub
Actions CI, and locally only when Docker is available.

---

## A. Project skeleton
- [x] A1. Gradle multi-module skeleton (`core`, `server`), Kotlin 2.x, JVM 21 toolchain (foojay auto-provisioning), Gradle wrapper, empty Spring Boot 4 app that starts (2026-11-27)
- [x] A2. GitHub Actions `ci.yml`: `./gradlew build` on push and PR, integration tests included (Docker available on runners) (2026-11-27)
- [x] A3. Actuator health/readiness endpoints + a first `@SpringBootTest`; `integration` test tag wired into Gradle (`./gradlew test` = unit only, `./gradlew integrationTest` = Docker tests); add `integrationTest` to `ci.yml` (2026-11-28)

## B. Core domain (`core` module)
- [x] B1. `tide.yaml` data classes + Jackson YAML parsing + sample fixtures for the three example services (2026-11-29)
- [x] B2. `tide.yaml` validation (Bean Validation) with field-path error messages + tests (2026-11-29)
- [x] B3. Namespace naming rules: format, length, reserved names, auto-name from user/service/tag, `-2` suffixing + tests (2026-12-02)
- [x] B4. Value templating (`{{ postgres.url }}`, `{{ services.x.url }}`, `{{ services.x.internalUrl }}`) + tests (2026-12-03)
- [x] B5. Resolver part 1: expand required services recursively, default tags, cycle detection + tests (2026-12-05)
- [x] B6. Resolver part 2: merge infra (one Postgres with a DB per service, union of Kafka topics, one Redis) + tests (2026-12-05)
- [x] B7. Command grammar parser for all Slack commands in MVP.md §8, with "did you mean" suggestions + tests (2026-12-05)
- [x] B8. Schedule model + evaluator (timezone, working days/hours, holidays, warnBefore, graceAfterCreate, keep-tonight) + tests, including daylight-saving cases (2026-12-05)

## C. Deployer (fabric8 manifest builders)
- [x] C1. Namespace builder: labels, annotations (owner, expires-at, services, schedule) + ResourceQuota + LimitRange (2026-12-05)
- [x] C2. NetworkPolicy builder: same-namespace + Traefik ingress only (2026-12-05)
- [x] C3. Postgres builder: StatefulSet, Service, credentials Secret, one DB per service (init script) (2026-12-05)
- [x] C4. Redis builder: Deployment + Service (2026-12-05)
- [x] C5. Kafka builder: single-node KRaft StatefulSet + Service + topic-creation Job (2026-12-05)
- [x] C6. Service builder: Deployment + Service from `tide.yaml` (rendered env, probes, resources, image pinned by digest) (2026-12-05)
- [x] C7. Migrate/seed Job builder (2026-12-05)
- [x] C8. Route builder: Traefik routes for `<svc>-<ns>.<baseDomain>` (2026-12-05)
- [x] C9. Deployer orchestration: apply in order, wait for readiness, report step progress (unit tests with fabric8 mock server) (2026-12-05)
- [x] C10. Deployer integration test against k3s (Testcontainers, `integration` tag) (2026-12-05)

## D. Integrations
- [x] D1. `ImageRegistry` interface + ECR implementation (`DescribeImages`, tag → digest) + fake for tests (2026-12-05)
- [x] D2. GitHub App auth: JWT → installation token, cached and refreshed (2026-12-05)
- [x] D3. GitHub builds: find the run for a tag/PR/branch (`tidepool.tag=` run name), read jobs and steps → progress model (2026-12-05)
- [x] D4. GitHub `workflow_dispatch` for `--build` + reading `tide.yaml` at a commit (2026-12-05)
- [x] D5. GitHub webhook endpoint with HMAC verification for `workflow_run` / `workflow_job` (2026-12-05)

## E. Server (state, jobs, API)
- [x] E1. Flyway schema: `envs`, `env_recipes`, `jobs`, `job_steps`, `events` (2026-12-05)
- [x] E2. Spring Data JDBC repositories + Testcontainers Postgres test (2026-12-05)
- [x] E3. Job runner: claim with `FOR UPDATE SKIP LOCKED`, virtual-thread executor, retries, resume after restart (2026-12-05)
- [x] E4a. Create-env job logic: resolve → check images → wait for build → deploy → ready, behind small interfaces, unit-tested with fakes (2026-12-05)
- [x] E4b. Create-env wiring: Spring beans and config for the Kubernetes, ECR and GitHub clients, JDBC-backed env state, integration test (2026-12-05)
- [x] E5a. Refresh and recreate jobs: the deploy job generalised over CREATE/REFRESH/RECREATE, `--reset-data`, finished migrate Jobs replaced (2026-12-05)
- [x] E5b. Extend and delete jobs: TTL extension capped at `maxTtl`, namespace deletion guarded by the managed-by label (2026-12-05)
- [x] E6a. REST API `/api/v1/envs*` (MVP.md §8): create, list, get, refresh, extend, delete as queued jobs (2026-12-05)
- [x] E6b. REST API `/api/v1/services*` and env logs (MVP.md §8) (2026-12-05)
- [x] E7. Event bus + SSE endpoint `/api/v1/envs/{ns}/events` (2026-12-05)
- [x] E8. TTL reaper (`@Scheduled`), with expiring/expired events (2026-12-05)
- [x] E9. Off-hours scheduler: warn events, destroy with recipe saved, `SLEEPING_DESTROYED` state (2026-12-05)
- [x] E10. Recreate (manual + morning auto-recreate) from the saved recipe, `--latest` option (2026-12-05)
- [x] E11. Reconciler: Tidepool-labelled namespaces vs DB, flag orphans (2026-12-05)
- [x] E12. Quotas: per-user and cluster-wide env limits, clear errors (2026-12-05)

## F. Web UI (Thymeleaf + htmx)
- [x] F1. "Sign in with Slack" (Spring Security OAuth2/OIDC) + layout template (2026-12-05)
- [x] F2. Env list page (namespace, owner, status, TTL, schedule, URLs) (2026-12-05)
- [x] F3. Create form: service picker, tag picker with build status, name, TTL, schedule, recreate-morning (2026-12-08)
- [x] F4a. `keep --tonight` in the service and API (`POST /api/v1/envs/{ns}/keep`), with the weekly per-user limit (2026-12-08)
- [x] F4b. Env detail page: live steps via SSE, build progress + links, URLs, actions (refresh/extend/keep/recreate/delete) (2026-12-08)
- [x] F5. Log view per service (follow mode) (2026-12-08)

## G. Slack
- [x] G1. Bolt for Java in Socket Mode wired into Spring; `/tide help` (2026-12-08)
- [x] G2. `/tide up`, `ls`, `status`, `urls` via the command parser → REST layer (2026-12-08)
- [x] G3. Live thread message: one message updated with `chat.update` on each event (2026-12-08)
- [x] G4. Buttons: Open, Extend 24h, Refresh, Delete (with confirm), Keep tonight, Recreate (2026-12-08)
- [x] G5. `#tidepool-status` notifier + per-service `notify.channel` + nightly summary (2026-12-08)
- [x] G6a. `/tide refresh`, `extend`, `down` (with a confirm button), `logs`, `keep`, `recreate` (2026-12-08)
- [x] G6b. `/tide schedule`, `services`, `images`, `builds`; the requester's Slack timezone for `requester` schedules (2026-12-08)

## H. Infra and packaging (written + validated, never applied by automation)
- [x] H1. Reusable workflow `.github/workflows/build-push-ecr.yml` (OIDC, tag conventions, `tidepool.tag=` run name) (2026-12-05)
- [x] H2. Terraform: VPC + EKS (managed node group, Cluster Autoscaler, EBS CSI, Pod Identity) (2026-12-05)
- [x] H3. Terraform: ECR repos + lifecycle rules + GitHub OIDC role `github-ecr-push` (2026-12-05)
- [x] H4. Terraform: Route53 + ACM wildcard + Traefik behind NLB (2026-12-05)
- [x] H5. Terraform: RDS Postgres + Secrets Manager entries + `tidepool-server` and `tidepool-viewers` roles (2026-12-05)
- [x] H6. Helm chart `deploy/helm/tidepool` + server image via `bootBuildImage` (2026-12-05)
- [x] H7. `terraform validate` + `helm lint` steps in CI (2026-12-05)

## I. Examples (`tidepool-examples` repo)
- [x] I1. `payments-api`: Spring Boot skeleton, Postgres + Kafka consumer/producer, `tide.yaml` (2026-12-08)
- [x] I2. `orders-api`: REST + Postgres migrations/seed + Redis cache + Kafka, calls payments-api, `tide.yaml` (2026-12-08)
- [x] I3. `web`: static frontend configured from env vars at startup, `tide.yaml` (2026-12-08)
- [x] I4. Build workflows per service with path filters, calling the reusable workflow (2026-12-08)

## J. Hardening
- [x] J1a. Step timeouts with a heartbeat while a step runs; readable failure reasons (2026-12-08)
- [x] J1b. Retry a failed job from its failed step (API, UI button, Slack button) (2026-12-08)
- [x] J2. End-to-end test plan + GitHub Actions job against a test EKS (manual trigger only) (2026-12-08)
- [x] J3. Docs: setup guide checked against the real code, troubleshooting section (2026-12-08)

## L. Local development (not in MVP.md §11; added to test everything without AWS or GitHub)
- [x] L1a. Local mode in the server: tide.yaml from folders, a Docker registry v2 in place of ECR, no GitHub builds, `http` env URLs (2026-12-08)
- [x] L1b. `scripts/local` (colima + k3d + registry + Postgres), smoke-test fixes, Kafka heap fix found by the first local run (2026-12-08)
- [x] L2. Publish test results: docs/test-results.md with screenshots, CI test summary and reports on every run, README "Testing" (2026-12-08)
- [x] L3. MVP.md §11: v1.0.x follow-ups found while building and testing (2026-12-08)
- [x] L4. Local setup guide with screenshots, Slack messages rendered without Slack, `retried` live update on the env page (2026-12-08)
