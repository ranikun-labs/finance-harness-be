#!/usr/bin/env bash
# PR 본문의 Spec·Jira 표기를 검사한다. 경고 전용이며 항상 exit 0이다. (RPL-272)
# 근거: shared-ai-architecture ADR-0008 §3.4 — 2주 경고 후 차단 전환은 별도 Owner 결정.
#
# 입력(환경변수, 워크플로가 env로 전달한다. run 블록에 ${{ }}를 직접 넣지 않는다):
#   PR_TITLE  PR 제목
#   PR_BODY   PR 본문
#   GITHUB_STEP_SUMMARY  설정되어 있으면 요약을 여기에 쓴다(선택)
set -uo pipefail

title="${PR_TITLE:-}"
body="${PR_BODY:-}"
problems=()

# 1) Spec: 줄 — 첫 번째 Spec: 줄의 값을 본다. 목록 기호(- )는 허용한다.
spec_line="$(printf '%s\n' "$body" | grep -m1 -E '^[[:space:]]*(-[[:space:]]+)?Spec:' || true)"
if [ -z "$spec_line" ]; then
  problems+=("spec|PR 본문에 'Spec:' 줄이 없습니다.|Spec: https://github.com/ranikun-labs/shared-ai-architecture/blob/main/docs/adr/ADR-0008-docs-repo-orchestration.md 처럼 관련 spec 링크를 적거나, Spec: 영향 없음 — (사유) 로 적으세요.")
else
  spec_value="$(printf '%s' "$spec_line" | sed -E 's/^[[:space:]]*(-[[:space:]]+)?Spec:[[:space:]]*//; s/[[:space:]]+$//')"
  if printf '%s' "$spec_value" | grep -qE 'https?://[^[:space:]<>]+'; then
    :
  elif [[ "$spec_value" == 영향\ 없음* ]]; then
    reason="${spec_value#영향 없음}"
    reason="$(printf '%s' "$reason" | sed -E 's/^[[:space:]:·—–=,.()-]+//; s/[[:space:]]+$//')"
    if [ -z "$reason" ]; then
      problems+=("spec|'Spec: 영향 없음'에 사유가 없습니다.|Spec: 영향 없음 — (사유, 예: 테스트 설정만 변경) 처럼 사유를 함께 적으세요.")
    fi
  else
    problems+=("spec|'Spec:' 값이 URL도 '영향 없음 + 사유'도 아닙니다.|Spec: https://... 링크 또는 Spec: 영향 없음 — (사유) 중 하나로 적으세요.")
  fi
fi

# 2) Jira 키 — 본문 또는 PR 제목에 RPL-<숫자>가 있어야 한다.
if ! printf '%s\n%s\n' "$title" "$body" | grep -qE 'RPL-[0-9]+'; then
  problems+=("jira|PR 제목과 본문 어디에도 Jira 키(RPL-<숫자>)가 없습니다.|PR 제목 끝에 (RPL-123) 형식으로 키를 붙이거나 본문 'Jira:' 줄에 적으세요.")
fi

notice="이 검사는 2주 경고 전용입니다. 차단 전환은 Owner 결정 후 별도로 적용합니다 (ADR-0008 §3.4)."

if [ "${#problems[@]}" -eq 0 ]; then
  echo "PR Spec·Jira 표기 검사: 경고 0건"
  summary="### PR Spec·Jira 표기 검사: 경고 0건"
else
  summary="### PR Spec·Jira 표기 검사: 경고 ${#problems[@]}건 (차단하지 않음)"$'\n'
  for entry in "${problems[@]}"; do
    msg="${entry#*|}"; msg="${msg%%|*}"
    fix="${entry##*|}"
    echo "::warning title=PR 표기 누락::${msg} ${fix}"
    summary+=$'\n'"- ${msg}"$'\n'"  - 수정 예시: ${fix}"
  done
fi
summary+=$'\n\n'"${notice}"

if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
  printf '%s\n' "$summary" >> "$GITHUB_STEP_SUMMARY"
fi

# 경고 전용: 어떤 경우에도 실패로 끝내지 않는다.
exit 0
