# DEV release

Run the `Finance DEV release` workflow manually on `dev`. The native tests run against the dispatch SHA before the shared workflow builds `Dockerfile` from the repository root. Leave `deploy_enabled` false to publish only; true requests deployment of the published digest to DEV. The workflow also supports automatic publication and deployment after a push to `dev`, including a merge. The exact pushed SHA is tested and passed to the shared workflow as `deploy_ref: dev`, which checks that it is still the current `dev` tip before deployment; a newer push supersedes the older run. Manual dispatch does not run that tip check, so reruns and rollbacks are not blocked. Neither path deploys PROD or runs Terraform.

To redeploy the same commit, use `workflow_dispatch` on `dev` rather than re-running a previous run. A re-run reuses the old run's inputs and can fail the stale-commit check once a newer push exists.

Migration gate: the shared workflow skips the DEV deploy when a change under `src/main/resources/db/migration/` lies between the operator-confirmed SHA in the repository variable `DB_APPLIED_SHA_FINANCE` and the tested SHA. Publication still runs. When that variable is empty or not an ancestor of the tested SHA, every deploy is skipped. After running the migration, an operator updates `DB_APPLIED_SHA_FINANCE` to the migrated commit SHA, then redeploys by running `workflow_dispatch` on `dev` with `deploy_enabled=true`. That deploys the current `dev` tip; do not re-run an earlier run (see above). This workflow does not run migrations.

Automatic releases are disabled until all three variables `FINANCE_DEV_AUTO_RELEASE_ENABLED`, `FINANCE_DEV_OIDC_READY`, and `FINANCE_DEV_MIGRATION_CONTRACT_READY` are exactly `true` in the `dev-finance-auto-release` GitHub environment. Protect that environment with branch restrictions (`dev` only). If you add required reviewers to this environment, a run waiting for approval holds the gate and blocks the next automatic release until it is approved or cancelled. Keep these variable names unset at repository and organization scope, since GitHub resolves variables from those scopes as well. Restrict who can modify environment variables and workflow files. A missing or different value fails the automatic run before tests, publication, or deployment. Manual `dev` dispatch remains independent of this gate.

Before setting the readiness variables, owners must establish and verify the DEV publisher and deployer OIDC trust for the shared workflow's `dev-finance-publish` and `dev-finance-deploy` environments, including the expected immutable repository subject, and agree on a migration contract covering compatibility, execution, verification, and rollback for each release. This workflow does not run migrations or establish their ordering. Do not enable the gate until these controls, the first deployment, and any required migration have been reviewed and completed through the authorized process.

Activation order:

1. Configure the `dev-finance-auto-release` environment: restrict deployment branches to `dev` only, set `DB_APPLIED_SHA_FINANCE`, and leave the three readiness variables unset or not `true`.
2. Create `dev` from the reviewed `main` and protect it (restrict direct pushes). This push is intentionally rejected at the gate and does not deploy, because the readiness variables are not all `true`.
3. Run `workflow_dispatch` on `dev` with `deploy_enabled=true` for the first deployment and migration verification.
4. Only after that, set all three readiness variables to `true`.

Warning: a push to `dev` is the DEV deployment trigger only when all three readiness variables are `true`. If all three are `true` when a push to `dev` happens, publication and deployment start immediately. If any one is not `true`, the push fails at the gate and does not deploy.

The shared `platform-infra` workflow must be published and protected. The caller is pinned to `ee4c93c21a3df7d63517c1cb931fd3b917f106f0`; publish and retain that exact commit before enabling releases. Configure the required DEV GitHub environments, access controls, OIDC roles and AWS resources separately; this file alone does not provision or authorize them. A successful release is not evidence that the product journey has been validated.
