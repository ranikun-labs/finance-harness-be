# DEV release

Run the `Finance DEV release` workflow manually on `dev`. The native tests run against the dispatch SHA before the shared workflow builds `Dockerfile` from the repository root. Leave `deploy_enabled` false to publish only; true requests deployment of the published digest to DEV. The workflow also supports automatic publication and deployment after a push to `dev`, including a merge. The exact pushed SHA is tested and passed to the shared workflow as `deploy_ref: dev`, which checks that it is still the current `dev` tip before deployment; a newer push supersedes the older run. Manual dispatch does not run that tip check, so reruns and rollbacks are not blocked. Neither path deploys PROD or runs Terraform.

To redeploy the same commit, use `workflow_dispatch` on `dev` rather than re-running a previous run. A re-run reuses the old run's inputs and can fail the stale-commit check once a newer push exists.

Migration gate: the image is always published, but the DEV deploy is blocked and the run fails when the operator-confirmed SHA in the repository variable `DB_APPLIED_SHA_FINANCE` is empty, is not an ancestor of the tested SHA, or when a change under `src/main/resources/db/migration/` lies between that SHA and the tested SHA. A stale value with no migration change in between still deploys. After running the migration, an operator updates `DB_APPLIED_SHA_FINANCE` to the migrated commit SHA, then redeploys by running `workflow_dispatch` on `dev` with `deploy_enabled=true`. That deploys the current `dev` tip; do not re-run an earlier run (see above). This workflow does not run migrations.

Deploy result values (the `deploy_outcome` of the release run): `deployed` means the rollout was verified live. `registered` is a success, but the new revision is not running yet and starts on the next wake. `woken_unverified` means the new version was applied but not verified, so the run fails. `superseded` and `publish_only` finish green without a deploy. `blocked_migration` fails the run. For a rerun, follow the `workflow_dispatch` rule in this file, not the general re-run guidance.

Automatic releases are disabled until all three variables `FINANCE_DEV_AUTO_RELEASE_ENABLED`, `FINANCE_DEV_OIDC_READY`, and `FINANCE_DEV_MIGRATION_CONTRACT_READY` are exactly `true` in the `dev-finance-auto-release` GitHub environment. Protect that environment with branch restrictions (`dev` only). If you add required reviewers to this environment, a run waiting for approval holds the gate and blocks the next automatic release until it is approved or cancelled. Keep these variable names unset at repository and organization scope, since GitHub resolves variables from those scopes as well. Restrict who can modify environment variables and workflow files. A missing or different value fails the automatic run before tests, publication, or deployment. Manual `dev` dispatch remains independent of this gate.

Before setting the readiness variables, owners must establish and verify the DEV publisher and deployer OIDC trust for the shared workflow's `dev-finance-publish` and `dev-finance-deploy` environments, including the expected immutable repository subject, and agree on a migration contract covering compatibility, execution, verification, and rollback for each release. This workflow does not run migrations or establish their ordering. Do not enable the gate until these controls, the first deployment, and any required migration have been reviewed and completed through the authorized process.

Activation order:

1. Configure the `dev-finance-auto-release` environment: restrict deployment branches to `dev` only, and leave the three readiness variables unset or not `true`. Set `DB_APPLIED_SHA_FINANCE` as a repository variable, not in the environment: the release job is a reusable call and cannot read environment variables.
2. Create `dev` from the reviewed `main` and protect it (restrict direct pushes). This push is intentionally rejected at the gate and does not deploy, because the readiness variables are not all `true`.
3. Run `workflow_dispatch` on `dev` with `deploy_enabled=true` for the first deployment and migration verification.
4. Only after that, set all three readiness variables to `true`.

Warning: a push to `dev` is the DEV deployment trigger only when all three readiness variables are `true`. If all three are `true` when a push to `dev` happens, publication and deployment start immediately. If any one is not `true`, the push fails at the gate and does not deploy.

The shared `platform-infra` workflow must be published and protected. The caller is pinned to `ff5e5c66fe1a7d96fb083129b016e13ff9042064` (RPL-249: an empty `DB_APPLIED_SHA_FINANCE` or a migration block now fails the release run instead of showing success); publish and retain that exact commit before enabling releases. Configure the required DEV GitHub environments, access controls, OIDC roles and AWS resources separately; this file alone does not provision or authorize them. A successful release is not evidence that the product journey has been validated.

## DB 변경이 있을 때 (RPL-249)

이 절은 DEV에 DB 마이그레이션이 필요한 변경을 배포할 때의 절차다. 이미지 배포와 DB 적용은 분리되어 있다. 이 workflow는 마이그레이션을 실행하지 않는다. 자동 배포를 켜기 전의 기준이다.

책임
- 마이그레이션 파일 작성과 검수: Finance 담당.
- DEV 적용: 공통 인프라 담당이 Owner 승인을 받은 뒤에만 한다.
- 이미 DEV에 적용된 마이그레이션 파일은 고치지 않는다. 수정이 필요하면 새 마이그레이션을 추가한다.

순서
1. 이 변경이 이전 버전과 함께 동작하는지 확인한다. 마이그레이션 적용 전 스키마에서도 이전 이미지가 뜨는지 본다.
2. `dev`에 병합한다. `src/main/resources/db/migration/` 변경이 기준 SHA와 테스트 SHA 사이에 있으면 DEV 배포는 막히고, 실행은 `blocked_migration`으로 실패 표시된다. 이미지는 게시된다.
3. 백업과 되돌릴 방법을 확인한다. 표준 백업 절차는 정해지지 않았다. 첫 DB 변경 전에 승인받아 정한다.
4. Owner 승인을 받는다.
5. 승인된 인프라 담당이 마이그레이션을 적용한다. 표준 적용 명령은 정해지지 않았다. 첫 DB 변경 전에 승인받아 정한다.
6. 적용 결과를 확인한다.
7. 저장소 변수 `DB_APPLIED_SHA_FINANCE`를 적용한 커밋의 전체 40자리 SHA로 갱신한다. 적용을 확인한 뒤에만 바꾼다.
8. `dev`에서 `workflow_dispatch`를 `deploy_enabled=true`로 실행한다. 이전 실행을 재실행하지 않는다(위의 재배포 규칙).

기준값 규칙 (공용 workflow의 실제 동작)
- 값이 비었거나, 40자리 소문자 16진수가 아니거나, 0으로만 된 값이거나, 저장소에 없는 값이거나, 테스트 SHA의 조상이 아니면 배포는 막히고 실행은 실패한다.
- 기준값 이후 마이그레이션 경로 변경이 없으면 배포는 진행된다.
- 공용 workflow에는 SSM 파라미터로 기준값을 읽는 입력도 있지만, 이 저장소의 caller는 쓰지 않는다. 전환 여부는 정해지지 않았다.

실패 시
- 이미지를 되돌려도 DB는 되돌아가지 않는다. DDL은 이미지 롤백으로 취소되지 않는다.
- 공용 workflow는 라이브 롤아웃이 검증되지 않은 채 실패하면 직전 작업 정의로 복구를 시도한다. DB 변경과 관련된 실패에서는 자동 되돌리기를 하지 않고 멈춰서 보고한다.
- 관리자 비밀을 쓰는 옛 작업 정의로 되돌리지 않는다.
