// 순간 몰림 측정 (docs/performance-test-scenarios.md A~C)
//
// 상품을 만들고 주문 REQUESTS건을 미리 만든 뒤, VU REQUESTS개가 각자 자기 주문을 동시에 1번 승인한다.
// 승인 응답 시간만 잰다. (상품·주문 생성은 setup이라 측정에 들어가지 않는다)
//
// 옵션
//   SCENARIO   결과에 남길 시나리오 코드                         (기본 adhoc)
//   PRODUCTS   상품 수                                            (기본 1)
//   STOCK      상품 하나당 재고                                   (기본 1)
//   ITEMS      주문 하나의 항목 수 (최대 20)                      (기본 1)
//   REQUESTS   주문 수 = 동시 승인 요청 수                        (기본 1)
//   OVERLAP    distinct: 주문마다 겹치지 않는 상품 ITEMS개 (PRODUCTS >= REQUESTS × ITEMS)
//              shared:   모든 주문이 같은 상품 ITEMS개 (PRODUCTS = ITEMS)  (기본 distinct)
//   MIX_ORDER  true면 홀수 주문의 항목을 id 내림차순으로 담는다. 짝수 주문은 오름차순 (기본 false)
//   OUT        결과 JSON 파일 경로 (생략하면 화면에만 출력)
//   BASE_URL   (기본 http://localhost:8080)
//
// 전제: 서버가 가짜 PG 모드로 떠 있어야 한다. (/api/fake-pg/* 가 있어야 함)
// 예:   k6 run -e SCENARIO=M5-shared -e PRODUCTS=5 -e STOCK=200 -e ITEMS=5 -e REQUESTS=200 -e OVERLAP=shared k6/perf/burst.js
import http from 'k6/http';
import { fail } from 'k6';
import { Counter, Gauge, Trend } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const SCENARIO = __ENV.SCENARIO || 'adhoc';
const PRODUCTS = positiveInt('PRODUCTS', 1);
const STOCK = positiveInt('STOCK', 1);
const ITEMS = positiveInt('ITEMS', 1);
const REQUESTS = positiveInt('REQUESTS', 1);
const OVERLAP = __ENV.OVERLAP || 'distinct';
const MIX_ORDER = (__ENV.MIX_ORDER || 'false') === 'true';
const OUT = __ENV.OUT || '';

const PRICE = 10000;
const MAX_ITEMS = 20;          // Order.MAX_ITEMS
const SETUP_BATCH = 50;        // setup에서 한 번에 보내는 생성 요청 수
const JSON_HEADERS = { 'Content-Type': 'application/json' };

validateOptions();

const approveLatency = new Trend('approve_latency', true);
const approveOk = new Counter('approve_ok');
const approveNon200 = new Counter('approve_non200');
const pgApproveCalls = new Gauge('pg_approve_calls');
const pgCancelCalls = new Gauge('pg_cancel_calls');
const finalStockTotal = new Gauge('final_stock_total');
const negativeStockProducts = new Gauge('negative_stock_products');

export const options = {
    setupTimeout: '10m',
    teardownTimeout: '5m',
    summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(90)', 'p(95)', 'p(99)'],
    scenarios: {
        burst: {
            executor: 'per-vu-iterations',
            vus: REQUESTS,
            iterations: 1,
            maxDuration: '2m',
        },
    },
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
    if (OVERLAP === 'distinct') {
        if (PRODUCTS < REQUESTS * ITEMS) {
            throw new Error(`distinct는 PRODUCTS(${PRODUCTS}) >= REQUESTS × ITEMS(${REQUESTS * ITEMS})여야 한다.`);
        }
    } else if (OVERLAP === 'shared') {
        if (PRODUCTS !== ITEMS) {
            throw new Error(`shared는 PRODUCTS(${PRODUCTS}) = ITEMS(${ITEMS})여야 한다.`);
        }
        if (STOCK < REQUESTS) {
            throw new Error(`shared에서 모두 성공하려면 STOCK(${STOCK}) >= REQUESTS(${REQUESTS})여야 한다.`);
        }
    } else {
        throw new Error(`OVERLAP은 distinct 또는 shared다. (현재 ${OVERLAP})`);
    }
    if (MIX_ORDER && ITEMS < 2) {
        throw new Error('MIX_ORDER는 ITEMS가 2 이상일 때만 의미가 있다.');
    }
}

function itemsOf(productIds, i) {
    const start = OVERLAP === 'distinct' ? i * ITEMS : 0;
    const ids = productIds.slice(start, start + ITEMS);
    if (MIX_ORDER && i % 2 === 1) {
        ids.reverse();
    }
    return ids.map((productId) => ({ productId, quantity: 1 }));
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
    // 동시에 보낸 요청이라 id가 보낸 순서와 다를 수 있다. 오름차순으로 맞춰야 MIX_ORDER의 "역순"이 정확하다.
    productIds.sort((a, b) => a - b);

    const orders = new Array(REQUESTS);
    postInBatches(REQUESTS,
        (i) => ['POST', `${BASE_URL}/api/orders`,
            JSON.stringify({ memberId: 1 + i, items: itemsOf(productIds, i) }),
            { headers: JSON_HEADERS }],
        (i, res) => {
            if (res.status !== 201 && res.status !== 200) {
                fail(`주문 생성 실패(${i}): ${res.status} ${res.body}`);
            }
            orders[i] = { id: res.json('id'), amount: res.json('totalPrice') };
        });

    console.log(`준비 완료 [${SCENARIO}]: 상품 ${PRODUCTS}개(id ${productIds[0]}~${productIds[PRODUCTS - 1]}) × 재고 ${STOCK}, `
        + `항목 ${ITEMS}, 주문 ${REQUESTS}건(orderId ${orders[0].id}~${orders[REQUESTS - 1].id}), ${OVERLAP}`
        + `${MIX_ORDER ? ', 순서 섞음' : ''}`);
    return { productIds, orders };
}

export default function (data) {
    const order = data.orders[__VU - 1];
    const res = http.post(`${BASE_URL}/api/orders/${order.id}/payments/approve`,
        JSON.stringify({ amount: order.amount, paymentKey: `perf-pk-${order.id}`, method: 'CARD' }),
        { headers: { ...JSON_HEADERS, 'Idempotency-Key': `perf-${order.id}-${Date.now()}` } });

    approveLatency.add(res.timings.duration);
    if (res.status === 200) {
        approveOk.add(1);
    } else {
        approveNon200.add(1);
        console.warn(`예상 밖 응답: orderId=${order.id}, status=${res.status}, body=${res.body}`);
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
    const ok = metricValue(data, 'approve_ok', 'count') || 0;
    const non200 = metricValue(data, 'approve_non200', 'count') || 0;
    const pgApprove = metricValue(data, 'pg_approve_calls', 'value');
    const pgCancel = metricValue(data, 'pg_cancel_calls', 'value');
    const stockTotal = metricValue(data, 'final_stock_total', 'value');
    const negative = metricValue(data, 'negative_stock_products', 'value');
    const expectedStock = PRODUCTS * STOCK - ok * ITEMS;

    const checks = {
        allApproved: ok === REQUESTS && non200 === 0,
        pgApproveMatches: pgApprove === ok,
        noPgCancel: pgCancel === 0,
        noNegativeStock: negative === 0,
        stockMatches: stockTotal === expectedStock,
    };
    const result = {
        type: 'burst',
        scenario: SCENARIO,
        config: { products: PRODUCTS, stock: STOCK, items: ITEMS, requests: REQUESTS, overlap: OVERLAP, mixOrder: MIX_ORDER },
        approve: {
            ok,
            non200,
            avg: metricValue(data, 'approve_latency', 'avg'),
            med: metricValue(data, 'approve_latency', 'med'),
            p95: metricValue(data, 'approve_latency', 'p(95)'),
            p99: metricValue(data, 'approve_latency', 'p(99)'),
            max: metricValue(data, 'approve_latency', 'max'),
        },
        pg: { approveCalls: pgApprove, cancelCalls: pgCancel },
        stock: { finalTotal: stockTotal, expectedTotal: expectedStock, negativeProducts: negative },
        checks,
        allChecksPassed: Object.values(checks).every(Boolean),
    };

    const fmt = (v) => (v === null ? '-' : v.toFixed(1));
    const text = `RESULT ${SCENARIO}: 200 ${ok} / 그 외 ${non200}, `
        + `승인 평균 ${fmt(result.approve.avg)}ms p95 ${fmt(result.approve.p95)}ms 최대 ${fmt(result.approve.max)}ms, `
        + `PG 승인 ${pgApprove} 취소 ${pgCancel}, 재고 ${stockTotal}(기대 ${expectedStock}) 음수 ${negative}, `
        + `확인 ${result.allChecksPassed ? '통과' : '실패 ' + JSON.stringify(checks)}\n`;

    const out = { stdout: text };
    if (OUT) {
        out[OUT] = JSON.stringify(result, null, 2);
    }
    return out;
}
