# Intent

## 1. 서비스 요약과 목적
상품을 등록·관리하고, 주문을 결제하는 커머스 백엔드.
**목적은 동시성 제어(락) 학습이다.** 기능을 넓히기보다, 같은 문제를 여러 락 전략으로 풀어보고 테스트로 비교하는 데 집중한다.

## 2. 범위 전제
- 인증·인가는 만들지 않는다. 사용자 식별이 필요한 API는 요청에 `memberId`를 직접 받는다.
- 주문 하나에 여러 상품을 담는다. 상품마다 수량을 가지며, 항목은 최대 20개, 같은 상품을 한 주문에 두 번 담을 수 없다. (phase-05 5-3)
- 결제와 취소는 주문 전체 단위다. 부분 취소는 아직 없다. (6절)

## 3. 단계 (상세는 `.harness/phases/`)
- phase-00: 프로젝트 환경 세팅
- phase-01: 상품 CRUD
- phase-02: 재고 차감과 락 전략 비교
- phase-03: 주문·결제
- phase-04: 실 PG 테스트 연동 (결제 모델 재설계 포함)
- phase-05: 결제 확장과 장애 격리 (다중 상품, 가상계좌, 서킷 브레이커, Outbox)

## 4. 도메인 용어
- **Product:** 판매 상품. 이름, 가격, 재고, 판매 상태를 가진다.
- **ProductStatus:** `ON_SALE`(판매중) / `SOLD_OUT`(품절) / `STOPPED`(판매중지)
- **Order:** 사용자가 상품을 사려는 요청 하나. 주문 항목(OrderItem)을 1개 이상 가진다.
- **OrderItem:** 주문에 담긴 상품 하나와 수량. Order와 N:1, 주문과 함께 생성되고 상품·수량·단가는 바뀌지 않는다.
  - `unit_price`: 주문 생성 시점의 상품 가격. 주문 금액 = Σ(`unit_price` × `quantity`)이고, 나중에 상품 가격이 바뀌어도 이 값으로 다시 계산한다. (부분 취소의 환불 금액 계산에도 쓴다)
  - `cancel_status`: 이 항목이 취소됐는가만 뜻한다. 주문의 결과(결제 대기·실패·만료 등)는 주문 상태가 맡는다.
- **OrderItemCancelStatus:** `NOT_CANCELED`(취소되지 않음) / `CANCELED`(취소됨)
  - 두 값만 둔다. 취소 진행 중·결과 모름은 주문 상태(`CANCELING`, `CANCEL_UNKNOWN`)가, 시도는 PaymentCancel이 맡는다. (`docs/multi-item-order-discussion.md` E절)
  - 이름을 `ORDERED`/`ACTIVE`로 하지 않은 이유: 가장 많이 쌓일 만료·실패 주문 아래에서 "주문됨"·"활성"으로 잘못 읽힌다.
- **OrderStatus:**
  - `PENDING`(결제 대기. 결제를 아직 시작하지 않음)
  - `PAYING`(결제 진행 중. PG 호출이 실제로 나가 있고 응답을 기다리는 중)
  - `PAYMENT_UNKNOWN`(결제 결과 모름. 타임아웃·5xx로 응답을 놓쳐 대사를 기다리는 중)
  - `PAID`(결제 완료)
  - `FAILED`(결제 실패로 종료. 돈이 나가지 않았음이 확정된 상태)
  - `EXPIRED`(만료. 결제를 시작하지 않은 채 버려진 주문)
  - `CANCELING`(취소 진행 중. PG 취소 호출이 나가 있고 응답을 기다리는 중)
  - `CANCEL_UNKNOWN`(취소 결과 모름. 타임아웃·5xx로 응답을 놓쳐 대사를 기다리는 중)
  - `CANCEL_REVIEW`(취소 확인 필요. 취소 대사 조회에서 토스가 `NOT_FOUND_PAYMENT`를 줬다. 이미 결제된 건이 조회되지 않는 장애라 대사 대상에서 빼고 사람이 확인한다)
  - `CANCELED`(취소 완료)
- **Payment:** Order에 대한 **결제 시도 기록**. 승인 결과가 아니라 시도를 기록한다.
  - PG를 호출하기 **전에** `REQUESTED`로 생성한다. (멱등키, `paymentKey`, 금액 저장)
  - `paymentKey`는 결제창 인증 성공 시 클라이언트가 받아 승인 요청에 담아 보내는 값이므로, `REQUESTED` 생성 시점에 항상 채울 수 있다. (NOT NULL)
  - Order와 1:1이다. 재시도는 새 주문으로 하므로 한 주문에 결제 시도는 하나뿐이다.
- **PaymentStatus:**
  - `REQUESTED`(PG 승인 요청 중)
  - `UNKNOWN`(승인 결과 모름. 대사로 확정)
  - `APPROVED`(승인)
  - `FAILED`(실패 확정. `failure_code` 기록)
  - `CANCELED`(취소)
- **PaymentCancel:** 사용자 결제 취소 요청의 **취소 시도 기록**.
  - PG 취소를 호출하기 **전에** `REQUESTED`로 생성한다. (멱등키, 취소 사유 저장)
  - Order와 1:N이다. PG가 취소를 거절하면 주문이 `PAID`로 돌아가 새 키로 다시 취소할 수 있기 때문이다. 진행 중인 시도가 하나뿐인 것은 주문 상태 선점(`PAID → CANCELING`)이 보장한다.
  - 보상 취소(승인 금액 불일치)는 기록하지 않는다. 결과는 Payment(`FAILED` 또는 `UNKNOWN` + `PAYMENT_CANCEL_FAILED`)에 남는다.
  - 주문 상태가 바뀌지 않는 거절(이미 `CANCELED`, 취소할 수 없는 상태)은 시도가 아니므로 기록하지 않는다.
- **PaymentCancelStatus:**
  - `REQUESTED`(PG 취소 요청 중)
  - `UNKNOWN`(취소 결과 모름. 대사로 확정)
  - `COMPLETED`(취소 완료. PG `ALREADY_CANCELED_PAYMENT`·`ALREADY_REFUND_PAYMENT` 포함)
  - `FAILED`(취소 실패 확정. 결제는 살아 있다. `failure_code` 기록)
- **"진행 중"과 "결과 모름"을 구분하는 이유:** 대사 대상을 시간 추측이 아니라 상태로 고를 수 있고, 화면에서 "결제 중"과 "결제 확인 중"을 나눌 수 있으며, 결과 모름 건수가 PG 장애 지표가 된다.

## 5. 비즈니스 규칙

### 상품
- 가격은 0보다 커야 하고, 재고는 0 이상이어야 한다.
- 재고가 0이 되면 상태는 `SOLD_OUT`이 된다.
- `STOPPED` 상품은 목록 조회에 노출하지 않는다.
- 삭제는 소프트 삭제로 처리한다. (주문 이력에서 참조되기 때문)

### 재고·주문·결제
- 동시 주문이 몰려도 재고는 절대 음수가 되면 안 된다.
- 결제 금액은 서버가 주문 정보로 계산한 금액과 PG 승인 금액을 비교해 검증한다. 서버 금액은 항목별 `unit_price` × `quantity`의 합이다.
- **주문 생성 때 재고 확인 (락 없음, 화면 편의):** 모든 항목을 검사한 뒤, 하나라도 주문할 수 없으면 생성을 거절하고 **주문할 수 없는 상품을 모두** 응답에 담는다(409 `STOCK_NOT_AVAILABLE` + `stockShortages`). 첫 상품에서 끊지 않는다. 고객이 빼고 다시 주문한다. 서버가 상품을 말없이 빼고 주문을 만들지 않는다.
  - 목록에 담는 것: 재고 부족(`OUT_OF_STOCK`), 품절·판매중지·소프트 삭제(`NOT_ON_SALE`). 항목마다 상품 id, 요청 수량, 현재 재고를 담는다.
  - DB에 없는 상품 id는 목록이 아니라 404 `PRODUCT_NOT_FOUND`다. (클라이언트가 잘못 보낸 요청)
  - 이 확인은 결제 시작의 락 검사를 대신하지 않는다. 생성과 결제 사이에 다른 주문이 재고를 가져갈 수 있다.
- **결제 시작 때 재고는 전체 성공 또는 전체 실패다.** 금액은 결제창 인증 때 이미 정해졌으므로, 있는 상품만 결제할 수 없다. 항목 하나라도 모자라면 주문 전체를 `FAILED`로 닫는다. (있는 상품만 사려면 "다시 결제"로 새 주문을 만들고, 그 생성 단계에서 품절 상품이 걸린다)
- 같은 주문에 대한 결제 승인은 한 번만 성공해야 한다. (멱등성)
- 결제 취소 시 재고를 복구한다.
- 결제가 확정적으로 실패하면 주문은 `FAILED`로 종료한다. 다시 결제하려면 새 주문을 만든다. (실패 화면의 "다시 결제"는 실패한 주문을 복사해 새 주문을 만든다)
- PG 응답을 받지 못한 경우(타임아웃, 응답 유실, 5xx)는 실패가 아니라 **결과를 모르는 상태**다. `PAYMENT_UNKNOWN`으로 전이하고 대사로 확정한다.
- 결과를 모르는 주문(`PAYING`, `PAYMENT_UNKNOWN`)이 있는 동안에는 화면에서 "결제 확인 중"을 보여주고 다시 결제를 막는다. (승인됐을 수도 있는 결제를 두고 새 주문을 결제하면 이중 결제가 된다)
- 결제를 시작하지 않은 `PENDING` 주문은 일정 시간이 지나면 `EXPIRED`로 만료한다. 주문 생성은 아무것도 소모하지 않으므로 중복 주문은 막지 않고 만료로 정리한다.

### 상태 전이 (아래 간선 외의 전이는 금지한다)
| 흐름 | 전이 |
|---|---|
| 승인 시작 | `PENDING → PAYING` |
| 결제 시작 거절 (PG 호출 전: 재고 부족, 요청 금액 불일치) | `PENDING → FAILED` |
| 승인 결과 | `PAYING → PAID` / `PAYING → FAILED` / `PAYING → PAYMENT_UNKNOWN` |
| 결과 모름 대사 | `PAYMENT_UNKNOWN → PAID` / `PAYMENT_UNKNOWN → FAILED` |
| 서버 중단 추정 대사 | `PAYING`(N분 경과) `→ PAID` / `→ FAILED` |
| 만료 | `PENDING → EXPIRED` (N분 동안 결제를 시작하지 않음) |
| 취소 시작 | `PAID → CANCELING` |
| 취소 결과 | `CANCELING → CANCELED` / `CANCELING → PAID`(PG가 명확히 거절) / `CANCELING → CANCEL_UNKNOWN` |
| 취소 결과 모름 대사 | `CANCEL_UNKNOWN → CANCELED` / `CANCEL_UNKNOWN → PAID` / `CANCEL_UNKNOWN → CANCEL_REVIEW`(조회 `NOT_FOUND_PAYMENT`) |
| 서버 중단 추정 대사 | `CANCELING`(N분 경과) `→ CANCELED` / `→ PAID` / `→ CANCEL_REVIEW`(조회 `NOT_FOUND_PAYMENT`) |
| 취소 확인 후 재대사 | `CANCEL_REVIEW → CANCEL_UNKNOWN` (사람이 원인을 고친 뒤 수동 API. 다음 대사가 다시 조회해 확정) |

- `FAILED`, `CANCELED`, `EXPIRED`는 최종 상태다. 여기서 다른 상태로 가지 않는다.
- `PAYING → PENDING`처럼 **결제 시도 이전 상태로 되돌리는 간선은 없다.**
  - 예외: `CANCELING → PAID`, `CANCEL_UNKNOWN → PAID`. 취소 시도가 무산된 것(PG 거절, 대사로 취소되지 않았음을 확인)이지 확정된 결과를 지우는 것이 아니다. 취소 시도와 거절 사유는 기록으로 남긴다. (4-3)
- **재고는 결제 시작(`PENDING → PAYING`) 트랜잭션에서 차감한다(선차감).** 재고가 모자라면 PG를 호출하지 않고, 같은 트랜잭션에서 주문을 `FAILED`로 바꾸고 Payment를 `FAILED`(`STOCK_NOT_AVAILABLE`)로 남긴 뒤 커밋한다.
  - 요청 금액이 서버 계산 금액과 다를 때도 같다. (`PAYMENT_REQUEST_AMOUNT_MISMATCH`, 클라이언트가 보낸 금액은 로그로 남긴다)
  - PG를 부르지 않았어도 결제 시도는 있었으므로 기록한다. 같은 키의 재요청은 같은 실패를 받고, 새 키는 `ORDER_NOT_PAYABLE`을 받는다.
  - `→ PAID` 전이(승인, 대사)에서는 재고를 건드리지 않는다.
  - `→ FAILED` 전이(승인 실패, 대사, 보상 취소 후)에서는 같은 트랜잭션에서 재고를 복구한다.
  - `PAYING`, `PAYMENT_UNKNOWN`에 머무는 동안은 재고를 쥐고 있다. 대사 기준 시간 N을 정할 때 이 점을 고려한다.
  - 여러 항목의 차감은 **모든 상품 행을 잠그고 → 전부 검사하고 → 전부 충분할 때만 전부 차감**한다. 거절은 롤백이 아니라 실패 기록 후 커밋이므로, 일부를 차감한 뒤 거절하면 그 재고가 샌다.
  - **잠금 순서:** `orders` 행 → 상품 행 **id 오름차순**. 차감과 모든 복구(승인 실패, 취소, 승인 대사, 취소 대사)가 같은 순서로 잠근다. 순서가 다르면 서로 다른 순서로 상품을 담은 주문끼리 데드락이 난다. (`docs/lock-comparison.md` 5절)
- `PAYING → PAYMENT_UNKNOWN` 전이는 서버가 타임아웃을 감지했을 때만 기록된다. PG 호출 직후 서버가 죽으면 `PAYING`에 남으므로, 대사는 `PAYMENT_UNKNOWN`과 오래된 `PAYING`을 모두 본다.
- 만료(`PENDING → EXPIRED`)와 결제 시작(`PENDING → PAYING`), 대사와 늦게 도착한 응답처럼 여러 경로가 같은 주문을 바꿀 수 있으므로, 모든 전이는 현재 상태를 조건으로 건다.

| Payment 흐름 | 전이 |
|---|---|
| 생성 | 결제 시작 시 `REQUESTED`로 생성 / PG 호출 전 거절이면 처음부터 `FAILED`로 생성 |
| 승인 결과 | `REQUESTED → APPROVED` / `REQUESTED → FAILED` / `REQUESTED → UNKNOWN` |
| 결과 모름 대사 | `UNKNOWN → APPROVED` / `UNKNOWN → FAILED` |
| 서버 중단 추정 대사 | `REQUESTED`(N분 경과) `→ APPROVED` / `→ FAILED` |
| 취소 | `APPROVED → CANCELED` |

- PG가 승인했지만 금액이 서버 금액과 달라 보상 취소한 경우는 `FAILED` + `failure_code`(`PAYMENT_AMOUNT_MISMATCH`)로 남긴다.
- PG가 서버 금액 그대로 승인했는데 우리 DB 반영(`complete`)만 실패하면 **보상 취소하지 않는다.** 고객이 동의했고 돈도 나간 정상 결제이므로 결과 모름(`PAYMENT_UNKNOWN` / `UNKNOWN`, `failure_code` 없음, `approved_amount` 기록)으로 남기고 대사가 `PAID`로 확정한다. 그 기록마저 실패하면 `PAYING`에 남아 오래된 `PAYING`으로 대사된다. (2026-11-26 변경: 처음에는 보상 취소였다)
- 보상 취소 자체가 실패하면 돈이 묶였는지 모르므로 `UNKNOWN`(주문 `PAYMENT_UNKNOWN`) + `failure_code=PAYMENT_CANCEL_FAILED`로 남겨 대사 대상으로 만든다. PG가 승인한 금액은 `approved_amount`에 남긴다. 대사는 승인 여부뿐 아니라 금액까지 비교해야 한다.
  - 대사 처리 (4-4): PG 조회 `CANCELED`면 `FAILED` + 재고 복구. `DONE`이고 금액이 서버 금액과 같으면(2026-11-26 이전에 반영 실패로 보상하려던 건) `PAID`로 확정, 다르면(금액 불일치) 다시 취소하고 성공하면 `FAILED` + 재고 복구.

| PaymentCancel 흐름 | 전이 | 함께 바뀌는 것 |
|---|---|---|
| 생성 | 취소 선점 시 `REQUESTED`로 생성 | 주문 `PAID → CANCELING` (같은 트랜잭션) |
| 취소 결과: 성공 | `REQUESTED → COMPLETED` | 주문 `CANCELING → CANCELED`, Payment `APPROVED → CANCELED`, 재고 복구 |
| 취소 결과: 명확한 거절 | `REQUESTED → FAILED` | 주문 `CANCELING → PAID` |
| 취소 결과: 모름 | `REQUESTED → UNKNOWN` | 주문 `CANCELING → CANCEL_UNKNOWN` |
| 결과 모름 대사 (4-4) | `UNKNOWN → COMPLETED` / `UNKNOWN → FAILED` | 주문 `CANCEL_UNKNOWN → CANCELED`(재고 복구) / `→ PAID` |
| 서버 중단 추정 대사 (4-4) | `REQUESTED`(N분 경과) `→ COMPLETED` / `→ FAILED` | 주문 `CANCELING → CANCELED`(재고 복구) / `→ PAID` |
| 조회 `NOT_FOUND_PAYMENT` (4-4) | `REQUESTED → UNKNOWN` / `UNKNOWN` 그대로 | 주문 `CANCELING`·`CANCEL_UNKNOWN → CANCEL_REVIEW`. 결제 `APPROVED`, 재고 그대로 |
| 취소 확인 후 재대사 (4-4) | `UNKNOWN` 그대로 | 주문 `CANCEL_REVIEW → CANCEL_UNKNOWN` (수동 API) |

- PG 취소 응답이 `ALREADY_CANCELED_PAYMENT` 또는 `ALREADY_REFUND_PAYMENT`이면 성공으로 본다. 첫 시도에서 이 응답이 오면 `log.warn`을 남긴다.
- 같은 키 재요청: 다른 주문·사유면 `IDEMPOTENCY_KEY_REUSED`(422), `COMPLETED`면 첫 결과, `FAILED`면 같은 실패, `REQUESTED`/`UNKNOWN`이면 409 처리 중.
- 새 키 요청: 주문이 `PAID`면 새 시도, `CANCELING`/`CANCEL_UNKNOWN`/`CANCEL_REVIEW`이면 409 처리 중, `CANCELED`면 409 이미 취소됨, 그 밖의 상태면 409 취소할 수 없음. (기록하지 않음)
- `failure_code`에는 `ErrorCode` 이름을 저장한다. 같은 키의 재요청에 같은 에러를 돌려줄 때 그대로 쓴다.
- 취소 진행·결과 모름은 Order 상태(`CANCELING`, `CANCEL_UNKNOWN`)로 관리하고, Payment는 취소가 확정될 때 `CANCELED`가 된다.

| OrderItem 흐름 | 전이 | 함께 바뀌는 것 |
|---|---|---|
| 생성 | 주문 생성 시 `NOT_CANCELED`로 생성 | |
| 취소 확정 | `NOT_CANCELED → CANCELED` (**전 항목**) | 주문 `→ CANCELED`와 같은 트랜잭션 (취소 성공, 취소 결과 모름 대사, 서버 중단 추정 대사) |

- 부분 취소가 없는 동안 "주문이 `CANCELED`면 모든 항목이 `CANCELED`, 아니면 모든 항목이 `NOT_CANCELED`"가 항상 성립한다.
- 주문이 `FAILED`·`EXPIRED`로 끝나도 항목은 `NOT_CANCELED` 그대로다. 취소된 적이 없기 때문이다.
- `CANCELED`인 항목은 다른 상태로 가지 않는다.

## 6. 하지 않는 것
- 인증·인가, 회원 관리
- 장바구니, 쿠폰, 포인트, 배송
- 정산
- 부분 취소: **이후 작업에서 반드시 구현한다.** 지금은 하지 않는다. 설계 출발점은 `docs/multi-item-order-discussion.md` E~F절(취소 단위는 항목 전체, 항목은 `cancel_status` 두 값, 진행 중·결과 모름은 주문 상태). 열기 전에 같은 문서의 "토스 문서로 확인할 것"부터 확인한다.
- Kafka (필요해지면 phase-03 이후 별도로 다룬다)

위 항목이 없어서 생기는 문제(예: 인증이 없어 누구나 남의 주문을 취소할 수 있음)는 이상 보고나 설계 검토에서 지적하지 않는다. 범위 밖인 것을 알고 정한 것이다.

## 7. 결정 기록
phase 파일의 "시작 전에 정할 것"이나 설계 변경으로 정한 내용은 여기에 남긴다. 이유는 사용자가 쓴다.

| 결정 | 선택 | 이유 | 시점 |
|---|---|---|---|
| 결제 재고 차감에 쓸 락 전략 | **비관적 락** (`PessimisticLockPaymentStateService`, 주문·상품 행 `SELECT ... FOR UPDATE`). 비교용 원자적 쿼리 구현(`AtomicUpdatePaymentStateService`)과 낙관적 락 비교 구현·`Product.@Version`은 제거 | (사용자 작성) | phase-03 → 정리: phase-05 5-1 (2026-11-29) |
| 주문 범위 | 한 주문에 여러 상품 (최대 20개, 같은 상품 중복 불가). 결제·취소는 주문 전체 단위 | (사용자 작성) | phase-05 5-3 (2026-11-30) |
| 주문 모델 | `order_item` 신설 (`unit_price` 저장, `uk_order_item_order_product`). 기존 `orders.product_id`·`quantity`는 Flyway로 이관 후 삭제 | (사용자 작성) | phase-05 5-3 (2026-11-30) |
| 항목 상태 | `cancel_status` (`NOT_CANCELED` / `CANCELED`) 두 값을 지금 만든다. 진행 중·결과 모름은 주문 상태가 맡는다 | (사용자 작성) | phase-05 5-3 (2026-11-30) |
| 부분 취소 | 5-3에서는 구현하지 않음. 이후 반드시 구현 (6절) | (사용자 작성) | phase-05 5-3 (2026-11-30) |
| 일부 상품 재고 부족 | 주문 생성: 거절 + 주문할 수 없는 상품 전체 목록 응답. 결제 시작: 주문 전체 `FAILED` (전체 성공 또는 전체 실패) | (사용자 작성) | phase-05 5-3 (2026-11-30) |
| `order_item` 이관 방식 | **V14 하나**로 생성·이관·`orders.product_id`/`quantity` 삭제 (선택 A). V14 적용 후 개발 순서 3~7번이 끝날 때까지 기존 통합 테스트가 깨진 상태를 감수하고, 마이그레이션은 전용 테스트(`OrderItemMigrationTest`)로 검증. 운영 방식(Expand → Migrate → Contract)은 `docs/order-item-expand-contract.md`에 기록만 | (사용자 작성) | phase-05 5-3 (2026-11-30) |

