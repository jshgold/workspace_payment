# 결제 완료 Outbox + 슬랙 알림 확인 (phase-06 6-1, 2026-12-16)

설계 경위: `docs/payment-outbox-discussion.md`, 결정: `.harness/decisions.md` "Outbox 칼럼" ~ "Outbox 대상 조회 인덱스"

## 1. 무슨 문제

- 결제 완료 후처리는 `PaymentCompletedEvent`를 `AFTER_COMMIT` + `@Async` 리스너가 받아 로그 한 줄을 남기는 방식이었다.
- 이벤트가 프로세스 메모리에만 있어서, 결제 커밋과 리스너 실행 사이에 서버가 죽으면 알림이 사라진다.
- 대사는 결과를 모르는 주문만 보고, 이미 우리 주문 `PAID`인 건은 다시 보지 않는다. 사라진 알림을 다시 보내는 곳이 없다.
- 슬랙 알림을 고객 결제 완료 알림(문자·알림톡)의 대역으로 보기로 했으므로(한 건이라도 빠지면 고객 문의), 유실되면 안 된다.

## 2. 그래서 만든 테스트

자동 테스트 (`./gradlew test --tests "*PaymentCompletedOutboxTest" --tests "*PaymentOutboxTest" --tests "*SlackPaymentNotifierTest"`)

| 테스트 | 확인하는 것 |
|---|---|
| `PaymentCompletedOutboxTest` O1~O7 (MySQL) | 우리 주문 `→ PAID` 세 경로(카드 승인, 승인 대사, 입금 확정)가 같은 트랜잭션에서 Outbox 행 1개를 남긴다. 롤백·재고 부족 거절·결과 모름·입금 대기에서는 행이 없다. 중복 `complete`여도 1개, 두 번째 INSERT는 `UNIQUE(order_id, event_type)`가 막는다 |
| `PaymentCompletedOutboxTest` R1~R6 (MySQL) | 커밋 뒤 워커가 돌기 전에 서버가 죽어도 다시 뜬 워커가 1번 보내고 다시 보내지 않음(R1). 결제 뒤 취소된 주문에도 결제 완료 알림을 보냄(R2). 실패하면 1분 뒤로 미룸(R3), 10번째 실패에 멈춤(R4), 보낸 직후 기록 실패면 한 번 더 보냄(R5, 허용한 중복), 한 행 실패가 다른 행을 막지 않음(R6) |
| `PaymentOutboxTest` (단위) | 재시도 간격 1·2·4·8·16·30·30·30·30분, 멈추기까지 151분. 보낸 행·멈춘 행은 더 바뀌지 않음 |
| `SlackPaymentNotifierTest` (WireMock) | 200이면 `{"text": "[결제 완료] 주문 7, 결제 3, 금액 20,000원"}`을 1번 POST. 400·403·404·429·500·503, 읽기 타임아웃, 연결 실패는 모두 예외(워커가 실패로 셈) |

수동 확인 (실제 슬랙)

- 슬랙 앱 Incoming Webhook URL을 `.env`의 `SLACK_WEBHOOK_URL`에 넣고 `./gradlew bootRun` (가짜 PG)
- 상품 2115(10,000원, 재고 5) → 주문 14802(수량 2, 20,000원) → 카드 승인

## 3. 결과

- 자동 테스트: 새 테스트 27개 통과. 결제 완료 경로를 쓰는 기존 테스트 11개 클래스 157개도 통과 (2026-12-15)
- 수동 확인: 슬랙 채널에 `[결제 완료] 주문 14802, 결제 14801, 금액 20,000원` 도착

```
payment_outbox
id order_id event_type        payload                                                                                   created_at                 published_at               attempt_count next_attempt_at            failed_at
1  14802    PAYMENT_COMPLETED {"orderId":14802,"paymentId":14801,"paymentKey":"pk-slack-test-112314","amount":20000}  2026-12-16 02:17:07.592696 2026-12-16 02:17:09.979580 0             2026-12-16 02:17:07.592421 NULL

orders 14802: PAID / payment: APPROVED
```

- 결제 커밋부터 슬랙 발송 기록까지 약 2.4초 (워커 주기 5초 안)
- 처음 승인 요청은 주문 id를 `1`로 보내 409 `PAYMENT_006`을 받았다. 로컬 DB의 1번 주문이 11월 k6 측정 때 이미 결제된 주문(우리 주문 `PAID`)이었기 때문이고, 이번 변경과는 관계없다.

## 4. 알게 된 것

- `AFTER_COMMIT`은 "커밋되면 할 일"을 메모리에 들고 있고, Outbox는 그 일을 커밋 안에 DB 행으로 넣는다. 그래서 커밋과 발송 사이에 서버가 죽어도 행이 남는다(R1).
- 결제 트랜잭션은 Outbox에 적는 데까지만 하고 슬랙을 부르지 않는다. 슬랙이 느리거나 죽어도 결제 응답과 `orders` 행 락에 영향이 없다.
- 슬랙 웹훅에는 멱등키가 없어 "한 번만"은 받는 쪽이 아니라 보내는 쪽(행이 주문당 하나, 보낸 행은 다시 안 보냄)으로만 보장한다. 보낸 직후 기록 전에 죽을 때의 한 번 중복은 남는다(R5). 받는 쪽 멱등은 6-2(배송)에서 다시 본다.
- 수동 확인에서 실패 경로(잘못된 URL → 백오프)는 실제 슬랙으로 해 보지 않았다. 자동 테스트(R3, `SlackPaymentNotifierTest` 404)로만 확인했다.
