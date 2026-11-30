"""k6/perf 결과 집계. 워밍업(-w)과 동작 확인(-smoke)은 빼고 본 측정 회차만 모은다.

사용: python3 -I k6/perf/summarize.py <결과 폴더> [서버 로그]
  서버 로그를 주면 데드락(MySQL 1213) 흔적을 센다.
출력: 마크다운 표 (결과 문서에 그대로 붙인다)
"""
import json
import re
import sys
from pathlib import Path
from statistics import mean

SKIP_RUNS = {"w", "smoke"}


def load(out_dir):
    groups = {}
    for path in sorted(Path(out_dir).glob("*.json")):
        code, _, run = path.stem.rpartition("-")
        if run in SKIP_RUNS:
            continue
        result = json.loads(path.read_text())
        groups.setdefault(code, {"type": result["type"], "runs": []})["runs"].append(result)
    return groups


def avg(values):
    values = [v for v in values if v is not None]
    return mean(values) if values else None


def fmt(value, digits=1):
    return "-" if value is None else f"{value:.{digits}f}"


def burst_table(groups):
    rows = ["| 시나리오 | 회차 | 200 / 그 외 (1회당) | 승인 평균 | 중앙값 | p95 | p99 | 최대 | 확인 |",
            "|---|---|---|---|---|---|---|---|---|"]
    for code, group in groups.items():
        if group["type"] != "burst":
            continue
        runs = group["runs"]
        approve = [r["approve"] for r in runs]
        oks = sorted({a["ok"] for a in approve})
        non200 = sorted({a["non200"] for a in approve})
        passed = all(r["allChecksPassed"] for r in runs)
        rows.append(
            f"| {code} | {len(runs)} | {'/'.join(map(str, oks))} / {'/'.join(map(str, non200))} "
            f"| {fmt(avg(a['avg'] for a in approve))} | {fmt(avg(a['med'] for a in approve))} "
            f"| {fmt(avg(a['p95'] for a in approve))} | {fmt(avg(a['p99'] for a in approve))} "
            f"| {fmt(max(a['max'] for a in approve))} | {'통과' if passed else '**실패**'} |")
    return "\n".join(rows)


def throughput_tables(groups):
    sections = []
    for code, group in groups.items():
        if group["type"] != "throughput":
            continue
        runs = group["runs"]
        limits = []
        for r in runs:
            limit = r["limit"]
            if not limit["reached"]:
                limits.append(f"{limit['rate']}+")
            else:
                limits.append("첫 단계 미만" if limit["rate"] is None else str(limit["rate"]))
        passed = all(r["allChecksPassed"] for r in runs)
        lines = [f"**{code}** — 회차 {len(runs)}, 회차별 한계(건/초): {' / '.join(limits)}, "
                 f"정합성 확인 {'통과' if passed else '**실패**'}",
                 "",
                 "| 목표 건/초 | 완료 건/초 | 승인 평균 | 승인 p95 | 주문 생성 p95 | 시작 부족 | 실패 (승인/주문) | 통과 회차 |",
                 "|---|---|---|---|---|---|---|---|"]
        for i, stage in enumerate(runs[0]["stages"]):
            per_run = [r["stages"][i] for r in runs]
            fails_approve = sum(s["approveFail"] for s in per_run)
            fails_order = sum(s["orderFail"] for s in per_run)
            lines.append(
                f"| {stage['rate']} | {fmt(avg(s['throughput'] for s in per_run))} "
                f"| {fmt(avg(s['approveAvg'] for s in per_run))} | {fmt(avg(s['approveP95'] for s in per_run))} "
                f"| {fmt(avg(s['orderP95'] for s in per_run))} "
                f"| {fmt(avg(s['shortfallRatio'] * 100 for s in per_run), 2)}% "
                f"| {fails_approve}/{fails_order} | {sum(s['passed'] for s in per_run)}/{len(per_run)} |")
        sections.append("\n".join(lines))
    return "\n\n".join(sections)


def count_deadlocks(log_path):
    pattern = re.compile(r"Deadlock found|SQL Error: 1213|ErrorCode: 1213|errno: 1213", re.IGNORECASE)
    with open(log_path, encoding="utf-8", errors="replace") as f:
        return sum(1 for line in f if pattern.search(line))


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        sys.exit(1)
    groups = load(sys.argv[1])
    if not groups:
        print("본 측정 결과(JSON)가 없다.")
        sys.exit(1)
    print("단위 ms. 응답 시간은 회차별 값의 평균, 최대는 전체 회차 중 최대.\n")
    if any(g["type"] == "burst" for g in groups.values()):
        print(burst_table(groups))
        print()
    if any(g["type"] == "throughput" for g in groups.values()):
        print(throughput_tables(groups))
        print()
    if len(sys.argv) >= 3:
        print(f"서버 로그 데드락 흔적: {count_deadlocks(sys.argv[2])}줄 ({sys.argv[2]})")


if __name__ == "__main__":
    main()
