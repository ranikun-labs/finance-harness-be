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

# 상장사 행 중 건너뛴 행의 비율 상한(%). 넘으면 DART 형식이 바뀌었거나 응답이 깨진 것으로 보고 기존 파일을 두고 중단한다.
# 분모는 전체 행이 아니라 상장사 행이다. 비상장 행은 건너뛰기 대상이 아니므로 비율에 넣으면 기준이 무의미해진다.
MAX_SKIPPED_PERCENT=1

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
OUT="$ROOT/src/main/resources/finance/dart/corp-codes.tsv"
WORK="$(mktemp -d)"
# 결과는 출력 파일과 같은 디렉터리의 임시 파일에 쓴 뒤 rename한다. 다른 파일시스템(/tmp)을 거치면 복사가 되어 원자적이지 않다.
STAGED="$(mktemp "$OUT.XXXXXX")"
trap 'rm -rf "$WORK"; rm -f "$STAGED"' EXIT

printf 'url = "https://opendart.fss.or.kr/api/corpCode.xml?crtfc_key=%s"\n' "$FINANCE_DART_API_KEY" > "$WORK/curl.conf"
chmod 600 "$WORK/curl.conf"
curl -sS --max-time 120 -K "$WORK/curl.conf" -o "$WORK/corpCode.bin"

# 내려받은 파일은 신뢰하지 않는다. zip이 아니면 DART 오류 응답이므로 상태 코드만 보여준다.
# 인터프리터는 -I(격리 모드)로 실행하고, 파일은 인자로만 넘긴다.
python3 -I - "$WORK/corpCode.bin" "$STAGED" "$MAX_SKIPPED_PERCENT" <<'PY'
import re
import sys
import unicodedata
import zipfile
import xml.etree.ElementTree as ET

src, dst, max_percent = sys.argv[1], sys.argv[2], int(sys.argv[3])
LEGAL_FORM = re.compile(r"\(주\)|주식회사")


def normalize_name(raw):
    # DartCompanyNameNormalizer(DartCorpCodeCatalog.kt)와 같은 규칙이다.
    # NFKC, 소문자, 법인 표기 제거 뒤 글자·숫자만 남긴다. Kotlin isLetterOrDigit ≈ isalpha or isdecimal.
    folded = unicodedata.normalize("NFKC", raw).lower()
    return "".join(ch for ch in LEGAL_FORM.sub("", folded) if ch.isalpha() or ch.isdecimal())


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
skipped = 0
for node in root.iter("list"):
    stock = (node.findtext("stock_code") or "").strip()
    if not stock:
        continue  # 비상장 회사는 제외한다.
    corp = (node.findtext("corp_code") or "").strip()
    name = " ".join((node.findtext("corp_name") or "").split())
    # 형식이 틀리거나 정규화하면 이름이 비는 행은 건너뛰고 개수만 센다.
    # 카탈로그(DartCorpCodeCatalog.parse)가 이런 행을 거부하므로 여기서 빼지 않으면 앱 기동이 막힌다.
    # 숫자 검사는 Kotlin 정규식(\d = ASCII)과 맞추려고 [0-9]를 쓴다.
    if not re.fullmatch(r"[0-9]{6}", stock) or not re.fullmatch(r"[0-9]{8}", corp) or not normalize_name(name):
        skipped += 1
        continue
    if stock in rows:
        sys.exit("종목코드 중복이 있어 중단합니다.")
    rows[stock] = (corp, name)

# 검증은 파일을 쓰기 전에 끝낸다. 중단하면 기존 리소스 파일은 건드리지 않는다.
listed = len(rows) + skipped
if not rows:
    sys.exit("상장사를 한 건도 추출하지 못해 중단합니다. 기존 파일은 그대로 둡니다.")
if skipped * 100 > listed * max_percent:
    sys.exit(
        "건너뛴 상장사 행이 %d건(상장사 행 %d건 중 %.2f%%)으로 기준 %d%%를 넘어 중단합니다. 기존 파일은 그대로 둡니다."
        % (skipped, listed, skipped * 100.0 / listed, max_percent)
    )

with open(dst, "w", encoding="utf-8", newline="\n") as f:
    f.write("stock_code\tcorp_code\tcorp_name\n")
    for stock in sorted(rows):
        corp, name = rows[stock]
        f.write("%s\t%s\t%s\n" % (stock, corp, name))
print("상장사 %d건 추출, 비정상 행 %d건 제외" % (len(rows), skipped))
PY

# 추출 파일은 mktemp가 만든 0600이므로 일반 파일 권한으로 맞춘 뒤 같은 디렉터리에서 rename한다.
chmod 644 "$STAGED"
mv -f "$STAGED" "$OUT"
echo "갱신 완료: ${OUT#"$ROOT"/}"
