// 지속 부하 처리량 한계 측정 (docs/performance-test-scenarios.md D)
//
// 초당 요청 수를 단계별로 올린다. 워밍업 → (올림 RAMP초 → 유지 HOLD초) × 단계 수.
// 반복 1번 = 주문 생성 → 응답 금액으로 바로 승인. 멱등키·paymentKey는 반복마다 새로 만든다.
// 판정은 "유지" 구간만 본다. 반복은 시작 시각이 속한 구간으로 센다. (phase 태그)
//
// 옵션
//   SCENARIO      결과에 남길 시나리오 코드                       (기본 adhoc)
//   PRODUCTS      상품 수                                         (기본 1000)
//   STOCK         상품 하나당 재고                                (기본 1000)
//   ITEMS         주문 하나의 항목 수 (최대 20)                   (기본 1)
//   OVERLAP       distinct: 반복 i → 상품 (i × ITEMS ~ i × ITEMS + ITEMS - 1) % PRODUCTS
//                 shared:   모든 반복이 같은 상품 ITEMS개 (PRODUCTS = ITEMS)  (기본 distinct)
//   STAGES        단계별 초당 요청 수, 쉼표 구분                  (기본 50,100,200,300,400,500)
//   HOLD          단계 유지 초                                    (기본 60)
//   RAMP          단계 사이 올리는 초                             (기본 10)
//   WARMUP_RATE   워밍업 초당 요청 수                             (기본 20)
//   WARMUP        워밍업 초                                       (기본 30)
//   P95_LIMIT_MS  승인 p95 기준 (ms)                              (기본 1000)
//   PRE_VUS       미리 만들어 둘 VU 수                            (기본 200)
//   MAX_VUS       최대 VU 수. 모자라면 k6가 반복을 버린다(밀림)   (기본 1000)
//   OUT, BASE_URL
//
// 예:   k6 run -e SCENARIO=T1-dist k6/perf/throughput.js
//       k6 run -e SCENARIO=smoke -e STAGES=50 -e HOLD=10 -e WARMUP=5 k6/perf/throughput.js   # 스크립트 동작 확인용
import http from 'k6/http';
import exec from 'k6/execution';
import { fail } from 'k6';
import { Counter, Gauge, Trend } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const SCENARIO = __ENV.SCENARIO || 'adhoc';
const PRODUCTS = positiveInt('PRODUCTS', 1000);
const STOCK = positiveInt('STOCK', 1000);
const ITEMS = positiveInt('ITEMS', 1);
const OVERLAP = __ENV.OVERLAP || 'distinct';
const STAGES = (__ENV.STAGES || '50,100,200,300,400,500').split(',').map((s) => parseInt(s.trim(), 10));
const HOLD = positiveInt('HOLD', 60);
const RAMP = positiveInt('RAMP', 10);
const WARMUP_RATE = positiveInt('WARMUP_RATE', 20);
const WARMUP = positiveInt('WARMUP', 30);
const P95_LIMIT_MS = positiveInt('P95_LIMIT_MS', 1000);
const PRE_VUS = positiveInt('PRE_VUS', 200);
const MAX_VUS = positiveInt('MAX_VUS', 1000);
const OUT = __ENV.OUT || '';

const PRICE = 10000;
const MAX_ITEMS = 20;              // Order.MAX_ITEMS
const SETUP_BATCH = 50;
const MIN_THROUGHPUT_RATIO = 0.95; // 결제 완료가 목표의 95% 아래면 한계
const MAX_SHORTFALL_RATIO = 0.01;  // 시작한 반복이 목표보다 1% 넘게 적으면 밀림 (k6가 VU 부족으로 반복을 버림)
const MAX_WARN_LOGS = 20;
const JSON_HEADERS = { 'Content-Type': 'application/json' };

validateOptions();

// 구간 표: 반복 시작 시각(테스트 시작 기준 초)으로 구간을 찾는다.
const PHASES = buildPhases();
const HOLD_PHASES = PHASES.filter((p) => p.hold);

const iterStarted = new Counter('iter_started');
const orderLatency = new Trend('order_latency', true);
const orderFail = new Counter('order_fail');
const approveLatency = new Trend('approve_latency', true);
const approveOk = new Counter('approve_ok');
const approveFail = new Counter('approve_fail');
const pgApproveCalls = new Gauge('pg_approve_calls');
const pgCancelCalls = new Gauge('pg_cancel_calls');
const finalStockTotal = new Gauge('final_stock_total');
const negativeStockProducts = new Gauge('negative_stock_products');

export const options = {
    setupTimeout: '10m',
    teardownTimeout: '5m',
    summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(90)', 'p(95)', 'p(99)'],
    scenarios: {
        load: {
            executor: 'ramping-arrival-rate',
            startRate: WARMUP_RATE,
            timeUnit: '1s',
            preAllocatedVUs: PRE_VUS,
            maxVUs: MAX_VUS,
            stages: PHASES.map((p) => ({ target: p.rateAtEnd, duration: `${p.end - p.start}s` })),
        },
    },
    // 구간별 값을 요약에 남기려면 태그 붙은 하위 지표에 threshold가 있어야 한다.
    // 판정은 handleSummary가 한다. 여기 기준은 요약에 값을 남기는 용도다. (p95 기준만 실제 기준과 같다)
    thresholds: Object.fromEntries(HOLD_PHASES.flatMap((p) => [
        [`approve_latency{phase:${p.name}}`, [`p(95)<${P95_LIMIT_MS}`]],
        [`order_latency{phase:${p.name}}`, ['max>=0']],
        [`iter_started{phase:${p.name}}`, ['count>=0']],
        [`approve_ok{phase:${p.name}}`, ['count>=0']],
        [`approve_fail{phase:${p.name}}`, ['count>=0']],
        [`order_fail{phase:${p.name}}`, ['count>=0']],
    ])),
};

function positiveInt(name, defaultValue) {
    const value = parseInt(__ENV[name] || `${defaultValue}`, 10);
    if (!(value >= 1)) {
        throw new Error(`${name}는 1 이상이어야 한다. (현재 ${__ENV[name]})`);
    }
    return value;
}

function validateOptions() {
    if (ITEMS > MAX_ITEMS) {
        throw new Error(`ITEMS는 ${MAX_ITEMS} 이하여야 한다. (현재 ${ITEMS})`);
    }
    if (STAGES.some((r) => !(r >= 1))) {
        throw new Error(`STAGES는 1 이상의 정수 목록이어야 한다. (현재 ${__ENV.STAGES})`);
    }
    if (OVERLAP === 'distinct') {
        if (PRODUCTS < ITEMS || PRODUCTS % ITEMS !== 0) {
            throw new Error(`distinct는 PRODUCTS(${PRODUCTS})가 ITEMS(${ITEMS})의 배수여야 한다. (한 주문 안에서 상품이 겹치지 않게)`);
        }
    } else if (OVERLAP === 'shared') {
        if (PRODUCTS !== ITEMS) {
            throw new Error(`shared는 PRODUCTS(${PRODUCTS}) = ITEMS(${ITEMS})여야 한다.`);
        }
    } else {
        throw new Error(`OVERLAP은 distinct 또는 shared다. (현재 ${OVERLAP})`);
    }
}

function buildPhases() {
    const phases = [{ name: 'warmup', start: 0, end: WARMUP, rateAtEnd: WARMUP_RATE, hold: false }];
    let t = WARMUP;
    for (const rate of STAGES) {
        phases.push({ name: `ramp_${rate}`, start: t, end: t + RAMP, rateAtEnd: rate, hold: false });
        t += RAMP;
        phases.push({ name: `hold_${rate}`, start: t, end: t + HOLD, rateAtEnd: rate, hold: true, rate });
        t += HOLD;
    }
    return phases;
}

function phaseAt(elapsedSec) {
    for (const p of PHASES) {
        if (elapsedSec < p.end) {
            return p.name;
        }
    }
    return PHASES[PHASES.length - 1].name;
}

function itemsOf(productIds, i) {
    const start = OVERLAP === 'distinct' ? (i * ITEMS) % PRODUCTS : 0;
    return productIds.slice(start, start + ITEMS).map((productId) => ({ productId, quantity: 1 }));
}

function postInBatches(count, toRequest, onResponse) {
    for (let start = 0; start < count; start += SETUP_BATCH) {
        const end = Math.min(start + SETUP_BATCH, count);
        const requests = [];
        for (let i = start; i < end; i++) {
            requests.push(toRequest(i));
        }
        http.batch(requests).forEach((res, k) => onResponse(start + k, res));
    }
}

let warnLogs = 0;
function warnLimited(message) {
    if (warnLogs < MAX_WARN_LOGS) {
        warnLogs++;
        console.warn(message);
    }
}

export function setup() {
    const reset = http.post(`${BASE_URL}/api/fake-pg/reset`);
    if (reset.status !== 204) {
        fail(`가짜 PG 초기화 실패(status=${reset.status}). 서버가 fake 모드로 떠 있는지 확인하라.`);
    }

    const runId = Date.now();
    const productIds = [];
    postInBatches(PRODUCTS,
        (p) => ['POST', `${BASE_URL}/api/products`,
            JSON.stringify({ name: `perf-${SCENARIO}-${runId}-${p}`, price: PRICE, stock: STOCK }),
            { headers: JSON_HEADERS }],
        (p, res) => {
            if (res.status !== 201 && res.status !== 200) {
                fail(`상품 등록 실패(${p}): ${res.status} ${res.body}`);
            }
            productIds.push(res.json('id'));
        });
    productIds.sort((a, b) => a - b);

    const plan = HOLD_PHASES.map((p) => `${p.rate}`).join('/');
    console.log(`준비 완료 [${SCENARIO}]: 상품 ${PRODUCTS}개(id ${productIds[0]}~${productIds[PRODUCTS - 1]}) × 재고 ${STOCK}, `
        + `항목 ${ITEMS}, ${OVERLAP}, 단계 ${plan}건/초 × ${HOLD}초 (올림 ${RAMP}초, 워밍업 ${WARMUP_RATE}건/초 ${WARMUP}초)`);
    return { productIds };
}

export default function (data) {
    const elapsedSec = (Date.now() - exec.scenario.startTime) / 1000;
    const tags = { phase: phaseAt(elapsedSec) };
    iterStarted.add(1, tags);

    const i = exec.scenario.iterationInTest;
    const orderRes = http.post(`${BASE_URL}/api/orders`,
        JSON.stringify({ memberId: 1 + (i % 1000000), items: itemsOf(data.productIds, i) }),
        { headers: JSON_HEADERS, tags: { ...tags, name: 'create-order' } });
    orderLatency.add(orderRes.timings.duration, tags);
    if (orderRes.status !== 201 && orderRes.status !== 200) {
        orderFail.add(1, tags);
        warnLimited(`주문 생성 실패: iteration=${i}, status=${orderRes.status}, body=${orderRes.body}`);
        return;
    }

    const orderId = orderRes.json('id');
    const res = http.post(`${BASE_URL}/api/orders/${orderId}/payments/approve`,
        JSON.stringify({ amount: orderRes.json('totalPrice'), paymentKey: `perf-pk-${orderId}`, method: 'CARD' }),
        { headers: { ...JSON_HEADERS, 'Idempotency-Key': `perf-${orderId}-${Date.now()}` }, tags: { ...tags, name: 'approve' } });
    approveLatency.add(res.timings.duration, tags);
    if (res.status === 200) {
        approveOk.add(1, tags);
    } else {
        approveFail.add(1, tags);
        warnLimited(`승인 실패: orderId=${orderId}, status=${res.status}, body=${res.body}`);
    }
}

export function teardown(data) {
    const stats = http.get(`${BASE_URL}/api/fake-pg/stats`).json();
    pgApproveCalls.add(stats.approveCalls);
    pgCancelCalls.add(stats.cancelCalls);

    let total = 0;
    let negative = 0;
    postInBatches(data.productIds.length,
        (p) => ['GET', `${BASE_URL}/api/products/${data.productIds[p]}`],
        (p, res) => {
            const stock = res.json('stock');
            total += stock;
            if (stock < 0) {
                negative++;
            }
        });
    finalStockTotal.add(total);
    negativeStockProducts.add(negative);
}

function metricValue(data, name, key) {
    const metric = data.metrics[name];
    return metric && metric.values[key] !== undefined ? metric.values[key] : null;
}

export function handleSummary(data) {
    const stages = HOLD_PHASES.map((p) => {
        const tag = `{phase:${p.name}}`;
        const target = p.rate * HOLD;
        const started = metricValue(data, `iter_started${tag}`, 'count') || 0;
        const ok = metricValue(data, `approve_ok${tag}`, 'count') || 0;
        const approveP95 = metricValue(data, `approve_latency${tag}`, 'p(95)');
        const shortfallRatio = target > 0 ? Math.max(0, target - started) / target : 0;
        const throughput = ok / HOLD;
        const reasons = [];
        if (throughput < p.rate * MIN_THROUGHPUT_RATIO) {
            reasons.push('처리량 95% 미달');
        }
        if (shortfallRatio > MAX_SHORTFALL_RATIO) {
            reasons.push('밀림');
        }
        if (approveP95 === null || approveP95 > P95_LIMIT_MS) {
            reasons.push(`p95 ${P95_LIMIT_MS}ms 초과`);
        }
        return {
            rate: p.rate,
            targetIterations: target,
            started,
            shortfallRatio,
            approveOk: ok,
            approveFail: metricValue(data, `approve_fail${tag}`, 'count') || 0,
            orderFail: metricValue(data, `order_fail${tag}`, 'count') || 0,
            throughput,
            approveAvg: metricValue(data, `approve_latency${tag}`, 'avg'),
            approveP95,
            approveP99: metricValue(data, `approve_latency${tag}`, 'p(99)'),
            orderAvg: metricValue(data, `order_latency${tag}`, 'avg'),
            orderP95: metricValue(data, `order_latency${tag}`, 'p(95)'),
            passed: reasons.length === 0,
            reasons,
        };
    });

    // 한계 = 처음 걸린 단계의 바로 앞 단계. 끝까지 안 걸리면 마지막 단계 이상.
    const firstFailIndex = stages.findIndex((s) => !s.passed);
    const limit = firstFailIndex === -1
        ? { rate: stages[stages.length - 1].rate, reached: false }
        : { rate: firstFailIndex === 0 ? null : stages[firstFailIndex - 1].rate, reached: true,
            failedAt: stages[firstFailIndex].rate, reasons: stages[firstFailIndex].reasons };

    const okTotal = metricValue(data, 'approve_ok', 'count') || 0;
    const pgApprove = metricValue(data, 'pg_approve_calls', 'value');
    const pgCancel = metricValue(data, 'pg_cancel_calls', 'value');
    const stockTotal = metricValue(data, 'final_stock_total', 'value');
    const negative = metricValue(data, 'negative_stock_products', 'value');
    const expectedStock = PRODUCTS * STOCK - okTotal * ITEMS;
    const checks = {
        pgApproveMatches: pgApprove === okTotal,
        noPgCancel: pgCancel === 0,
        noNegativeStock: negative === 0,
        stockMatches: stockTotal === expectedStock,
    };

    const result = {
        type: 'throughput',
        scenario: SCENARIO,
        config: { products: PRODUCTS, stock: STOCK, items: ITEMS, overlap: OVERLAP, stages: STAGES, hold: HOLD, ramp: RAMP,
            warmupRate: WARMUP_RATE, warmup: WARMUP, p95LimitMs: P95_LIMIT_MS, preVus: PRE_VUS, maxVus: MAX_VUS },
        stages,
        limit,
        droppedIterationsTotal: metricValue(data, 'dropped_iterations', 'count') || 0,
        approveOkTotal: okTotal,
        approveFailTotal: metricValue(data, 'approve_fail', 'count') || 0,
        orderFailTotal: metricValue(data, 'order_fail', 'count') || 0,
        pg: { approveCalls: pgApprove, cancelCalls: pgCancel },
        stock: { finalTotal: stockTotal, expectedTotal: expectedStock, negativeProducts: negative },
        checks,
        allChecksPassed: Object.values(checks).every(Boolean),
    };

    const fmt = (v) => (v === null || v === undefined ? '-' : v.toFixed(1));
    const lines = stages.map((s) => `  ${String(s.rate).padStart(4)}건/초: 완료 ${fmt(s.throughput)}/초, `
        + `승인 p95 ${fmt(s.approveP95)}ms, 주문 p95 ${fmt(s.orderP95)}ms, 시작 ${s.started}/${s.targetIterations}, `
        + `실패 승인 ${s.approveFail} 주문 ${s.orderFail} → ${s.passed ? '통과' : s.reasons.join(', ')}`);
    const limitText = limit.reached
        ? `한계 ${limit.rate === null ? '첫 단계 미만' : limit.rate + '건/초'} (${limit.failedAt}건/초에서 ${limit.reasons.join(', ')})`
        : `한계 ${limit.rate}건/초 이상 (마지막 단계까지 통과)`;
    const text = `RESULT ${SCENARIO}: ${limitText}, PG 승인 ${pgApprove}(완료 ${okTotal}) 취소 ${pgCancel}, `
        + `재고 ${stockTotal}(기대 ${expectedStock}) 음수 ${negative}, 확인 ${result.allChecksPassed ? '통과' : '실패 ' + JSON.stringify(checks)}\n`
        + lines.join('\n') + '\n';

    const out = { stdout: text };
    if (OUT) {
        out[OUT] = JSON.stringify(result, null, 2);
    }
    return out;
}
