---
paths:
  - "src/main/java/com/payment/order/**"
  - "src/main/java/com/payment/payment/**"
  - "src/test/java/com/payment/order/**"
  - "src/test/java/com/payment/payment/**"
---
# State Transitions

`intent.md` 5절에서 분리한 상태 전이표다(2026-12-15). **아래 간선 외의 전이는 금지한다.**

- **읽는 때:** `order`·`payment` 패키지 파일을 열면 자동으로 로드된다(`.claude/rules/state-transitions.md` 심볼릭 링크). 그 전에 상태를 바꾸는 코드를 쓸 때, 설계 검토 3번(역행 간선)을 할 때, 상태나 간선을 추가·변경할 때.
- **고치는 때:** 상태 enum이나 간선을 바꾸기 전에 이 파일을 먼저 고치고 사용자에게 확인받는다(ARCHITECTURE 8번).
- 상태 용어 정의는 `intent.md` 4절, 재고 차감·복구와 잠금 순서·결제 결과·취소 요청 규칙은 `intent.md` 5절에 있다.

## 1. Order

| 흐름 | 전이 |
|---|---|
| 승인 시작 | `PENDING → PAYING` |
| 결제 시작 거절 (PG 호출 전: 재고 부족, 요청 금액 불일치. **이후 추가 예정:** 승인 서킷 열림, 2026-12-23 결정·구현 전) | `PENDING → FAILED` |
| 승인 결과 | `PAYING → PAID` / `PAYING → FAILED` / `PAYING → PAYMENT_UNKNOWN` / `PAYING → WAITING_FOR_DEPOSIT`(가상계좌 발급) |
| 결과 모름 대사 | `PAYMENT_UNKNOWN → PAID` / `PAYMENT_UNKNOWN → FAILED` / `PAYMENT_UNKNOWN → WAITING_FOR_DEPOSIT` |
| 서버 중단 추정 대사 | `PAYING`(N분 경과) `→ PAID` / `→ FAILED` / `→ WAITING_FOR_DEPOSIT` |
| 입금 확정 (입금 대사) | `WAITING_FOR_DEPOSIT → PAID` (입금 확정 대기를 지난 뒤) |
| 입금 기한 만료 (입금 대사) | `WAITING_FOR_DEPOSIT → FAILED` |
| 만료 | `PENDING → EXPIRED` (N분 동안 결제를 시작하지 않음) |
| 취소 시작 | `PAID → CANCELING` / `WAITING_FOR_DEPOSIT → CANCELING`(입금 전 취소) |
| 취소 결과 | `CANCELING → CANCELED` / `CANCELING → PAID`·`WAITING_FOR_DEPOSIT`(PG가 명확히 거절) / `CANCELING → CANCEL_UNKNOWN` |
| 취소 결과 모름 대사 | `CANCEL_UNKNOWN → CANCELED` / `CANCEL_UNKNOWN → PAID`·`WAITING_FOR_DEPOSIT` / `CANCEL_UNKNOWN → CANCEL_REVIEW`(조회 `NOT_FOUND_PAYMENT`) |
| 서버 중단 추정 대사 | `CANCELING`(N분 경과) `→ CANCELED` / `→ PAID`·`WAITING_FOR_DEPOSIT` / `→ CANCEL_REVIEW`(조회 `NOT_FOUND_PAYMENT`) |
| 취소 확인 후 재대사 | `CANCEL_REVIEW → CANCEL_UNKNOWN` (사람이 원인을 고친 뒤 수동 API. 다음 대사가 다시 조회해 확정) |

- `FAILED`, `CANCELED`, `EXPIRED`는 최종 상태다. 여기서 다른 상태로 가지 않는다.
- `PAYING → PENDING`처럼 **결제 시도 이전 상태로 되돌리는 간선은 없다.**
  - 예외: `CANCELING → PAID`, `CANCEL_UNKNOWN → PAID`. 취소 시도가 무산된 것(PG 거절, 대사로 취소되지 않았음을 확인)이지 확정된 결과를 지우는 것이 아니다. 취소 시도와 거절 사유는 기록으로 남긴다. (4-3)
  - 같은 예외: `CANCELING → WAITING_FOR_DEPOSIT`, `CANCEL_UNKNOWN → WAITING_FOR_DEPOSIT`(입금 전 취소가 무산됨). 돌아갈 곳은 Payment 상태로 정한다: Payment `WAITING_FOR_DEPOSIT`이면 `WAITING_FOR_DEPOSIT`, `APPROVED`면 `PAID`. (5-4)
  - `PAID → WAITING_FOR_DEPOSIT`(입금 오류)은 만들지 않는다. 입금 확정 대기가 은행의 입금 취소를 덮는다. (5-4, `virtual-account.md`)
- `PAYING → PAYMENT_UNKNOWN` 전이는 서버가 타임아웃을 감지했을 때만 기록된다. PG 호출 직후 서버가 죽으면 `PAYING`에 남으므로, 대사는 `PAYMENT_UNKNOWN`과 오래된 `PAYING`을 모두 본다.
- 만료(`PENDING → EXPIRED`)와 결제 시작(`PENDING → PAYING`), 대사와 늦게 도착한 응답처럼 여러 경로가 같은 주문을 바꿀 수 있으므로, 모든 전이는 현재 상태를 조건으로 건다.

## 2. Payment

| Payment 흐름 | 전이 |
|---|---|
| 생성 | 결제 시작 시 `REQUESTED`로 생성 / PG 호출 전 거절이면 처음부터 `FAILED`로 생성 |
| 승인 결과 | `REQUESTED → APPROVED` / `REQUESTED → FAILED` / `REQUESTED → UNKNOWN` / `REQUESTED → WAITING_FOR_DEPOSIT`(가상계좌 발급) |
| 결과 모름 대사 | `UNKNOWN → APPROVED` / `UNKNOWN → FAILED` / `UNKNOWN → WAITING_FOR_DEPOSIT` |
| 서버 중단 추정 대사 | `REQUESTED`(N분 경과) `→ APPROVED` / `→ FAILED` / `→ WAITING_FOR_DEPOSIT` |
| 입금 확정 | `WAITING_FOR_DEPOSIT → APPROVED` |
| 입금 기한 만료 | `WAITING_FOR_DEPOSIT → FAILED` (`failure_code=VIRTUAL_ACCOUNT_EXPIRED`) |
| 취소 | `APPROVED → CANCELED` / `WAITING_FOR_DEPOSIT → CANCELED`(입금 전 취소 성공) |

## 3. PaymentCancel

| PaymentCancel 흐름 | 전이 | 함께 바뀌는 것 |
|---|---|---|
| 생성 | 취소 선점 시 `REQUESTED`로 생성 | 주문 `PAID`·`WAITING_FOR_DEPOSIT → CANCELING` (같은 트랜잭션) |
| 취소 결과: 성공 | `REQUESTED → COMPLETED` | 주문 `CANCELING → CANCELED`, Payment `APPROVED`·`WAITING_FOR_DEPOSIT → CANCELED`, 재고 복구 |
| 취소 결과: 명확한 거절 | `REQUESTED → FAILED` | 주문 `CANCELING → PAID`(Payment `APPROVED`) / `→ WAITING_FOR_DEPOSIT`(Payment `WAITING_FOR_DEPOSIT`) |
| 취소 결과: 모름 | `REQUESTED → UNKNOWN` | 주문 `CANCELING → CANCEL_UNKNOWN` |
| 결과 모름 대사 (4-4) | `UNKNOWN → COMPLETED` / `UNKNOWN → FAILED` | 주문 `CANCEL_UNKNOWN → CANCELED`(재고 복구) / `→ PAID`·`WAITING_FOR_DEPOSIT`(Payment 상태로) |
| 서버 중단 추정 대사 (4-4) | `REQUESTED`(N분 경과) `→ COMPLETED` / `→ FAILED` | 주문 `CANCELING → CANCELED`(재고 복구) / `→ PAID`·`WAITING_FOR_DEPOSIT`(Payment 상태로) |
| 조회 `NOT_FOUND_PAYMENT` (4-4) | `REQUESTED → UNKNOWN` / `UNKNOWN` 그대로 | 주문 `CANCELING`·`CANCEL_UNKNOWN → CANCEL_REVIEW`. 결제 `APPROVED`, 재고 그대로 |
| 취소 확인 후 재대사 (4-4) | `UNKNOWN` 그대로 | 주문 `CANCEL_REVIEW → CANCEL_UNKNOWN` (수동 API) |

## 4. OrderItem

| OrderItem 흐름 | 전이 | 함께 바뀌는 것 |
|---|---|---|
| 생성 | 주문 생성 시 `NOT_CANCELED`로 생성 | |
| 취소 확정 | `NOT_CANCELED → CANCELED` (**전 항목**) | 주문 `→ CANCELED`와 같은 트랜잭션 (취소 성공, 취소 결과 모름 대사, 서버 중단 추정 대사) |

- 부분 취소가 없는 동안 "주문이 `CANCELED`면 모든 항목이 `CANCELED`, 아니면 모든 항목이 `NOT_CANCELED`"가 항상 성립한다.
- 주문이 `FAILED`·`EXPIRED`로 끝나도 항목은 `NOT_CANCELED` 그대로다. 취소된 적이 없기 때문이다.
- `CANCELED`인 항목은 다른 상태로 가지 않는다.

## 5. Delivery

| Delivery 흐름 | 전이 | 함께 바뀌는 것 |
|---|---|---|
| 생성 | 결제 완료 메시지(Kafka `payment-completed`)를 받으면 `READY`로 생성 | 없음. 우리 주문·Payment를 읽거나 바꾸지 않는다 |

- 지금은 간선이 없다. `READY`에서 다른 상태로 가지 않는다. (6-2, 2026-12-16)
- `READY → CANCELED` 등은 결제 취소 이벤트를 붙일 때 이 표에 먼저 추가한다. 그때 순서 역전(취소 메시지가 결제 완료보다 먼저 옴)과 출고 뒤 취소를 함께 정한다.
