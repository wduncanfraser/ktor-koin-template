# Continuous integration

CI checks every PR, merges go through a queue, and Dependabot keeps dependencies and images current. This doc covers what runs and what each piece needs.

## Checks

`.github/workflows/delivery.yml` runs:

- yamllint, actionlint and the Redocly contract lint;
- the API [breaking-change check](api.md#versioning) against `main`;
- detekt, with type resolution;
- unit and integration tests, with Kover coverage and test results uploaded to Codecov (`codecov.yml`; needs a `CODECOV_TOKEN` secret);
- API codegen drift: re-bundle the contracts, run `generateApi`, then `git diff`;
- DB codegen drift: run the migrations image's `dev` target (which rewrites the schema dump) and `jooqCodegen`, then `git diff`;
- image pin drift: `scripts/check-image-pins.sh`;
- Docker builds of the service and migrations images, each with a Trivy scan;
- `dependency-submission`, on pushes to `main`, which sends the resolved Gradle dependency graph to GitHub, so Dependabot alerts cover transitive dependencies.

The Trivy scans report their findings to code scanning (the Security tab) rather than failing the build. Uploading the report is best effort: a private repository needs GitHub Code Security to receive it, and without it the findings aren't reported.

`required-pr-checks` gathers the results into one status, for branch protection and the merge queue.

## Merge queue

Merges go through a [Mergify](https://mergify.com/) merge queue (`.mergify.yml`). Each PR is tested again against the latest `main` before it lands, so two PRs that passed on their own can't break `main` or leave `gradle.lockfile` out of date together.

- **Dependabot PRs** for a patch or minor update join the queue automatically once green.
- **Everything else** joins with a `@mergifyio queue` comment: major updates, updates without that metadata (such as compose image bumps), and all other PRs.
- **Setup.** The queue needs the Mergify GitHub App installed on the repository ([GitHub Marketplace](https://github.com/marketplace/mergify)). Without it, `.mergify.yml` does nothing and PRs are merged by hand.

## Dependabot fixups

Dependabot changes some files but not the files derived from them. `.github/workflows/dependabot-fixups.yml` brings those in line on Dependabot PRs and pushes the result to the PR branch:

- after a `gradle/libs.versions.toml` bump, it regenerates `gradle.lockfile`;
- after an image bump, it updates the copied image tags (next section).

Regenerating the lockfile runs the bumped Gradle plugins, so one job regenerates it without the push token and hands over only `gradle.lockfile`. A second job holds the token: it takes the lockfile, syncs the image tags with `scripts/check-image-pins.sh --fix` (this repo's script, which Dependabot doesn't change), and pushes. Both jobs work on the PR's head commit, so if Dependabot moves the branch in between, the push is rejected and the run for the new commit redoes it.

It pushes with a token stored as the Dependabot secret `DEPENDABOT_PUSH_TOKEN` (Settings → Secrets and variables → Dependabot): a fine-grained token with **Contents** and **Workflows** read and write on this repository. It needs Workflows because the copied tags include `.github/workflows/delivery.yml`'s, and GitHub refuses a push that changes a workflow without it. A push made with the default `GITHUB_TOKEN` wouldn't run CI again. Without the secret, the workflow skips with a warning; run `./gradlew dependencies --write-locks` or `scripts/check-image-pins.sh --fix` on the PR branch and push instead.

## Image pins

Container images are pinned in `compose.yaml` and the Dockerfiles, which Dependabot updates. That includes the contract tooling image `redocly/cli`, a `compose.yaml` service under a `tools` profile that `docker compose up` never starts; `contracts/lint.sh` and `contracts/build.sh` read its tag from there.

The tags are copied into the integration tests (`IntegrationTestBase`) and the workflow's `services:`, which Dependabot can't see. `scripts/check-image-pins.sh` fails CI (`lint-image-pins`) when a copy's tag differs, and `--fix` updates the copies.
