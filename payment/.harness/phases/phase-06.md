# Phase 06. 결제 완료 후처리와 Transactional Outbox

**목표:** 결제 완료 뒤에 실제로 동작하는 기능(슬랙 알림)을 붙이고, 그 기능이 서버가 죽어도 빠지지 않게 한다. 지금 `PaymentCompletedEvent`는 프로세스 메모리에만 있어서 커밋 직후 서버가 죽으면 사라진다. 이것을 결제 완료와 같은 트랜잭션에 기록하는 Outbox로 바꾼다. Kafka는 받는 쪽이 둘 이상이 될 때 의미가 생기므로, 언제 넣을지는 이 phase 안에서 정한다. (2026-12-15: 두 번째 받는 쪽으로 배송을 붙이기로 했다. 6-2)

**배경 (2026-12-15)**
- phase-05 5-6으로 계획했지만, 결제 완료 뒤에 동작하는 기능이 없어(받는 쪽은 `LogPaymentNotifier`의 로그 한 줄뿐) Outbox가 지킬 대상이 없었다. 받을 기능을 먼저 정하고 함께 진행하기로 해서 phase-06으로 옮겼다.
- 보상 취소 재시도는 이미 DB 상태(Payment `UNKNOWN` + `PAYMENT_CANCEL_FAILED`)와 대사로 유실되지 않는다. 상태 자체가 Outbox 역할을 하므로 이 phase의 대상이 아니다.

**범위**
- 결제 완료 알림을 범위에 넣는다. `intent.md` 6절("하지 않는 것")과 부딪히므로 6-1을 시작할 때 6절에 예외를 반영한다.
- 상태 enum이나 간선을 추가할 때는 ARCHITECTURE 8번에 따라 `state-transitions.md` 전이표를 먼저 고치고 확인받는다.
- 슬랙 웹훅 URL은 시크릿이다. 사용자가 `application-secret.yml` 또는 환경변수에 넣고, Claude는 설정 키 이름만 정한다.

---

- [x] **6-1. 결제 완료 Outbox + 슬랙 알림**
  - **시작 전에 정할 것**
    - 슬랙 알림을 무엇으로 볼지: 고객 결제 완료 알림(문자·알림톡)의 대역(추천, 유실되면 고객 문의가 생긴다) / 운영 채널 알림
      - **결정 (2026-12-15):** 고객 결제 완료 알림의 대역
    - Kafka를 이 작업에서 띄울지, Outbox + 폴링 워커가 슬랙을 직접 부르는 것부터 할지 (`docker-compose.yml`, Testcontainers Kafka)
      - **결정 (2026-12-15):** 6-1은 Kafka 없이 결제 완료 → Outbox → 워커가 슬랙 직접 호출. Kafka는 6-2(결제 완료 → Outbox → Kafka → 슬랙·배송 소비자 그룹)
    - 메시지 키와 순서 보장 단위(주문 id), 받는 쪽 멱등 처리 방법
      - **결정 (2026-12-15):** 메시지 키는 주문 id. Outbox에 `UNIQUE(order_id, event_type)`
    - 슬랙 웹훅은 멱등키가 없다. 보낸 직후 "보냄" 표시 전에 죽으면 같은 알림이 두 번 찍힌다. 중복을 허용할지, 어디서 줄일지
      - **결정 (2026-12-15):** 그 경우의 한 번 중복만 허용. 서버 한 대·워커 하나라 `SKIP LOCKED`·임대 없음
    - 슬랙 호출 실패(타임아웃, 5xx, 429) 재시도 횟수와 간격, 끝내 실패한 행의 처리
      - **결정 (2026-12-15):** 종류 구분 없이 1분부터 두 배씩 최대 30분 간격, 10회 실패하면 `failed_at` 찍고 멈춤(사람이 SQL로 되돌림)
    - (추가) Outbox 칼럼과 승인 직후 취소된 주문의 알림
      - **결정 (2026-12-15):** `id`, `order_id`, `event_type`, `payload`, `created_at`, `published_at`, `attempt_count`, `next_attempt_at`, `failed_at`. 상태 enum 없음. 승인 직후 취소돼도 결제 완료 알림은 보낸다
    - (추가) 구현 세부
      - **결정 (2026-12-15):** 웹훅 URL이 없으면 `LogPaymentNotifier`로 대신 보냄 / 워커 5초·100건, 스케줄러 스레드 3 / 슬랙 타임아웃 연결 2초·읽기 5초 / 인덱스 `(published_at, failed_at, next_attempt_at)` (논의 문서 L절)
    - 논의 경위: `docs/payment-outbox-discussion.md`, 결정 기록: `decisions.md`
  - 이벤트를 발행하는 곳은 우리 주문을 `PAID`로 바꾸는 세 경로다: 카드 승인(`PessimisticLockPaymentStateService.complete`), 승인 대사(`PaymentReconciliationStateService.confirmPaid`), 입금 확정(`PaymentReconciliationStateService.confirmDeposit`).
  - Outbox 행은 결제 완료와 **같은 트랜잭션**에서 INSERT한다. 사건 JSON(`payload`)과 전달 여부(`published_at`)를 담는다.
  - 전달은 최소 한 번(at-least-once)이다. 받는 쪽이 같은 메시지를 두 번 받아도 결과가 같아야 한다.
  - **완료 조건:** 결제 완료 커밋과 Outbox 기록이 한 트랜잭션에 묶이고, 워커가 죽었다 살아나도 이벤트가 유실되지 않고 중복 전달돼도 한 번만 처리된다(테스트로 확인). 실제 슬랙 발송은 수동 확인으로 기록한다.
    - (2026-12-15, "슬랙 중복 허용 범위" 결정과 맞추기) 슬랙은 받는 쪽에서 중복을 거를 수 없으므로 "한 번만 처리"는 **Outbox 행이 주문당 하나(`UNIQUE`)이고, 보낸 행은 다시 보내지 않는 것**으로 확인한다. 보낸 직후 기록 전에 죽었을 때의 한 번 중복은 허용한다. 받는 쪽 멱등은 6-2(배송)에서 다시 본다
  - **학습 포인트:** `AFTER_COMMIT` 이벤트와 Outbox는 무엇이 다른가? 대사가 이미 있는데 Outbox가 따로 필요한 이유는 무엇인가? Payment 상태를 워커가 직접 읽는 방식(`notified_at` 칼럼)과 Outbox 테이블은 언제 갈리나(예: 승인 직후 취소)?

- [x] **6-2. Kafka 도입 (받는 쪽이 둘 이상일 때)**
  - **시작 전에 정할 것**
    - 두 번째 받는 쪽(예: 가벼운 배송 기능)을 붙일지. 붙이면 `intent.md` 6절에 반영한다
      - **결정 (2026-12-15):** 배송을 붙인다. 받는 쪽이 슬랙 하나뿐이면 Kafka를 쓸 이유가 없다. 배송 기능의 범위는 6-2 시작 때 정한다
    - 토픽은 사건 단위(`payment-completed`), 받는 쪽은 소비자 그룹으로 나눈다. Outbox는 사건마다 한 행
    - (추가) 배송 기능 범위
      - **결정 (2026-12-16):** 같은 앱 `delivery` 패키지. 결제 완료 메시지로 `delivery` 행(`order_id` UNIQUE, `status`, `created_at`) 생성. 상태는 `READY` 하나(전이표 생성만, 간선 없음). 승인 직후 취소돼도 `READY`. `CANCELED`·출고는 결제 취소 이벤트를 붙일 때
    - (추가) 배송이 같은 메시지를 두 번 받을 때
      - **결정 (2026-12-16):** 같은 트랜잭션에서 `order_id`로 먼저 조회해 있으면 건너뜀(앞단). `UNIQUE(order_id)`는 최후의 보루, 걸리면 `log.error` 후 offset 넘김
    - (추가) Outbox 워커의 역할
      - **결정 (2026-12-16):** 슬랙 대신 Kafka로 보냄. `published_at` = Kafka ack. 재시도·멈춤은 6-1 그대로
    - (추가) 슬랙 소비자 실패 처리
      - **결정 (2026-12-16):** 4xx는 바로 DLT(`payment-completed.DLT`). 타임아웃·5xx·429·연결 실패는 그 메시지에서 멈춰 1분부터 두 배씩 최대 30분 간격 재시도(DLT 안 보냄), 10회째부터 `log.error`
    - (추가) Kafka 구성
      - **결정 (2026-12-16):** 브로커 하나(KRaft), 파티션 1, `acks=all`, 그룹 `slack-notifier`·`delivery`, `spring-kafka`, Testcontainers Kafka. 보관 7일 초과는 알려진 한계
    - 논의 경위: `docs/payment-kafka-discussion.md`, 결정 기록: `decisions.md`
  - **완료 조건 (2026-12-16 확정):** 결제 완료 한 건이 Kafka를 거쳐 슬랙·배송 두 그룹에 각각 전달되고, 같은 메시지를 두 번 받아도 배송 행은 하나다. 한 그룹이 막혀도 다른 그룹은 진행한다(테스트로 확인)
  - **학습 포인트:** Kafka 없이 워커가 받는 쪽마다 직접 보내면 무엇을 따로 기억해야 하나? 소비자 그룹의 offset이 그 일을 어떻게 대신하나?

---

**Phase 완료 후 스스로 답해볼 것**
- Outbox를 넣은 뒤 대사가 하던 일 중 줄어드는 것이 있나?
  - **답 (2026-12-24, phase-07 7-7):** 줄어드는 건 없어 대사는 PAID 확정하는 일이고 outbox는 알림 전달이니까
- 보상 취소 재시도는 왜 Outbox 없이도 유실되지 않았나?
  - **답 (2026-12-24, phase-07 7-7):** 보상 취소 실패는 DB 상태로 남아서 대사가 다시 집기때문에 재처리가 가능했꼬 outbox가 지금 보상 취소 처럼 db에 상태를 남겨주는거잖아?
