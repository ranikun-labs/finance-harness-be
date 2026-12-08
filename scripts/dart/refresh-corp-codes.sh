#!/usr/bin/env bash
# DART corpCode.xml에서 상장사(stock_code가 있는 회사)만 추려 회사 사전 리소스를 갱신한다.
#
# 사용: FINANCE_DART_API_KEY=<키> scripts/dart/refresh-corp-codes.sh
# 결과: src/main/resources/finance/dart/corp-codes.tsv (종목코드, 고유번호, 회사명 TSV)
#
# 주의
# - 키는 환경변수로만 받는다. 키는 curl 설정 파일(0600, 임시 디렉터리)로 넘겨 프로세스 목록과 로그에 남기지 않는다.
# - 출력에 키를 쓰지 않는다. 실패 시 DART 상태 코드와 메시지만 보인다.
# - 이 스크립트를 실행하면 리소스 파일이 바뀐다. 결과를 검토한 뒤 커밋한다.
set -euo pipefail

: "${FINANCE_DART_API_KEY:?FINANCE_DART_API_KEY 환경변수가 필요합니다}"

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
OUT="$ROOT/src/main/resources/finance/dart/corp-codes.tsv"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

printf 'url = "https://opendart.fss.or.kr/api/corpCode.xml?crtfc_key=%s"\n' "$FINANCE_DART_API_KEY" > "$WORK/curl.conf"
chmod 600 "$WORK/curl.conf"
curl -sS --max-time 120 -K "$WORK/curl.conf" -o "$WORK/corpCode.bin"

# 내려받은 파일은 신뢰하지 않는다. zip이 아니면 DART 오류 응답이므로 상태 코드만 보여준다.
# 인터프리터는 -I(격리 모드)로 실행하고, 파일은 인자로만 넘긴다.
python3 -I - "$WORK/corpCode.bin" "$WORK/corp-codes.tsv" <<'PY'
import re
import sys
import zipfile
import xml.etree.ElementTree as ET

src, dst = sys.argv[1], sys.argv[2]

if not zipfile.is_zipfile(src):
    text = open(src, "rb").read(4096).decode("utf-8", "replace")
    status = re.search(r"<status>(\d+)</status>", text)
    message = re.search(r"<message>([^<]*)</message>", text)
    sys.exit(
        "DART 응답이 zip이 아닙니다. status=%s message=%s"
        % (status.group(1) if status else "?", message.group(1) if message else "?")
    )

with zipfile.ZipFile(src) as zf:
    names = [n for n in zf.namelist() if n.lower().endswith(".xml")]
    if len(names) != 1:
        sys.exit("zip 안의 XML 파일 수가 예상과 다릅니다.")
    root = ET.fromstring(zf.read(names[0]))

rows = {}
for node in root.iter("list"):
    stock = (node.findtext("stock_code") or "").strip()
    if not stock:
        continue  # 비상장 회사는 제외한다.
    corp = (node.findtext("corp_code") or "").strip()
    name = " ".join((node.findtext("corp_name") or "").split())
    if not re.fullmatch(r"\d{6}", stock) or not re.fullmatch(r"\d{8}", corp) or not name:
        sys.exit("형식이 맞지 않는 행이 있어 중단합니다.")
    if stock in rows:
        sys.exit("종목코드 중복이 있어 중단합니다.")
    rows[stock] = (corp, name)

with open(dst, "w", encoding="utf-8", newline="\n") as f:
    f.write("stock_code\tcorp_code\tcorp_name\n")
    for stock in sorted(rows):
        corp, name = rows[stock]
        f.write("%s\t%s\t%s\n" % (stock, corp, name))
print("상장사 %d건 추출" % len(rows))
PY

# 추출 결과를 검증한 뒤 원자적으로 교체한다.
mv "$WORK/corp-codes.tsv" "$OUT.tmp"
mv "$OUT.tmp" "$OUT"
echo "갱신 완료: ${OUT#"$ROOT"/}"
