# Phase 05. 결제 확장과 장애 격리

**목표:** phase-04까지 만든 결제 흐름(시도 기록 → PG → 결과 반영 → 대사)을 유지한 채로, 쓰지 않기로 한 구현을 걷어내고 결제를 넓힌다(다중 상품, 가상계좌). 그다음 토스 장애가 우리 서버로 번지지 않게 막고(서킷 브레이커), 커밋 뒤에 할 일이 서버가 죽어도 사라지지 않게 한다(Outbox).

**범위**
- 상품 도메인은 이 phase에서 다루지 않는다. 상품 수정, 재고 테이블 분리, 상품 정보 낙관적 락은 하지 않는다. 다중 상품 때문에 재고 차감·복구 호출부가 바뀌는 것만 예외다.
- 상태 enum이나 간선을 추가할 때는 ARCHITECTURE 8번에 따라 `intent.md` 전이표를 먼저 고치고 확인받는다.
- 실제 토스 호출 확인은 phase-04와 같이 작업 끝의 수동 E2E로 모은다. 자동 테스트는 실제 PG를 호출하지 않는다.

---

- [ ] **5-1. 쓰지 않는 구현 정리**
  - 제거 대상
    - `Product`의 `@Version`과 `product.version` 컬럼 (새 Flyway 마이그레이션으로 삭제)
    - 낙관적 락 비교 구현: `OptimisticLockStockDecreaseService`, `OptimisticLockStockDecreaseFacade`, `OptimisticLockStockDecreaseFacadeTest`, 이것만 쓰는 `ErrorCode`(`STOCK_CONFLICT_RETRY_EXCEEDED`)
    - 결제 원자적 쿼리 구현: `AtomicUpdatePaymentStateService`, 이것만 쓰는 `OrderRepository.transitionStatus`와 전용 테스트(`AtomicUpdatePaymentApprovalTest`, `AtomicUpdatePaymentAttemptRecordTest`, `AtomicUpdatePaymentFlowTest`), `PaymentCompletedEventTest`의 해당 부분
  - 함께 고칠 것
    - `PessimisticLockStockPrecheckTest`의 준비용 SQL에서 `version = version + 1` 제거
    - `PessimisticLockPaymentStateService`의 `@Primary`는 구현체가 하나가 되면 필요 없는지 확인
  - 남길 것
    - phase-02 비교 구현 중 낙관적 락을 뺀 나머지(락 없음, Atomic Update, 비관적, Named Lock, Redis). `ProductRepository.decreaseStockIfAvailable`은 phase-02 `AtomicUpdateStockDecreaseService`가 쓰므로 남긴다.
    - `docs/lock-comparison.md`의 낙관적 락 측정 기록. 지우지 않고 "구현은 phase-05에서 제거"라고 한 줄 남긴다.
  - `intent.md` 6절 전략 목록과 8절 "결제 재고 차감에 쓸 락 전략" 빈칸을 갱신한다. (이유 칸은 사용자 작성)
  - **완료 조건:** 컴파일 통과, 결제·주문 패키지 테스트와 남은 phase-02 락 전략 테스트가 모두 통과한다. `version` 컬럼 없이 `ddl-auto: validate`로 앱이 뜬다.
  - **학습 포인트:** 쓰지 않는 구현을 남겨 두면 어떤 비용이 드나? 6''(Redisson leaseTime 초과) 실험에서 재고가 어긋나지 않았던 것은 `@Version` 덕분이었다. 지운 뒤 그 실험은 어떻게 나올까?

- [ ] **5-2. 다중 상품 주문·결제**
  - **시작 전에 정할 것**
    - 범위 변경: `intent.md` 2절("주문 하나에는 상품 하나만")과 7절("여러 상품을 한 주문에 담기")을 바꾼다. 결정 기록에 남긴다.
    - 주문 모델: 주문 항목(`order_item`, Order 1:N) 신설, 기존 `orders.product_id`·`quantity` 이관 방법
    - 부분 취소: 7절에서 제외한 그대로 둘지(주문 전체 취소만), 이번에 열지
    - 일부 상품만 재고 부족일 때: 주문 전체를 `FAILED`로 닫을지 (현재 "결제 시작 거절" 간선과 같은 처리)
  - 재고 차감은 비관적 락 + **상품 id 오름차순으로 잠금**(`docs/lock-comparison.md` 5절). 복구(실패·취소·대사)도 같은 순서로 한다.
  - 결제 금액 = 항목별 가격 × 수량의 합. 서버 계산 금액과 요청 금액·PG 승인 금액 비교는 지금 규칙 그대로 둔다.
  - 락 전 재고 조회(품절 폭주 대응)를 여러 상품에 맞게 바꾼다.
  - **완료 조건:** 상품 2개 이상 주문의 승인·실패·취소·대사에서 재고가 항목마다 맞게 차감·복구된다. 같은 상품 조합을 서로 다른 순서로 담은 주문이 동시에 몰려도 데드락 없이 재고가 음수가 되지 않는다(동시성 테스트).
  - **학습 포인트:** 여러 행을 잠글 때 데드락은 왜 생기고, 잠금 순서를 고정하면 왜 사라지나? 순서를 고정하지 않으면 MySQL은 어떻게 반응하나(데드락 감지 후 한쪽 롤백)?

- [ ] **5-3. 가상계좌 결제**
  - **시작 전에 정할 것**
    - 새 상태: 입금 대기(예: 주문 `WAITING_FOR_DEPOSIT`)와 그 전이(입금 완료, 입금 기한 만료, 입금 전 취소). `intent.md` 전이표부터 고친다.
    - 재고: 입금 대기 동안 재고를 쥐고 있을지(선차감 유지), 입금 기한을 얼마로 둘지
    - 입금 대기 주문의 만료를 기존 만료(`PENDING → EXPIRED`)와 어떻게 나눌지
  - 토스 가상계좌 발급 응답과 입금 완료 웹훅을 공식 문서로 확인한다. 기억에 의존하지 않는다.
  - 웹훅 수신 API: 웹훅 진위 확인, 같은 웹훅 재전송 멱등 처리, 웹훅 유실 대비(대사 조회로 확정)
  - 대사 구현 세부 ④(`WAITING_FOR_DEPOSIT`이 오면 `log.error`만)를 새 흐름에 맞게 바꾼다.
  - **완료 조건:** 가짜 PG로 발급 → 입금 웹훅 → `PAID`, 입금 기한 만료, 웹훅 재전송, 웹훅 유실 후 대사 확정이 테스트로 확인된다. 실제 토스 확인은 수동 E2E로 기록한다.
  - **학습 포인트:** 카드는 우리가 승인을 부르고 응답을 기다리지만, 가상계좌는 결과가 웹훅으로 나중에 온다. "결과 모름"과 "입금 대기"는 무엇이 다른가?

- [ ] **5-4. 승인 쪽 서킷 브레이커**
  - **시작 전에 정할 것**
    - 구현: Resilience4j를 쓸지 직접 만들지
    - 실패로 셀 것: 결과 모름(타임아웃·5xx)과 연결 실패만 셀지. 거절(4xx)은 토스가 정상 동작한 것이라 세지 않는 쪽이 기본
    - 열림 상태에서 고객 응답: 에러 코드와 메시지, 주문·Payment에 기록을 남길지 (PG를 부르기 전 거절이므로 "PG 호출 전 거절" 결정과 맞출지)
    - 열기·반열기 기준값 (운영 근거 없는 초기값, 설정으로 뺀다)
  - 적용 대상은 승인만 시작한다. 취소·대사 조회에 넣을지는 따로 본다. (대사는 이미 "3번 연속 실패 시 회차 중단"이 있다)
  - 재시도(`PgRetry`)와의 순서: 재시도 2번이 서킷 실패 1번인지 2번인지 정한다.
  - **완료 조건:** 가짜 PG가 계속 결과 모름을 주면 서킷이 열려 새 승인 요청이 토스를 부르지 않고 바로 거절된다. 반열기에서 성공하면 닫힌다. 열려 있는 동안 `PAYMENT_UNKNOWN`이 늘지 않는 것을 확인한다.
  - **학습 포인트:** 서킷 브레이커가 없으면 토스 장애 동안 무엇이 쌓이나(결과 모름 건, 묶인 재고, 고객 대기 10초)? 거절을 실패로 세면 무슨 일이 생기나?

- [ ] **5-5. Kafka / Transactional Outbox**
  - **시작 전에 정할 것**
    - phase-04 회고 질문의 답: 결제 완료 이벤트와 보상 취소 재시도 중 무엇을 먼저 Outbox로 옮기나
    - Kafka를 실제로 띄울지, Outbox + 폴링 워커만 먼저 만들지 (`docker-compose.yml`, Testcontainers Kafka)
    - 메시지 키와 순서 보장 단위(주문 id), 컨슈머 멱등 처리 방법
  - 지금 `PaymentCompletedEvent`는 `AFTER_COMMIT` 리스너(`PaymentCompletedEventListener`)로 처리한다. 커밋 직후 서버가 죽으면 이벤트가 사라진다. 이것을 같은 트랜잭션의 Outbox INSERT로 바꾸는 것부터 시작한다. (ARCHITECTURE 5-3)
  - 전달은 최소 한 번(at-least-once)이다. 컨슈머가 같은 메시지를 두 번 받아도 결과가 같아야 한다.
  - **완료 조건:** 결제 완료 커밋과 Outbox 기록이 한 트랜잭션에 묶이고, 워커가 죽었다 살아나도 이벤트가 유실되지 않고 중복 전달돼도 한 번만 처리된다(테스트로 확인).
  - **학습 포인트:** `AFTER_COMMIT` 이벤트와 Outbox는 무엇이 다른가? 대사가 이미 있는데 Outbox가 따로 필요한 이유는 무엇인가?

---

**Phase 완료 후 스스로 답해볼 것**
- 다중 상품에서 잠금 순서를 고정하지 않았다면 어떤 테스트가 어떻게 깨졌을까?
- 가상계좌 웹훅과 대사 조회가 같은 주문을 동시에 바꾸려 하면, 지금의 "락 후 상태 재확인" 규칙으로 충분한가?
- 서킷 브레이커와 대사의 "연속 실패 시 회차 중단"은 같은 문제를 푸는가?
- Outbox를 넣은 뒤 대사가 하던 일 중 줄어드는 것이 있나?
