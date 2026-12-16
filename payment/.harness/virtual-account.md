---
paths:
  - "src/**/*VirtualAccount*"
  - "src/**/*Webhook*"
  - "src/**/*Deposit*"
  - "src/**/*Reconcil*"
  - "src/**/*Cancel*"
---

# 가상계좌 규칙 (phase-05 5-4, 논의 경위: `docs/virtual-account-discussion.md`)

`intent.md` 5절에서 분리했다(2026-12-15). 이름에 `VirtualAccount`·`Webhook`·`Deposit`·`Reconcil`·`Cancel`이 들어간 파일을 열면 자동으로 로드된다(`.claude/rules/virtual-account.md` 심볼릭 링크). 승인 쪽(`PaymentFacade`, `PaymentStateService`, `TossPaymentClient`)에서 가상계좌 발급을 건드리면 직접 읽는다.

- **발급:** 승인(`POST /v1/payments/confirm`) 응답이 `WAITING_FOR_DEPOSIT`이면 주문·Payment를 `WAITING_FOR_DEPOSIT`으로 바꾸고 같은 트랜잭션에서 `payment_virtual_account`를 만든다. 승인 응답을 놓친 주문은 승인 대사 조회가 `WAITING_FOR_DEPOSIT`이면 같은 전이를 하고, 계좌 정보는 조회 응답 `virtualAccount`로 채운다(`secret`은 NULL).
  - phase-04 "대사 구현 세부 ④"(조회 `WAITING_FOR_DEPOSIT`이면 `log.error`만)를 이것으로 바꾼다. `PARTIAL_CANCELED`는 그대로 `log.error`.
- **재고·기한:** 선차감 유지. 입금 대기 동안 재고를 쥔다. 입금 기한 24시간(결제창 `validHours=24`).
- **웹훅:** 등록은 `DEPOSIT_CALLBACK` 하나(`PAYMENT_STATUS_CHANGED`는 등록하지 않는다. 둘 다 등록하면 두 번 온다).
  - 받으면 `secret`을 비교하고 `check_requested_at`만 찍은 뒤 200. 주문 상태를 바꾸지도, 토스를 조회하지도 않는다. 웹훅은 "다시 보라는 신호"다.
  - 저장된 `secret`이 NULL(승인 응답을 놓친 주문)이면 비교를 건너뛴다. 위조 웹훅이 와도 대사 조회가 한 번 늘 뿐 상태는 조회 결과로만 바뀐다.
  - 재전송 멱등: 웹훅 수신 기록 테이블을 두지 않는다. 같은 웹훅은 `check_requested_at`을 덮어쓸 뿐이다.
  - `secret` 불일치, 대상 없음(없는 주문, 카드 결제, 계좌 발급 전)은 찍지 않고 `log.warn` + 200. 다시 받아도 결과가 같아 재전송은 소음만 늘린다. 400은 본문 형식 오류(`orderId` 없음)뿐이다.
  - 주문 상태와 본문 `status`를 보지 않는다(`PAID` 주문에도 찍는다). 찍기는 `check_requested_at` 한 컬럼 UPDATE로 하고 주문 행을 잠그지 않는다. 행 전체 UPDATE(더티 체킹)는 입금 대사가 쓴 `deposit_seen_at`을 덮어쓸 수 있다.
- **입금 대사:** 기존 대사(`PaymentReconciliationFacade`)의 세 번째 회차. 승인 → 취소 → 입금 순서로 한 스레드에서 돌고, 같은 `Pacer`를 쓴다(토스 조회 한도 분당 200건).
  - 대상: ① `check_requested_at` 있음 + 주문 `WAITING_FOR_DEPOSIT`·`PAID`·`FAILED` ② `WAITING_FOR_DEPOSIT`이고 `deposit_seen_at` + 확정 대기 시간 경과 ③ `WAITING_FOR_DEPOSIT`이고 `deposit_seen_at`이 없고 `due_date` + 여유 시간 경과(만료 판정)
    - ①에 `PAID`·`FAILED`를 넣는 이유: 아래 "알려진 한계" 두 경우를 발견하려면 조회해야 한다. 이 주문들은 웹훅이 와야만 대상이 되므로 정상 흐름에서는 조회가 늘지 않는다. (2026-12-14 변경: 처음에는 `WAITING_FOR_DEPOSIT`만이었다)
    - `CANCELING`·`CANCELED` 등 다른 상태는 표시가 있어도 대상이 아니다. 우리 취소에도 웹훅이 오므로(입금 전·후 취소 모두 본문 `status=CANCELED`, 수동 E2E VE2-3·VE3-3, 2026-12-14) 대상에 넣으면 취소마다 조회가 는다. 그런 표시는 지우지 않고 남는다.
  - `WAITING_FOR_DEPOSIT` 주문:
    - 조회 `DONE`: `deposit_seen_at`이 없으면 찍는다. 찍은 지 확정 대기 시간이 지났으면 `PAID`(Payment `APPROVED`).
    - 조회 `WAITING_FOR_DEPOSIT`: `deposit_seen_at`을 지운다. 만료 판정 대상이면 `FAILED` + `VIRTUAL_ACCOUNT_EXPIRED` + 재고 복구.
      - (2026-12-16 변경) 만료로 닫을 때는 `deposit_seen_at`을 지우지 않는다. 읽는 곳이 모두 우리 주문 `WAITING_FOR_DEPOSIT`만 봐서 남아도 동작이 같다. 지우는 것은 기한 전(확정 대기 재시작)뿐이다. (decisions.md "입금 기한 만료 때 `deposit_seen_at`")
    - 조회 `CANCELED`(만료 판정 대상): `FAILED` + `VIRTUAL_ACCOUNT_EXPIRED` + 재고 복구.
    - 그 밖의 조회 결과(만료 판정 대상이 아닌데 `CANCELED`, `NOT_FOUND_PAYMENT`, 금액 불일치 등): 바꾸지 않고 `log.error`.
  - `PAID`·`FAILED` 주문: 상태를 바꾸지 않는다. 조회가 어긋나면(`PAID`인데 `DONE` 아님, `FAILED`인데 `DONE`) `log.error`만 남긴다.
  - 조회 응답을 받았으면 `check_requested_at`을 읽은 값과 같을 때만 지운다. 조회 실패·거절이면 남겨 다음 회차에 다시 본다.
  - 계좌 행은 바꾸는 컬럼 하나만 UPDATE한다(`deposit_seen_at` 찍기·지우기, `check_requested_at` 지우기). 행 전체 UPDATE는 조회하는 사이 웹훅이 찍은 `check_requested_at`을 읽었던 값으로 덮어쓴다.
  - 설정값(운영 근거 없는 초기값): 입금 확정 대기 5분, 만료 여유 시간 10분.
- **입금 확정 대기:** 조회가 `DONE`이어도 바로 `PAID`로 바꾸지 않고, 처음 본 뒤 확정 대기 시간 동안 그대로일 때 `PAID`로 바꾼다. 은행의 입금 취소(입금 뒤 1~2초 ~ 2분 남짓)가 `PAID`를 뒤집지 않게 한다.
- **입금 전 취소:** `WAITING_FOR_DEPOSIT → CANCELING`으로 기존 취소 흐름을 쓴다. 성공이면 주문 `CANCELED`(`FAILED` 아님), Payment `CANCELED`, 재고 복구.
  - 입금 확인 중(`check_requested_at` 또는 `deposit_seen_at` 있음)이면 새 키 취소 요청에 409 "입금 확인 중". 시도가 아니므로 기록하지 않는다. 화면도 같은 조건으로 취소 버튼을 끈다.
- **입금 후 취소:** Payment `method=VIRTUAL_ACCOUNT`이고 주문이 `PAID`면 취소 요청에 환불 계좌(`refundReceiveAccount`: 은행 코드, 계좌번호, 예금주)가 필수다. 토스에 넘기기만 하고 저장하지 않는다. 같은 키 재요청은 지금처럼 주문·사유만 비교한다. 취소 대사는 조회만 하므로 환불 계좌가 필요 없다.
  - 환불 계좌가 필요한데 없으면 토스를 부르지 않고 400 `REFUND_ACCOUNT_REQUIRED`. 주문 상태가 바뀌지 않는 거절이므로 시도로 기록하지 않는다. 결제수단·Payment 상태를 봐야 하므로 주문 락 뒤에 검사하고, 같은 키 재전송은 이 검사보다 먼저 저장된 결과로 답한다.
  - 필요 없는 취소(카드, 입금 전 취소)에 환불 계좌가 오면 거절하지 않고 토스에 보내지 않는다(토스 문서: 다른 결제수단에는 쓰지 않는다).
  - 토스가 계좌를 검증해 거절하면 기존 거절 경로(취소 시도 `FAILED`, 우리 주문 `CANCELING → PAID`)다. 고객은 고친 계좌로 새 키를 보낸다.
  - 계좌번호·예금주는 로그에 남기지 않는다(`toString` 가림).
- **알려진 한계:**
  - `FAILED`(만료) 주문에 조회 `DONE`(여유 10분을 넘겨 반영된 입금): 바꾸지 않고 `log.error`, 사람이 환불한다.
  - `PAID` 주문에 조회 `WAITING_FOR_DEPOSIT`(확정 대기 5분을 넘겨 온 은행 입금 취소): 바꾸지 않고 `log.error`, 사람이 처리한다.
  - 웹훅 서명 헤더(`tosspayments-webhook-signature`)를 검증하지 않는다.
  - 웹훅을 잃어버린 입금(토스 결제 `DONE`인데 우리 `check_requested_at` 없음)은 입금 대사의 만료 판정(`due_date` + 여유 10분) 때 처음 조회되고, 확정 대기 5분을 지나 우리 주문 `PAID`가 된다. 입금부터 최대 입금 기한 24시간 + 15분 늦는다. 고객 문의가 오면 그 주문의 `check_requested_at`을 DB에서 직접 찍어 다음 회차에 조회되게 한다(수동 대사 API는 대상 조건이 같아 이 주문을 고르지 않는다). (`VirtualAccountScenarioTest` V4, 2026-12-14)
  - 우리 가상계좌 취소마다 웹훅 표시(`check_requested_at`)가 지워지지 않고 쌓인다. 조회는 늘지 않고 입금 대사 대상 쿼리가 읽는 행만 는다. 감당할 수 없을 만큼 늘면 다시 본다. (decisions.md "취소된 주문의 웹훅 표시")
  - 수동 E2E로 확인한 토스 동작 (`docs/toss-manual-e2e-virtual-account.md`, 2026-12-15):
    - 기한이 지나도 토스 결제는 `WAITING_FOR_DEPOSIT` 그대로이고 웹훅도 오지 않는다(`virtualAccount.expired`만 `true`). 만료는 우리 `due_date`로 판정한다.
    - 기한 뒤 입금은 막힌다(테스트 환경 개발자센터 입금처리 기준. 실제 은행 입금은 미확인).
    - 입금된 가상계좌를 환불 계좌 없이 취소하면 토스가 400 `INVALID_REFUND_ACCOUNT_NUMBER`로 거절한다(명확한 거절).
    - 입금 후 취소 응답은 바로 토스 결제 `CANCELED`다. 토스 문서의 "환불은 2일 뒤"는 돈이 나가는 시점이고 결제 상태와는 별개다.
