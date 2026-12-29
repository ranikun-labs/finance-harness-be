# DEV release

Run the `Finance DEV release` workflow manually on `dev`. The native tests run against the dispatch SHA before the shared workflow builds `Dockerfile` from the repository root. Leave `deploy_enabled` false to publish only; true requests deployment of the published digest to DEV. The workflow also supports automatic publication and deployment after a push to `dev`, including a merge. The exact pushed SHA is tested and passed to the shared workflow as `deploy_ref: dev`, which checks that it is still the current `dev` tip before deployment; a newer push supersedes the older run. Manual dispatch does not run that tip check, so reruns and rollbacks are not blocked. Neither path deploys PROD or runs Terraform.

To redeploy the same commit, use `workflow_dispatch` on `dev` rather than re-running a previous run. A re-run reuses the old run's inputs and can fail the stale-commit check once a newer push exists.

Migration gate: the image is always published, but the DEV deploy is blocked and the run fails when the operator-confirmed SHA in the repository variable `DB_APPLIED_SHA_FINANCE` is empty, is not an ancestor of the tested SHA, or when a change under `src/main/resources/db/migration/` lies between that SHA and the tested SHA. A stale value with no migration change in between still deploys. After running the migration, an operator updates `DB_APPLIED_SHA_FINANCE` to the migrated commit SHA, then redeploys by running `workflow_dispatch` on `dev` with `deploy_enabled=true`. That deploys the current `dev` tip; do not re-run an earlier run (see above). This workflow does not run migrations.

Deploy result values (the `deploy_outcome` of the release run): `deployed` means the rollout was verified live. `registered` is a success, but the new revision is not running yet and starts on the next wake. `woken_unverified` means the new version was applied but not verified, so the run fails. `superseded` and `publish_only` finish green without a deploy. `blocked_migration` fails the run. For a rerun, follow the `workflow_dispatch` rule in this file, not the general re-run guidance.

Automatic releases are disabled until all three variables `FINANCE_DEV_AUTO_RELEASE_ENABLED`, `FINANCE_DEV_OIDC_READY`, and `FINANCE_DEV_MIGRATION_CONTRACT_READY` are exactly `true` in the `dev-finance-auto-release` GitHub environment. Protect that environment with branch restrictions (`dev` only). If you add required reviewers to this environment, a run waiting for approval holds the gate and blocks the next automatic release until it is approved or cancelled. Keep these variable names unset at repository and organization scope, since GitHub resolves variables from those scopes as well. Restrict who can modify environment variables and workflow files. If `FINANCE_DEV_AUTO_RELEASE_ENABLED` is unset or `false`, automatic releases are intentionally off: the run passes the gate without tests, publication, or deployment, and its summary says "자동 배포 꺼짐: 배포하지 않음". A green run is not proof of a deployment. 변수를 꺼도 이미 관문을 통과한 실행과 그 재실행은 막지 못한다. 진행 중이면 취소한다. Any other value of `FINANCE_DEV_AUTO_RELEASE_ENABLED` (for example a typo) fails the run before tests, publication, or deployment. When it is `true`, a missing or non-`true` readiness variable also fails the run before tests, publication, or deployment. Manual `dev` dispatch remains independent of this gate.

Before setting the readiness variables, owners must establish and verify the DEV publisher and deployer OIDC trust for the shared workflow's `dev-finance-publish` and `dev-finance-deploy` environments, including the expected immutable repository subject, and agree on a migration contract covering compatibility, execution, verification, and rollback for each release. This workflow does not run migrations or establish their ordering. Do not enable the gate until these controls, the first deployment, and any required migration have been reviewed and completed through the authorized process.

Activation order:

1. Configure the `dev-finance-auto-release` environment: restrict deployment branches to `dev` only, and leave the three readiness variables unset or not `true`. Set `DB_APPLIED_SHA_FINANCE` as a repository variable, not in the environment: the release job is a reusable call and cannot read environment variables.
2. Create `dev` from the reviewed `main` and protect it (restrict direct pushes). This push does not deploy: with `FINANCE_DEV_AUTO_RELEASE_ENABLED` unset or `false` the run finishes green without tests, publication, or deployment.
3. Run `workflow_dispatch` on `dev` with `deploy_enabled=true` for the first deployment and migration verification.
4. Only after that, set all three readiness variables to `true`.

Warning: a push to `dev` is the DEV deployment trigger only when all three readiness variables are `true`. If all three are `true` when a push to `dev` happens, publication and deployment start immediately. If `FINANCE_DEV_AUTO_RELEASE_ENABLED` is unset or `false`, the run finishes green and does not deploy. In every other case where one of the three is not `true`, the run fails at the gate and does not deploy.

The shared `platform-infra` workflow must be published and protected. The caller is pinned to `ff5e5c66fe1a7d96fb083129b016e13ff9042064` (RPL-249: an empty `DB_APPLIED_SHA_FINANCE` or a migration block now fails the release run instead of showing success); publish and retain that exact commit before enabling releases. Configure the required DEV GitHub environments, access controls, OIDC roles and AWS resources separately; this file alone does not provision or authorize them. A successful release is not evidence that the product journey has been validated.

## DB 변경이 있을 때 (RPL-249)

이 절은 DEV에 DB 마이그레이션이 필요한 변경을 배포할 때의 절차다. 이미지 배포와 DB 적용은 분리되어 있다. 이 workflow는 마이그레이션을 실행하지 않는다. 이 절은 자동 배포를 켜기 전의 기준이다. 백업과 적용 명령이 정해지기 전에는 이 절만으로 `FINANCE_DEV_MIGRATION_CONTRACT_READY`를 `true`로 바꾸지 않는다.

책임
- 마이그레이션 파일 작성과 검수: Finance 담당.
- DEV 적용: 공통 인프라 담당이 Owner 승인을 받은 뒤에만 한다.
- 이미 DEV에 적용된 마이그레이션 파일은 고치지 않는다. 수정이 필요하면 새 마이그레이션을 추가한다.

순서
1. 변경 후 스키마를 먼저 적용하므로, 서비스가 지금 가리키는 정의의 이미지(0대여도 다음 기동 때 뜬다)가 변경된 새 스키마에서도 동작하는지 확인한다. 이 저장소는 `ddl-auto: validate`(`src/main/resources/application.yml`)라서 스키마가 엔티티와 맞지 않으면 기동이 실패한다. 동작하지 않는 변경은 두 단계로 나눈다. 먼저 호환되는 추가 변경(예: 새 컬럼 추가, 기본값 허용)을 적용하고, 이전 이미지가 동작함을 확인한 뒤 나머지를 다음 배포에 넣는다.
2. 자동 복구 대상은 고를 수 없고 항상 배포 직전 정의다. 서비스의 현재 정의와 새 정의의 바탕(Terraform 기준 표시가 있는 최신 정의, 없으면 현재 정의) 중 하나라도 관리자 비밀을 쓰면 배포하지 않는다. 먼저 관리자 비밀이 없는 정의로 정상 기동을 확인한다. 공용 workflow는 이를 검사하지 않으므로 배포 직전에 사람이 다시 확인한다.
3. `dev`에 병합한다. 자동 배포 변수(`FINANCE_DEV_AUTO_RELEASE_ENABLED`)가 비었거나 `false`면 자동 배포는 의도적으로 꺼진 상태다. 이때 `Finance DEV release` 실행은 실패가 아니다. 관문은 통과하고 테스트·이미지 게시·DEV 배포를 건너뛰며, 실행 요약에 "자동 배포 꺼짐: 배포하지 않음"이 남는다. 이 실행을 배포 성공으로 읽지 않는다. 변수가 `true`가 아닌 다른 값(오타 등)이면 실행은 실패한다. 변수가 `true`인데 `FINANCE_DEV_OIDC_READY` 또는 `FINANCE_DEV_MIGRATION_CONTRACT_READY`가 `true`가 아니면 실패한다. 자동 배포가 켜져 있고 마이그레이션 경로가 기준 SHA와 테스트 SHA 사이에 있으면 DEV 배포는 막히고 실행은 `blocked_migration`으로 실패 표시된다. 이 경우 이미지는 게시된다. 수동 실행(`workflow_dispatch`, `deploy_enabled=true`)은 게시와 배포를 함께 한다.
4. 백업과 되돌릴 방법을 확인한다. 표준 백업 절차는 정해지지 않았다. 첫 DB 변경 전에 승인받아 정한다.
5. 승인 요청에 적용할 `dev` 커밋의 전체 40자리 SHA와 마이그레이션 파일 목록을 적는다. 이 SHA는 병합 뒤 `dev`에 생긴 커밋이어야 한다. 리뷰 브랜치의 SHA는 rebase 병합으로 바뀌므로 쓰지 않는다. 승인 뒤에 들어온 변경은 새로 승인받는다.
   - 추천 적용 절차(백업, 적용 주체, 적용 명령, 점검 항목)는 Owner 결정 전이므로 이 문서에 확정으로 쓰지 않는다. 적용 절차가 정해지기 전에는 새 마이그레이션 적용을 하지 않는다. 이미 적용이 확인된 DB의 기준값 등록은 막지 않는다. 이때도 실제 적용이 확인된 SHA만 쓴다.
6. Owner 승인을 받는다. 승인 기준은 5번의 SHA와 파일 목록이다.
7. 승인된 인프라 담당이 승인된 SHA를 체크아웃해 승인된 마이그레이션 파일만 적용한다. 표준 적용 명령은 정해지지 않았다. 첫 DB 변경 전에 승인받아 정한다.
8. 적용 확인: Flyway 이력에서 승인된 버전이 모두 성공이고 실패 기록이 없어야 한다. 일부만 적용됐으면 기준값을 바꾸지 않고 멈춰서 보고한다.
9. 확인된 뒤에만 저장소 변수 `DB_APPLIED_SHA_FINANCE`를 실제 적용한 그 SHA(전체 40자리)로 갱신한다. 최신 `dev` SHA를 적지 않는다.
10. `dev`에서 `workflow_dispatch`를 `deploy_enabled=true`로 실행한다. 이전 실행을 재실행하지 않는다(위의 재배포 규칙).
11. 결과 확인: `deployed`만 완료다. `registered`는 등록만 된 상태이므로, 서비스를 깨워 새 정의가 정상 기동하는 것을 확인해야 완료다. 이 확인이 실패하면 workflow가 되돌려 주지 않으므로 멈추고 Owner에게 보고한다.

기준값 규칙 (공용 workflow의 실제 동작)
- 값이 비었거나, 40자리 소문자 16진수가 아니거나, 0으로만 된 값이거나, 저장소에 없는 값이거나, 테스트 SHA의 조상이 아니면 배포는 막히고 실행은 실패한다.
- 기준값 이후 마이그레이션 경로 변경이 없으면 배포는 진행된다.
- 공용 workflow에는 SSM 파라미터로 기준값을 읽는 입력도 있지만, 이 저장소의 caller는 쓰지 않는다. 전환 여부는 정해지지 않았다.

실패 시
- 공용 workflow는 라이브 롤아웃이 검증되지 않은 채 실패하면 직전 작업 정의로 자동 복구를 시도한다. 이미지는 자동 복구될 수 있다. 복구 대상은 2번의 배포 직전 정의다.
- DB는 그대로다. DDL은 이미지 복구로 취소되지 않는다. 그래서 1번을 통과한 변경만 적용한다.
- DB는 자동으로 되돌리지 않는다. 적용 후 실패하면 멈추고 Owner에게 보고한다.
- 배포가 실패하면 자동 배포 변수(`FINANCE_DEV_AUTO_RELEASE_ENABLED` 등)를 `false`로 바꿔 다음 push를 막는다. 적용된 DB에 맞는 기준값은 되돌리지 않는다.
- 관리자 비밀을 쓰는 옛 작업 정의로 되돌리지 않는다.
