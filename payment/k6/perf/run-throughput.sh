#!/bin/zsh
# 지속 부하 시나리오 D를 문서 순서대로 실행한다. (docs/performance-test-scenarios.md)
# 시나리오마다 워밍업 1회(w) + 본 측정 3회(1, 2, 3). 1회 약 8분이라 전체 약 2시간 10분.
#
# 사용: zsh k6/perf/run-throughput.sh <결과 폴더> [시나리오 코드 ...]
#       SMOKE=true 를 앞에 붙이면 단계 50건/초 하나를 10초만 1회 돌린다. (스크립트 동작 확인용)
# 전제: 서버가 가짜 PG 300ms, SQL 로그 끔, 스케줄러 끔으로 떠 있어야 한다. (문서 3절)
set -u

OUT_DIR=${1:?결과 폴더를 지정하라}
shift
SCRIPT=${0:A:h}/throughput.js
mkdir -p "$OUT_DIR"

typeset -A ARGS
ARGS=(
  T1-dist   "-e PRODUCTS=1000 -e STOCK=1000 -e ITEMS=1 -e OVERLAP=distinct"
  T1-shared "-e PRODUCTS=1 -e STOCK=1000000 -e ITEMS=1 -e OVERLAP=shared"
  # 재고 2,000: 단계를 800까지 늘리면 한 회차 반복이 약 20만 3천 건이라, 상품마다 5 × 203 ≈ 1,016개를 쓴다 (1,000이면 바닥남. 2026-12-02)
  T5-dist   "-e PRODUCTS=1000 -e STOCK=2000 -e ITEMS=5 -e OVERLAP=distinct"
  T5-shared "-e PRODUCTS=5 -e STOCK=1000000 -e ITEMS=5 -e OVERLAP=shared"
)
ORDER=(T1-dist T1-shared T5-dist T5-shared)

selected=("$@")
(( ${#selected} )) || selected=($ORDER)
for code in $selected; do
  [[ -n ${ARGS[$code]:-} ]] || { echo "모르는 시나리오: $code (가능: $ORDER)"; exit 1; }
done

if [[ ${SMOKE:-false} == true ]]; then
  RUNS=(smoke)
  EXTRA="-e STAGES=50 -e HOLD=10 -e WARMUP=5"
else
  # RUNS="r1 r2" 처럼 회차 이름을 넘기면 그 회차만 돈다 (재측정용). 기본은 워밍업 1 + 본 측정 3
  RUNS=(${=RUNS:-w 1 2 3})
  # STAGES="50,...,800" 처럼 넘기면 부하 단계를 바꾼다. 없으면 throughput.js 기본값(50~500)
  EXTRA="${STAGES:+-e STAGES=$STAGES}"
fi

{
  echo "commit: $(git -C ${0:A:h} rev-parse HEAD)"
  echo "started: $(date '+%Y-%m-%d %H:%M:%S')"
  echo "scenarios: $selected, runs: $RUNS, stages: ${STAGES:-default}"
} >> "$OUT_DIR/meta.txt"

for code in $selected; do
  for run in $RUNS; do
    k6 run --quiet ${=ARGS[$code]} ${=EXTRA} -e SCENARIO=$code -e OUT="$OUT_DIR/$code-$run.json" "$SCRIPT" \
      > "$OUT_DIR/$code-$run.log" 2>&1
    echo "[$run] $(grep -A20 '^RESULT' "$OUT_DIR/$code-$run.log" || echo "RESULT $code: 결과 없음 (로그 확인: $OUT_DIR/$code-$run.log)")"
  done
done

echo "finished: $(date '+%Y-%m-%d %H:%M:%S')" >> "$OUT_DIR/meta.txt"
echo "집계: python3 -I k6/perf/summarize.py $OUT_DIR"
