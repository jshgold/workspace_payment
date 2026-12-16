# 상태 전이 다이어그램

`.harness/state-transitions.md` 전이표를 Mermaid로 옮긴 그림이다(2026-12-16). **기준은 전이표다.** 간선을 바꾸면 전이표를 먼저 고치고 이 그림을 맞춘다.

- "대사"는 결과 모름 대사와 서버 중단 추정 대사(N분이 지난 `PAYING`·`CANCELING`)를 함께 가리킨다.
- `[*]`로 가는 상태는 최종 상태다. 다른 상태로 가지 않는다.

## 1. Order

```mermaid
stateDiagram-v2
    direction TB
    [*] --> PENDING: 주문 생성

    PENDING --> EXPIRED: 만료 (N분)
    PENDING --> FAILED: 시작 거절 (재고·금액)
    PENDING --> PAYING: 승인 시작 (재고 차감)

    PAYING --> PAID: 승인 성공 / 대사
    PAYING --> WAITING_FOR_DEPOSIT: 가상계좌 발급 / 대사
    PAYING --> FAILED: 승인 실패 / 대사
    PAYING --> PAYMENT_UNKNOWN: 타임아웃·5xx

    PAYMENT_UNKNOWN --> PAID: 대사
    PAYMENT_UNKNOWN --> WAITING_FOR_DEPOSIT: 대사
    PAYMENT_UNKNOWN --> FAILED: 대사

    WAITING_FOR_DEPOSIT --> PAID: 입금 확정
    WAITING_FOR_DEPOSIT --> FAILED: 입금 기한 만료
    WAITING_FOR_DEPOSIT --> CANCELING: 입금 전 취소 시작
    PAID --> CANCELING: 취소 시작

    CANCELING --> CANCELED: 취소 성공 / 대사
    CANCELING --> PAID: PG 거절 / 대사 (Payment APPROVED)
    CANCELING --> WAITING_FOR_DEPOSIT: PG 거절 / 대사 (Payment WAITING_FOR_DEPOSIT)
    CANCELING --> CANCEL_UNKNOWN: 타임아웃·5xx
    CANCELING --> CANCEL_REVIEW: 대사 NOT_FOUND_PAYMENT

    CANCEL_UNKNOWN --> CANCELED: 대사
    CANCEL_UNKNOWN --> PAID: 대사 (Payment APPROVED)
    CANCEL_UNKNOWN --> WAITING_FOR_DEPOSIT: 대사 (Payment WAITING_FOR_DEPOSIT)
    CANCEL_UNKNOWN --> CANCEL_REVIEW: 대사 NOT_FOUND_PAYMENT

    CANCEL_REVIEW --> CANCEL_UNKNOWN: 수동 API (재대사)

    FAILED --> [*]
    EXPIRED --> [*]
    CANCELED --> [*]
```

- 재고: `PENDING → PAYING`에서 차감, `→ FAILED`(결제 시작 이후)와 `→ CANCELED`에서 복구. `→ PAID`·`→ WAITING_FOR_DEPOSIT`은 재고를 건드리지 않는다.
- `CANCELING`·`CANCEL_UNKNOWN → PAID`·`WAITING_FOR_DEPOSIT`은 허용된 역행 간선이다. 취소 시도가 무산된 것이다. 돌아갈 곳은 Payment 상태로 정한다.
- `PAID → WAITING_FOR_DEPOSIT` 간선은 없다.

## 2. Payment

```mermaid
stateDiagram-v2
    direction TB
    [*] --> REQUESTED: 결제 시작
    [*] --> FAILED: PG 호출 전 거절

    REQUESTED --> APPROVED: 승인 / 대사
    REQUESTED --> WAITING_FOR_DEPOSIT: 가상계좌 발급 / 대사
    REQUESTED --> FAILED: 실패 / 대사
    REQUESTED --> UNKNOWN: 타임아웃·5xx

    UNKNOWN --> APPROVED: 대사
    UNKNOWN --> WAITING_FOR_DEPOSIT: 대사
    UNKNOWN --> FAILED: 대사

    WAITING_FOR_DEPOSIT --> APPROVED: 입금 확정
    WAITING_FOR_DEPOSIT --> FAILED: 입금 기한 만료
    WAITING_FOR_DEPOSIT --> CANCELED: 입금 전 취소 성공
    APPROVED --> CANCELED: 취소 성공

    FAILED --> [*]
    CANCELED --> [*]
```

## 3. PaymentCancel

```mermaid
stateDiagram-v2
    direction TB
    [*] --> REQUESTED: 취소 선점 (주문 → CANCELING)

    REQUESTED --> COMPLETED: 취소 성공 / 대사
    REQUESTED --> FAILED: 명확한 거절 / 대사
    REQUESTED --> UNKNOWN: 타임아웃·5xx / NOT_FOUND_PAYMENT

    UNKNOWN --> COMPLETED: 대사
    UNKNOWN --> FAILED: 대사

    COMPLETED --> [*]
    FAILED --> [*]
```

- 조회 결과가 `NOT_FOUND_PAYMENT`면 `UNKNOWN`은 그대로 두고, 주문만 `CANCEL_REVIEW`로 간다. 수동 API로 주문이 `CANCEL_UNKNOWN`으로 돌아가도 `UNKNOWN`은 그대로다.

## 4. OrderItem · Delivery

```mermaid
stateDiagram-v2
    direction LR
    state OrderItem {
        [*] --> NOT_CANCELED: 주문 생성
        NOT_CANCELED --> CANCELED: 주문 CANCELED와 함께 (전 항목)
        CANCELED --> [*]
    }
    state Delivery {
        [*] --> READY: payment-completed 수신
    }
```
