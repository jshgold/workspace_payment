#!/bin/zsh
# 순간 몰림 시나리오 A~C를 문서 순서대로 실행한다. (docs/performance-test-scenarios.md)
# 시나리오마다 워밍업 1회(w) + 본 측정 3회(1, 2, 3). 결과는 <결과 폴더>/<코드>-<회차>.json / .log
#
# 사용: zsh k6/perf/run-burst.sh <결과 폴더> [시나리오 코드 ...]
#       코드를 생략하면 전체. 예: zsh k6/perf/run-burst.sh build/perf/burst-1130 S1 M5-1
# 전제: 서버가 가짜 PG 300ms, SQL 로그 끔, 스케줄러 끔으로 떠 있어야 한다. (문서 3절)
set -u

OUT_DIR=${1:?결과 폴더를 지정하라}
shift
SCRIPT=${0:A:h}/burst.js
mkdir -p "$OUT_DIR"

typeset -A ARGS
ARGS=(
  S1          "-e PRODUCTS=1 -e STOCK=1 -e ITEMS=1 -e REQUESTS=1 -e OVERLAP=distinct"
  S200-dist   "-e PRODUCTS=200 -e STOCK=1 -e ITEMS=1 -e REQUESTS=200 -e OVERLAP=distinct"
  S200-shared "-e PRODUCTS=1 -e STOCK=200 -e ITEMS=1 -e REQUESTS=200 -e OVERLAP=shared"
  M5-1        "-e PRODUCTS=5 -e STOCK=1 -e ITEMS=5 -e REQUESTS=1 -e OVERLAP=distinct"
  M20-1       "-e PRODUCTS=20 -e STOCK=1 -e ITEMS=20 -e REQUESTS=1 -e OVERLAP=distinct"
  M5-dist     "-e PRODUCTS=1000 -e STOCK=1 -e ITEMS=5 -e REQUESTS=200 -e OVERLAP=distinct"
  M20-dist    "-e PRODUCTS=4000 -e STOCK=1 -e ITEMS=20 -e REQUESTS=200 -e OVERLAP=distinct"
  M5-shared   "-e PRODUCTS=5 -e STOCK=200 -e ITEMS=5 -e REQUESTS=200 -e OVERLAP=shared"
  M20-shared  "-e PRODUCTS=20 -e STOCK=200 -e ITEMS=20 -e REQUESTS=200 -e OVERLAP=shared"
  X2-same     "-e PRODUCTS=2 -e STOCK=200 -e ITEMS=2 -e REQUESTS=200 -e OVERLAP=shared"
  X2-mixed    "-e PRODUCTS=2 -e STOCK=200 -e ITEMS=2 -e REQUESTS=200 -e OVERLAP=shared -e MIX_ORDER=true"
  # 추가 (2026-12-01, 사용자 요청): 요청 1,000건에서 항목 1개 vs 20개 비교. 기본 실행(ORDER)에는 넣지 않는다
  S1000-dist      "-e PRODUCTS=1000 -e STOCK=1 -e ITEMS=1 -e REQUESTS=1000 -e OVERLAP=distinct"
  S1000-shared    "-e PRODUCTS=1 -e STOCK=1000 -e ITEMS=1 -e REQUESTS=1000 -e OVERLAP=shared"
  M20-1000-dist   "-e PRODUCTS=20000 -e STOCK=1 -e ITEMS=20 -e REQUESTS=1000 -e OVERLAP=distinct"
  M20-1000-shared "-e PRODUCTS=20 -e STOCK=1000 -e ITEMS=20 -e REQUESTS=1000 -e OVERLAP=shared"
)
ORDER=(S1 S200-dist S200-shared M5-1 M20-1 M5-dist M20-dist M5-shared M20-shared X2-same X2-mixed)

selected=("$@")
(( ${#selected} )) || selected=($ORDER)
for code in $selected; do
  [[ -n ${ARGS[$code]:-} ]] || { echo "모르는 시나리오: $code (가능: $ORDER)"; exit 1; }
done

{
  echo "commit: $(git -C ${0:A:h} rev-parse HEAD)"
  echo "started: $(date '+%Y-%m-%d %H:%M:%S')"
  echo "scenarios: $selected"
} >> "$OUT_DIR/meta.txt"

for code in $selected; do
  for run in w 1 2 3; do
    k6 run --quiet ${=ARGS[$code]} -e SCENARIO=$code -e OUT="$OUT_DIR/$code-$run.json" "$SCRIPT" \
      > "$OUT_DIR/$code-$run.log" 2>&1
    echo "[$run] $(grep '^RESULT' "$OUT_DIR/$code-$run.log" || echo "RESULT $code: 결과 없음 (로그 확인: $OUT_DIR/$code-$run.log)")"
  done
done

echo "finished: $(date '+%Y-%m-%d %H:%M:%S')" >> "$OUT_DIR/meta.txt"
echo "집계: python3 -I k6/perf/summarize.py $OUT_DIR"
