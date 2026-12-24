# 토스 가상계좌 수동 E2E (phase-05 5-4 9단계)

실제 토스 테스트 환경에서 가상계좌 흐름(발급 → 입금 → 웹훅 → 대사 → 취소·만료)을 끝까지 돌려 봅니다. 가짜 PG와 토스 문서만으로는 확인하지 못한 토스 동작을 여기서 확인합니다.
카드 E2E(`docs/toss-manual-e2e.md`, phase-04 4-6)와는 다른 문서입니다. 공통 준비(서버 실행, 셸 변수, DB 접속)만 그 문서 1절을 참조합니다.
자동 시나리오 테스트(`VirtualAccountScenarioTest` V1~V4)는 가짜 PG로 이미 통과했습니다. 이 문서는 사람이 직접 실행합니다.

## 0. 이 문서로 확인할 것

| # | 확인할 것 | 시나리오 | 결과에 따라 바뀌는 것 | 미뤄 둔 곳 | 결과 (2026-12-15) |
|---|---|---|---|---|---|
| Q1 | 입금 기한이 지난 계좌에 입금하면 토스가 막는가 | VE4 | 막히지 않으면 결정 4의 C(만료 전 토스 취소로 계좌 반납)를 다시 연다 | 결정 4 | **막힌다.** 개발자센터 입금처리가 무반응, 토스 결제 그대로(실제 은행 입금은 미확인). 결정 4의 C는 다시 열지 않는다 |
| Q2 | 입금된 가상계좌를 환불 계좌 없이 취소하면 토스가 거절하는가, 거절 코드는 무엇인가 | VE3-2 | 거절하지 않으면 "입금 확인 중 검사를 지나친 입금 전 취소"의 안전망이 없다(decisions.md "입금 전 취소의 입금 확인 중 검사") | 결정 8, 7단계 | **거절한다.** 400 `INVALID_REFUND_ACCOUNT_NUMBER`("계좌 필요" 전용 코드 아님). 우리 클라이언트는 명확한 거절로 분류 |
| Q3 | 입금 후 취소 응답이 바로 토스 결제 `CANCELED`인가 (토스 문서: 환불은 취소 요청 2일 뒤 진행) | VE3-3 | `CANCELED`가 아니면 우리 취소 결과 분류가 맞지 않는다 | 결정 10 | **바로 `CANCELED`.** 우리 취소 결과 분류 그대로 |
| Q4 | 토스 결제 조회 응답에 `virtualAccount`(은행, 계좌번호, 입금 기한)가 오는가 | VE1-3 | 오지 않으면 승인 응답을 놓친 주문을 대사가 `WAITING_FOR_DEPOSIT`으로 바꿀 수 없다(지금은 `log.error` 후 건너뜀) | 결정 9, 4단계 | **온다.** 은행·계좌번호·기한 있음 |
| Q5 | 우리가 가상계좌를 취소할 때도 `DEPOSIT_CALLBACK` 웹훅이 오는가 | VE2 | 온다면 취소마다 우리 계좌 행에 확인 요청이 찍힌다. 지금은 `CANCELING`·`CANCELED` 주문이 입금 대사 대상이 아니라 조회는 늘지 않고 표시만 남는다 | virtual-account.md "입금 대사" | **온다.** 입금 전·후 취소 모두 `status=CANCELED`. 표시가 쌓이는 문제는 decisions.md "취소된 주문의 웹훅 표시" |

함께 보는 것: 웹훅 본문 형식이 우리 `DepositCallbackRequest`(`orderId`, `secret`, `status`, `transactionKey`, `createdAt`)와 맞는지, `secret` 비교가 실제로 통과하는지.

## 1. 준비

### 1-1. 공통 준비
`docs/toss-manual-e2e.md` 1-2(서버·DB 실행), 1-3(셸 변수 `AUTH`), 1-4(DB 접속)를 그대로 사용합니다.
서버 기동 로그에서 `TossPaymentClient`가 주입됐는지 확인합니다.

### 1-2. 시작 전에 해결할 것 (아직 준비되지 않음)
| # | 할 일 | 상태 |
|---|---|---|
| P1 | **결제창 페이지가 가상계좌를 지원해야 한다.** `../front_payment/toss-test-checkout.html`에 결제수단 선택(`CARD`/`VIRTUAL_ACCOUNT`), `validHours` 입력(기본 24, 1~2160), curl `method` 포함, 가상계좌 성공 화면 "결제 완료 아님" 표시가 추가됐다(front_payment 담당 agent, 2026-12-14. 현재 동작은 `../front_payment/CLAUDE.md` 2절) | 해결 (2026-12-14) |
| P2 | **토스가 로컬 서버로 웹훅을 보낼 수 있어야 한다.** 터널(ngrok 등)로 `http://localhost:8080`을 외부 주소로 열고, 개발자센터 웹훅에 `{터널 주소}/api/webhooks/toss/deposit-callback`을 `DEPOSIT_CALLBACK` 하나만 등록한다(`PAYMENT_STATUS_CHANGED`는 등록하지 않음, 결정 6) | 방법 확인, 실행은 사용자 (아래 "P2 절차") |
| P3 | **테스트 환경에서 입금하는 방법을 토스 문서로 확인한다.** 기억에 의존하지 않는다. 확인한 방법(개발자센터 화면 또는 API)과 문서 위치를 여기에 적는다 | 확인 (2026-12-14): 아래 "P3 확인 내용" |
| P4 | 입금 기한 만료(VE4)를 기다릴 수 있게 결제창의 `validHours`를 짧게(예: 1시간) 줄 수 있는지 확인한다. 우리 서버는 토스 응답의 `dueDate`를 저장하므로 서버 설정은 바꿀 필요가 없다 | 최대값 확인, 최소값은 문서에 없음 (아래 "P4 확인 내용") |

**P2 절차** (토스 문서 [웹훅 연결하기](https://docs.tosspayments.com/guides/v2/webhook) "로컬 환경에서 웹훅을 받을 수 있나요?"에 ngrok 사용법이 있다)
1. ngrok 설치·로그인(사용자). 2026-12-14 기준 이 PC에 `ngrok`, `cloudflared` 모두 없음
2. 서버 실행 뒤 `ngrok http 8080` → Forwarding 주소 확인
3. [개발자센터 웹훅 페이지](https://developers.tosspayments.com/my/webhooks)에 `{Forwarding 주소}/api/webhooks/toss/deposit-callback`, 이벤트 `DEPOSIT_CALLBACK` 하나만 등록
4. 확인: 개발자센터 웹훅 상세의 전송 기록, ngrok 인스펙터(`http://127.0.0.1:4040`)에서 본문 확인 가능
- ngrok 무료 주소는 다시 실행하면 바뀔 수 있다. 바뀌면 개발자센터 등록 주소도 고친다.

**P3 확인 내용** (토스 문서 [가상계좌 결제창 연동하기](https://docs.tosspayments.com/guides/v2/payment-window/integration-virtual-account) 5절 "테스트 입금하기")
- 테스트 환경에서 발급된 계좌로 직접 입금할 수 없다.
- [개발자센터 테스트 거래내역](https://developers.tosspayments.com/my/payment-logs)에서 해당 결제 행의 가장 오른쪽 칼럼 **입금처리・취소**를 누른다. 문서는 "실제 동작과 동일하게 테스트할 수 있다"고 한다.
- 같은 절: 입금되면 토스 결제 `DONE`으로 바뀌고 `DEPOSIT_CALLBACK`이 등록 URL로 온다. 본문 `secret`을 승인 응답 `secret`과 비교한다.
- 영향: VE2-4(취소된 계좌 입금), VE4-3(기한 뒤 입금)은 실제 은행 입금이 아니라 이 버튼으로 시도한다. 버튼이 아예 보이지 않거나 눌리지 않는 것도 "막힘"의 한 형태로 기록한다(실제 은행 입금에서의 동작과 같다고 단정하지 않는다).

**P4 확인 내용** (토스 [API 레퍼런스](https://docs.tosspayments.com/reference) 가상계좌 발급 API `validHours`)
- 최대 `2160`시간(90일), 값이 없으면 기본 `168`시간(7일). 최소값은 문서에 적혀 있지 않다. 결제창 SDK의 `validHours`도 같은 범위인지는 문서로 확인하지 못했다 → VE4-1에서 `1`을 넣어 토스 응답 `dueDate`가 발급 + 1시간인지로 확인한다.
- 같은 레퍼런스의 `dueDate` 설명: "`dueDate`이 지난 시점에 입금을 시도하면 실패합니다." Q1의 문서상 답이다. VE4-3에서 실제로 확인한다.

### 1-3. 이 문서에서 쓰는 설정값
- 입금 대사: 1분마다 실행(승인 → 취소 → 입금 회차 순), 입금 확정 대기 5분, 만료 여유 10분 (`application.yaml`)
- 회차를 기다리지 않고 바로 돌리려면 수동 입금 대사 API를 호출합니다.
```bash
curl -s -X POST http://localhost:8080/api/admin/reconciliations/deposits
```

### 1-4. 가상계좌 확인 쿼리
```sql
-- {ORDER_ID}는 주문 PK
SELECT o.id, o.order_no, o.status AS order_status,
       p.id AS payment_id, p.status AS payment_status, p.method, p.failure_code, p.approved_amount, p.payment_key
FROM orders o LEFT JOIN payment p ON p.order_id = o.id
WHERE o.id = {ORDER_ID};

SELECT id, bank_code, account_number, due_date,
       secret IS NOT NULL AS has_secret, check_requested_at, deposit_seen_at
FROM payment_virtual_account
WHERE payment_id = {PAYMENT_ID};

SELECT id, status, failure_code, reason FROM payment_cancel WHERE order_id = {ORDER_ID};

SELECT p.id, p.stock FROM product p JOIN order_item oi ON oi.product_id = p.id WHERE oi.order_id = {ORDER_ID};
```
계좌번호는 결과 기록에 끝 4자리만 남깁니다.

## 2. VE1. 발급 → 입금 → 웹훅 → 우리 주문 `PAID` (상품 1 × 재고 5, 수량 1, 1,000원)

### VE1-1. 상품 등록, 주문 생성
```bash
curl -s -X POST http://localhost:8080/api/products \
  -H "Content-Type: application/json" -d '{"name":"E2E 가상계좌 상품","price":1000,"stock":5}'
curl -s -X POST http://localhost:8080/api/orders \
  -H "Content-Type: application/json" -d '{"memberId":1,"items":[{"productId":{PRODUCT_ID},"quantity":1}]}'
```
- 기록: `PRODUCT_ID`, `ORDER_ID`, `ORDER_NO`

### VE1-2. 결제창에서 가상계좌 선택 → 승인 (사용자)
- 결제창(P1)에서 가상계좌로 인증하고 `PAYMENT_KEY`를 받습니다.
```bash
curl -s -X POST http://localhost:8080/api/orders/{ORDER_ID}/payments/approve \
  -H "Content-Type: application/json" -H "Idempotency-Key: e2e-va-approve-1" \
  -d '{"amount":1000,"paymentKey":"{PAYMENT_KEY}","method":"VIRTUAL_ACCOUNT"}'
```
- 기대 응답: 200, 우리 주문 `WAITING_FOR_DEPOSIT`, 우리 Payment `WAITING_FOR_DEPOSIT`, `virtualAccount`(은행 코드, 계좌번호, 입금 기한). `secret`은 응답에 없음
- 기대 DB: 계좌 행 1개, `has_secret=1`, `due_date` = 토스 응답의 `dueDate`, 재고 **4**
- 기록: `PAYMENT_ID`, 은행 코드, 계좌번호 끝 4자리, `due_date`

### VE1-3. 토스 결제 조회 (Q4)
```bash
curl -s -i https://api.tosspayments.com/v1/payments/{PAYMENT_KEY} -H "$AUTH"
```
- 확인: 토스 결제 `status=WAITING_FOR_DEPOSIT`, `method`, `virtualAccount.bankCode`·`accountNumber`·`dueDate`가 있는지, `virtualAccount.secret`이 null인지(F3)
- 우리 파서가 읽는 필드는 `status`, `totalAmount`, `method`, `virtualAccount`입니다.

### VE1-4. 입금 (사용자, P3의 방법으로)
- 기대: 수십 초 안에 서버 로그에 웹훅 수신이 찍힘
- 기대 DB: `check_requested_at` 찍힘. 우리 주문은 아직 `WAITING_FOR_DEPOSIT` (웹훅은 상태를 바꾸지 않음)
- 기록: 웹훅 본문(`secret` 값은 지우고 일치 여부만), 수신 시각, 몇 번 왔는지

### VE1-5. 입금 대사 1회차 (1분 기다리거나 수동 API)
- 기대 DB: `deposit_seen_at` 찍힘, `check_requested_at` 지워짐, 우리 주문 `WAITING_FOR_DEPOSIT`

### VE1-6. 5분 뒤 입금 대사
- 기대 DB: 우리 주문 `PAID`, 우리 Payment `APPROVED`, `approved_amount=1000`, 재고 **4**
- 기대 토스: 토스 결제 `DONE` (VE1-3 조회로 확인)

## 3. VE2. 입금 전 취소 (Q5, 새 주문 수량 1)

### VE2-1. VE1-1 ~ VE1-2로 새 주문을 발급까지
- 기록: `ORDER_ID_2`, `PAYMENT_KEY_2`, `PAYMENT_ID_2`

### VE2-2. 우리 서버로 취소 (입금 전이라 환불 계좌 없음)
```bash
curl -s -X POST http://localhost:8080/api/orders/{ORDER_ID_2}/payments/cancel \
  -H "Content-Type: application/json" -H "Idempotency-Key: e2e-va-cancel-before-1" \
  -d '{"reason":"E2E 입금 전 취소"}'
```
- 기대 응답: 200, 우리 주문 `CANCELED`, 우리 Payment `CANCELED`
- 기대 DB: `payment_cancel` 1행 `COMPLETED`, 재고가 차감 전으로 복구
- 기대 토스: 토스 결제 `CANCELED` (조회로 확인)

### VE2-3. 취소 뒤 웹훅이 오는가 (Q5)
- 취소 후 몇 분간 서버 로그에서 웹훅 수신을 봅니다.
- 오면: 본문 `status`, `check_requested_at`이 찍혔는지 기록합니다. 우리 주문 `CANCELED`는 입금 대사 대상이 아니므로 조회가 늘지 않아야 합니다(대사 회차 로그 `대상=0`).

### VE2-4. 취소된 계좌에 입금 시도 (사용자)
- 기대: 토스가 입금을 막음(F7: 호출 즉시 계좌 반납). 막히지 않으면 Q1과 같은 문제로 기록합니다.

## 4. VE3. 입금 후 취소 (Q2, Q3, 새 주문 수량 1)

### VE3-1. VE1 전체로 새 주문을 우리 주문 `PAID`까지
- 기록: `ORDER_ID_3`, `PAYMENT_KEY_3`

### VE3-2. 토스에 직접 환불 계좌 없이 취소 (Q2)
우리 서버는 환불 계좌가 없으면 토스를 부르지 않고 400 `REFUND_ACCOUNT_REQUIRED`를 줍니다. 그래서 토스의 반응은 직접 호출로 봅니다.
```bash
curl -s -i -X POST https://api.tosspayments.com/v1/payments/{PAYMENT_KEY_3}/cancel \
  -H "$AUTH" -H "Content-Type: application/json" \
  -H "Idempotency-Key: e2e-va-cancel-no-refund-1" \
  -d '{"cancelReason":"E2E 환불 계좌 없는 취소"}'
```
- 기대: 4xx 거절. 상태 코드와 `code`를 기록합니다. 우리 클라이언트는 이 응답을 "명확한 거절"로 분류해야 합니다(5xx·결과 모름 코드면 분류를 다시 봐야 함).
- **거절되지 않고 취소되면:** 토스와 우리 DB가 어긋납니다(토스 결제 `CANCELED`, 우리 주문 `PAID`). 이후 단계는 멈추고 결과만 기록합니다.

### VE3-3. 우리 서버로 환불 계좌를 넣어 취소 (Q3)
```bash
# 먼저 환불 계좌 없이 → 400 REFUND_ACCOUNT_REQUIRED, 토스 호출 없음, payment_cancel 행 없음
curl -s -X POST http://localhost:8080/api/orders/{ORDER_ID_3}/payments/cancel \
  -H "Content-Type: application/json" -H "Idempotency-Key: e2e-va-cancel-after-0" \
  -d '{"reason":"E2E 입금 후 취소"}'

# 환불 계좌를 넣어서
curl -s -X POST http://localhost:8080/api/orders/{ORDER_ID_3}/payments/cancel \
  -H "Content-Type: application/json" -H "Idempotency-Key: e2e-va-cancel-after-1" \
  -d '{"reason":"E2E 입금 후 취소","refundReceiveAccount":{"bankCode":"{은행 코드}","accountNumber":"{테스트 계좌}","holderName":"{예금주}"}}'
```
- 기대 응답: 200, 우리 주문 `CANCELED`, 우리 Payment `CANCELED`, 재고 복구
- 확인 (Q3): 토스 취소 응답의 `status`. `CANCELED`가 아니면(예: 환불 진행 중 상태) 응답 본문 전체 구조를 기록합니다. 우리 서버 로그에 계좌번호·예금주가 찍히지 않았는지도 봅니다.

## 5. VE4. 입금 기한 만료와 기한 뒤 입금 (Q1, 새 주문 수량 1)

### VE4-1. `validHours`를 짧게(P4) 해서 발급
- 기록: `ORDER_ID_4`, `PAYMENT_KEY_4`, `due_date`

### VE4-2. 기한이 지난 직후 토스 결제 조회
- 기대: 토스 결제 `WAITING_FOR_DEPOSIT` 그대로, 웹훅 없음(F5)

### VE4-3. 기한이 지난 계좌에 입금 시도 (Q1, 사용자)
- 기록: 막혔는가. 막혔다면 어떤 화면·응답으로 막혔는가

### VE4-4. 기한 + 10분 뒤 입금 대사
- 기대 DB: 우리 주문 `FAILED`, 우리 Payment `FAILED` + `VIRTUAL_ACCOUNT_EXPIRED`, 재고 복구
- VE4-3에서 입금이 들어갔다면: 대사가 토스 결제 `DONE`을 보고 확정 대기로 가거나(기한 + 10분 전에 반영), 이미 우리 주문 `FAILED`라면 웹훅 확인 요청이 찍힌 뒤 `log.error`만 남깁니다(알려진 한계). 어느 쪽이었는지 기록합니다.

## 6. 결과 기록

실행하면서 채웁니다. 시크릿 키, `Authorization` 헤더, 웹훅 `secret` 값, 계좌번호 전체, 예금주는 남기지 않습니다.

**실행 일시:** 2026-12-14 21:10 ~
**준비 확인:** 21:10 ngrok 터널 → `localhost:8080` 연결. 터널 주소로 가짜 웹훅(`orderId=e2e-tunnel-check`)을 보내 200 + `log.warn`("대상 계좌가 없다")을 확인했다(상태 변화 없음)
**ID (VE1 다시):** ORDER_ID=14798 / ORDER_NO=01a2748a-9c3f-798c-8ee6-b414cb2e6804 (21:32:50 생성) / PAYMENT_KEY=tviva261214o4Y0gg7qR15eu / PAYMENT_ID=14797
**ID (VE4):** PRODUCT_ID_4=2114 (상품명 `VE4`, 1000원, 재고 5) / ORDER_ID_4=14801 / ORDER_NO_4=01a27523-e124-7ffa-923d-a06c6ab4b474 (12-15 00:20:15 생성, 수량 1) / PAYMENT_KEY_4=tviva26121502JrcozvrgtEb / PAYMENT_ID_4=14800
**ID (VE3):** PRODUCT_ID_3=2113 (상품명 `VE3`, 1000원, 재고 5) / ORDER_ID_3=14800 / ORDER_NO_3=01a27508-10c4-77f2-8f71-568ec92d032f (23:49:52 생성, 수량 1) / PAYMENT_KEY_3=tviva261214ToPSNf0zikx6E / PAYMENT_ID_3=14799
**ID (VE2):** ORDER_ID_2=14799 / ORDER_NO_2=01a274da-81c5-7504-9b23-12d3301d00ea (23:00:06 생성, 상품 2112 수량 1, 생성 시 재고 3) / PAYMENT_KEY_2=tviva261214c6SHdkroJVsw5 / PAYMENT_ID_2=14798
**ID (VE1 첫 시도, 웹훅 유실):** PRODUCT_ID=2112 / ORDER_ID=14797 / ORDER_NO=01a27475-e568-73f8-ab8f-3bf67e33b1ea / PAYMENT_KEY=tviva261214QXmKcBdfd1l6S / PAYMENT_ID=14796

| 단계 | 기대 | 실제 (응답 코드, 주요 필드) | DB 상태 (우리 주문 / 우리 Payment / 재고 / 계좌 행) | 결과 |
|---|---|---|---|---|
| VE1-2 발급 | 200, WAITING_FOR_DEPOSIT, 계좌 | 21:17:12 **200**. 우리 주문·Payment `WAITING_FOR_DEPOSIT`, `virtualAccount`: 은행 `88`, 계좌 끝 `3446`, `dueDate=2026-12-15T21:16:28`(결제창 인증 21:16:28 + `validHours` 24). 응답에 `secret` 없음 | `WAITING_FOR_DEPOSIT` / `WAITING_FOR_DEPOSIT`(`method=VIRTUAL_ACCOUNT`, `approved_amount` NULL) / 4 / 계좌 행 1개, `has_secret=1`, `due_date` 응답과 같음, 두 시각 컬럼 NULL | 통과 |
| VE1-2 발급 (14798) | 200, WAITING_FOR_DEPOSIT, 계좌 | 승인 **200**(사용자 실행). 우리 주문·Payment `WAITING_FOR_DEPOSIT`, 은행 `06`, 계좌 끝 `6695`, `dueDate=2026-12-15T21:34:08` | `WAITING_FOR_DEPOSIT` / `WAITING_FOR_DEPOSIT`(`VIRTUAL_ACCOUNT`, `approved_amount` NULL) / 3 / 계좌 행 id=2, `has_secret=1`, 두 시각 NULL | 통과 |
| VE1-3 조회 (Q4) | virtualAccount 있음 | 21:2x **200**. 토스 결제 `WAITING_FOR_DEPOSIT`, `method=가상계좌`, `totalAmount=1000`, `virtualAccount`에 `bankCode=88`·`accountNumber`(끝 `3446`)·`dueDate=2026-12-15T21:16:28+09:00` 있음. `virtualAccount.secret` 필드는 없음. **최상위 `secret`은 null이 아님**(토스 문서 "조회 때는 null"(F3)과 다름, 승인 때 저장한 값과 같은지 확인 중) | 변화 없음 | Q4 통과 |
| VE1-4 입금 → 웹훅 | check_requested_at 찍힘 | 21:25:51 개발자센터 "입금처리". **1차: 웹훅 URL을 경로 없이 도메인만 등록한 실수**로 21:27:24 `POST /` → 우리 서버 404. 그 요청 본문: `{createdAt: "2026-12-14T21:25:51.000000"(오프셋 없음, 소수 6자리), secret, orderId: ORDER_NO, status: "DONE", transactionKey: "txrd_..."}` → `DepositCallbackRequest` 5필드와 일치. `secret`은 SHA-256 앞 12자리·길이로 비교해 우리 저장값과 같음. 헤더 `User-Agent: tosspayments`, `Tosspayments-Webhook-Transmission-Retried-Count: 1`, `...-Transmission-Time`. 21:31:22 재전송 2회째(헤더 `Retried-Count: 2`)는 **URL을 고친 뒤인데도 `POST /`**로 옴 → 진행 중인 재전송은 처음 URL로 가는 것으로 보임. 간격 1분·4분은 문서(1, 4, 16, 64, 256, 1024, 4096분)와 같음. 개발자센터 전송 기록에 문서의 "다시 시도" 버튼이 없었음(사용자 확인). → 웹훅 경로는 새 주문(14798)으로 다시 확인 | 우리 주문 `WAITING_FOR_DEPOSIT`, 계좌 행 두 시각 NULL | 14797은 웹훅 유실 |
| VE1-4 입금 → 웹훅 (14798) | check_requested_at 찍힘 | 21:36:42 입금처리 → **같은 초에** `POST /api/webhooks/toss/deposit-callback` **200**, 헤더 `Retried-Count: 0`(첫 전송). 로그 `입금 웹훅 확인 요청 기록 ... status=DONE, secretChecked=true`. 1분 넘게 지켜본 동안 1번만 옴 | `check_requested_at=21:36:42.424` (대사 전), 우리 주문 `WAITING_FOR_DEPOSIT` | 통과 |
| VE1-5 대사 1회차 | deposit_seen_at 찍힘 | 21:36:48 입금 대사 회차 `대상=1, 확정=0, 건너뜀=1`(표시 컬럼 변경은 건너뜀으로 셈), 소요 478ms(토스 조회 1건) | 우리 주문 `WAITING_FOR_DEPOSIT`, `check_requested_at` NULL로 지워짐, `deposit_seen_at=21:36:48.681` | 통과 |
| VE1-6 5분 뒤 대사 (14798) | PAID / APPROVED | 21:40:48 회차 `대상=0`(4분 경과, 아직 대기). **21:41:49 회차 `대상=1, 확정=1`**(`deposit_seen_at` + 5분 1초), 소요 525ms. 같은 시각 `[결제 완료 알림] orderId=14798, amount=1000`. 이후 회차 `대상=0` | `PAID`(21:41:49) / `APPROVED`, `approved_amount=1000`, `failure_code` NULL / 3(그대로) / `deposit_seen_at` 남아 있음 | 통과 |
| VE2-1 발급 (14799) | 200, WAITING_FOR_DEPOSIT, 계좌 | 승인 **200**(사용자 실행). 우리 주문·Payment `WAITING_FOR_DEPOSIT`, 은행 `03`, 계좌 끝 `7858`, `dueDate=2026-12-15T23:01:16` | `WAITING_FOR_DEPOSIT` / `WAITING_FOR_DEPOSIT`(`VIRTUAL_ACCOUNT`, `approved_amount` NULL) / 2 / 계좌 행 id=3, `has_secret=1`, 두 시각 NULL | 통과 |
| VE2-2 입금 전 취소 | CANCELED / CANCELED, 재고 복구 | 23:03:25 취소 요청(환불 계좌 없음) → **200** 약 1초. 우리 주문 `CANCELED`, 우리 Payment `CANCELED`, 응답 `virtualAccount=null` | `CANCELED` / `CANCELED`(`approved_amount` NULL) / **3**(복구) / `payment_cancel` id=3 `COMPLETED`, 항목 `CANCELED`, 계좌 행 두 시각 NULL. 토스 결제 조회(사용자): `status=CANCELED`, `approvedAt=null`, `balanceAmount=0`, `cancels[0]`: `cancelStatus=DONE`·`cancelAmount=1000`·`canceledAt=23:03:25`. `virtualAccount.dueDate`가 **취소 시각 23:03:25로 당겨짐**(발급 때 `2026-12-15T23:01:16`), `expired=true`, `refundStatus=NONE` → 취소 즉시 계좌가 닫힌 것으로 보임(F7). 우리 `due_date`는 발급 값 그대로지만 우리 주문 `CANCELED`라 입금 대사 대상이 아니어서 쓰이지 않음 | 통과 |
| VE2-3 취소 뒤 웹훅 (Q5) | ? | **온다.** 취소 23:03:25 → 계좌 행 id=3 `check_requested_at=23:04:30.208` (약 65초 뒤). 서버 로그 23:04:30.211 `입금 웹훅 확인 요청 기록 ... status=CANCELED, transactionKey=txrd_...(토스 조회의 `cancels[0].transactionKey`와 같음), secretChecked=true`. 우리 로그는 헤더를 남기지 않아 `Retried-Count`는 모름 → 65초가 첫 전송 지연인지 재전송인지 미확인 | `CANCELED` / `CANCELED` / 3 / `check_requested_at` 찍힌 채 남음, `deposit_seen_at` NULL | Q5: 온다 |
| VE2-4 취소된 계좌 입금 | 막힘 | 개발자센터 "입금처리" 버튼이 **비활성화**(눌리지 않음, 사용자 확인). 실제 은행 입금에서도 같다고 단정하지 않음(1절 P3). 토스 조회 `virtualAccount.expired=true`·`dueDate`=취소 시각과 일치 | `CANCELED` / `CANCELED` / 3 / 변화 없음 | 막힘(버튼 비활성) |
| VE3-1 발급·입금 (14800) | 200 WAITING_FOR_DEPOSIT → 웹훅 → PAID | 승인 **200**(사용자 실행). 우리 주문·Payment `WAITING_FOR_DEPOSIT`, 은행 `11`, 계좌 끝 `5618`, `dueDate=2026-12-15T23:50:29`. 입금처리 → 23:52:30.474 웹훅 `status=DONE, secretChecked=true` | 23:52:49 `WAITING_FOR_DEPOSIT` / `WAITING_FOR_DEPOSIT` / 4 / 계좌 행 id=4, `has_secret=1`, `check_requested_at=23:52:30.470`, `deposit_seen_at` NULL → 대사 1회차: `deposit_seen_at=23:52:54.741`, `check_requested_at` 지워짐 → 23:57:55 이전 회차(6초 간격 관찰): `PAID` / `APPROVED`, `approved_amount=1000`, `failure_code` NULL / 4(그대로) | 통과 |
| VE3-2 환불 계좌 없는 직접 취소 (Q2) | 4xx 거절 | **거절됨.** 본문 `{"code":"INVALID_REFUND_ACCOUNT_NUMBER","message":"잘못된 환불 계좌번호입니다."}`. **HTTP 400** (같은 멱등키로 다시 보내 확인, 00:06:50 KST, 같은 응답). "계좌 필요" 전용 코드가 아니라 "잘못된 계좌번호"로 옴. 우리 `TossPaymentClient`의 결과 모름 코드 목록(`CANCEL_UNKNOWN_RESULT_CODES`)에 없으므로 4xx면 명확한 거절로 분류됨 | `PAID` / `APPROVED` / 4 / `payment_cancel` 0행 (우리 서버를 거치지 않았으므로 변화 없음) | Q2: 거절 |
| VE3-3① 우리 서버로 환불 계좌 없이 취소 | 400 REFUND_ACCOUNT_REQUIRED, 토스 호출 없음 | 00:09:04 **400** `PAYMENT_016` "입금된 가상계좌 결제를 취소하려면 환불받을 계좌가 필요합니다." | `PAID` / `APPROVED` / 4 / `payment_cancel` 0행 | 통과 |
| VE3-3② 환불 계좌 넣은 취소 (Q3) | 200, 토스 결제 CANCELED? | 사용자 실행 → **200**, 우리 주문 `CANCELED`, 우리 Payment `CANCELED`. `payment_cancel` 생성 00:12:03.632 → 확정 00:12:05.350 (토스 왕복 약 1.7초). 우리 클라이언트는 **2xx + 본문 `status=CANCELED`일 때만** 성공으로 보므로(`TossPaymentClient.java:282`) **토스 취소 응답이 바로 토스 결제 `CANCELED`였음**(Q3: 환불 2일 뒤 진행과 별개로 결제 상태는 즉시 `CANCELED`). 취소 6.5초 뒤 00:12:11.892 웹훅 `status=CANCELED, secretChecked=true` → VE2-3과 같이 표시가 찍혀 남음 | `CANCELED` / `CANCELED` / **5**(복구) / `payment_cancel` id=4 `COMPLETED`, 항목 `CANCELED`, `check_requested_at=00:12:11.892`(남음), `deposit_seen_at=23:52:54.741`(남음) | 통과. 서버 로그에 환불 계좌번호 안 찍힘(사용자 확인) |
| VE4-1 발급 `validHours=1` (14801) | 200, dueDate = 인증 + 1시간 | 승인 **200**(사용자 실행). 우리 주문·Payment `WAITING_FOR_DEPOSIT`, 은행 `03`, 계좌 끝 `7316`, `dueDate=2026-12-15T01:21:08` → 인증 약 00:21:08 + **1시간**. `validHours=1`(최소값) 결제창에서 적용됨(P4) | 00:22:35 `WAITING_FOR_DEPOSIT` / `WAITING_FOR_DEPOSIT`(`VIRTUAL_ACCOUNT`, `approved_amount` NULL) / 4 / 계좌 행 id=5, `has_secret=1`, `due_date=01:21:08`, 두 시각 NULL | 통과 |
| VE4-2 기한 직후 조회 | WAITING_FOR_DEPOSIT, 웹훅 없음 | 기한 01:21:08 → 01:23 전후 조회(사용자): 토스 결제 **`WAITING_FOR_DEPOSIT` 그대로**(F5), `dueDate=01:21:08` 그대로, **`virtualAccount.expired=true`**(문서로 확인 못 했던 것: 기한이 지나면 `true`가 됨), `balanceAmount=1000`, `cancels=null`. 웹훅 없음(01:23:42까지 `check_requested_at` NULL). 우리 코드는 `expired`를 읽지 않음 | 01:23 `WAITING_FOR_DEPOSIT` / `WAITING_FOR_DEPOSIT` / 4 / 두 시각 NULL | 통과 |
| VE4-3 기한 뒤 입금 (Q1) | 막힘? | 01:2x 개발자센터 "입금처리" 버튼은 **활성 상태로 눌리지만 아무 반응 없음**(오류 메시지 없음, 버튼 그대로, 사용자 확인). VE2-4(취소된 계좌: 버튼 비활성)와 다른 모양. 웹훅 없음(01:29:54까지 `check_requested_at` NULL). 입금 시도 뒤 토스 조회(사용자): 토스 결제 **`WAITING_FOR_DEPOSIT` 그대로**, `balanceAmount=1000`, `lastTransactionKey` 발급 때와 같음, `depositorName=null` → 입금 안 들어감 | 01:29 `WAITING_FOR_DEPOSIT` / `WAITING_FOR_DEPOSIT` / 4 / 두 시각 NULL | Q1: 막힘 (개발자센터 버튼은 눌리지만 무반응. 실제 은행 입금은 미확인) |
| VE4-4 기한 + 10분 뒤 입금 대사 | FAILED / FAILED + VIRTUAL_ACCOUNT_EXPIRED, 재고 복구 | 만료 기준 01:31:08(`due_date` 01:21:08 + 여유 10분) → **01:31:58 대사 회차**에서 전이(기준 후 50초, 1분 주기 안). 토스 결제는 `WAITING_FOR_DEPOSIT` 그대로였으므로 "조회 `WAITING_FOR_DEPOSIT` + 만료 판정 대상" 경로 | `FAILED`(01:31:58.899) / `FAILED` + `VIRTUAL_ACCOUNT_EXPIRED`, `approved_amount` NULL / **5**(복구) / 항목 `NOT_CANCELED` 그대로, 두 시각 NULL | 통과 |

## 7. 알게 된 것

(실행 후 작성. Q1~Q5마다 답과, 그 답 때문에 바꿀 결정이 있는지)
