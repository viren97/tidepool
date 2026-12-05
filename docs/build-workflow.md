# Service build workflow

Each service repo calls Tidepool's reusable workflow (`.github/workflows/build-push-ecr.yml`, MVP.md §4.3).
Put this in the service repo as `.github/workflows/build.yml`:

```yaml
name: build
# Tidepool finds the run for an image tag by `tidepool.tag=<tag>` in the run name (MVP.md §4.1).
# GitHub ignores `run-name` in called workflows, so it has to be set here.
run-name: >-
  build tidepool.tag=${{ inputs.tag || (github.event_name == 'pull_request' && format('pr-{0}', github.event.pull_request.number)) || github.ref_name }}
on:
  push: { branches: [main, "feature/**"], tags: ["v*"] }
  pull_request:
  workflow_dispatch:
    inputs:
      tag:
        description: Image tag Tidepool asked for (set by `/tide up … --build`)
        required: false
        type: string
permissions: { id-token: write, contents: read }
jobs:
  build:
    uses: <org>/tidepool/.github/workflows/build-push-ecr.yml@v1
    with:
      ecr-repository: orders-api
      aws-region: ap-south-1
      aws-role-arn: arn:aws:iam::<acct>:role/github-ecr-push
      tag: ${{ inputs.tag }}
```

What it pushes:

| Trigger | Tags |
|---|---|
| Push to a branch | `sha-<7>`, `<branch-slug>` (`feature/Cart_v2` → `feature-cart-v2`) |
| Pull request | `sha-<7>`, `pr-<number>` (built from the PR's head commit) |
| Release tag | `sha-<7>`, `<tag>` |
| `workflow_dispatch` from Tidepool | `sha-<7>`, `<branch-slug>`, and the `tag` input (e.g. `pr-42`) |

For a branch push the run name carries the branch name as is (`feature/Cart_v2`); Tidepool slugs it before
comparing, so it matches the `feature-cart-v2` tag.

Inputs: `ecr-repository`, `aws-region`, `aws-role-arn` (required); `tag`, `context` (`.`), `dockerfile`
(`Dockerfile`), `runs-on` (`ubuntu-latest`; set it for self-hosted runners). Outputs: `tags`, `digest`.
