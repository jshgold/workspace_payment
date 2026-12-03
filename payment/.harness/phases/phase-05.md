# Phase 05. 결제 확장과 장애 격리

**목표:** phase-04까지 만든 결제 흐름(시도 기록 → PG → 결과 반영 → 대사)을 유지한 채로, 쓰지 않기로 한 구현을 걷어내고 빠진 테스트를 채우고 결제를 넓힌다(다중 상품, 가상계좌). 그다음 토스 장애가 우리 서버로 번지지 않게 막고(서킷 브레이커), 커밋 뒤에 할 일이 서버가 죽어도 사라지지 않게 한다(Outbox).

**범위**
- 상품 도메인은 이 phase에서 다루지 않는다. 상품 수정, 재고 테이블 분리, 상품 정보 낙관적 락은 하지 않는다. 다중 상품 때문에 재고 차감·복구 호출부가 바뀌는 것만 예외다.
- 상태 enum이나 간선을 추가할 때는 ARCHITECTURE 8번에 따라 `intent.md` 전이표를 먼저 고치고 확인받는다.
- 실제 토스 호출 확인은 phase-04와 같이 작업 끝의 수동 E2E로 모은다. 자동 테스트는 실제 PG를 호출하지 않는다.

---

- [x] **5-1. 쓰지 않는 구현 정리**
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
  - `intent.md` 7절 "결제 재고 차감에 쓸 락 전략" 빈칸을 갱신한다. (이유 칸은 사용자 작성)
  - **완료 조건:** 컴파일 통과, 결제·주문 패키지 테스트와 남은 phase-02 락 전략 테스트가 모두 통과한다. `version` 컬럼 없이 `ddl-auto: validate`로 앱이 뜬다.
  - **학습 포인트:** 쓰지 않는 구현을 남겨 두면 어떤 비용이 드나? 6''(Redisson leaseTime 초과) 실험에서 재고가 어긋나지 않았던 것은 `@Version` 덕분이었을까? (지운 뒤 10회 반복해도 같았다. 차감 트랜잭션이 lease 간격으로 하나씩 실행돼 겹치지 않았기 때문이다. `docs/lock-comparison.md` 참고) 분산 락이 풀렸을 때 정합성은 무엇으로 지키나?

- [x] **5-2. 리뷰 보고서 미반영 테스트 보강**
  - **목적:** 5-3(다중 상품)에서 주문 모델이 바뀌기 전에, 지금 동작을 지키는 테스트를 채워 회귀를 잡을 안전망을 만든다.
  - **1단계. 분류:** `docs/code-review/`의 보고서(23개)에서 "테스트 없음"·"부분"·"assertion이 약함"으로 남은 지적을 모아, 현재 테스트 코드와 `intent.md` 7절 기준으로 하나씩 분류한다.
    - 이미 있음 (다른 테스트가 확인함. 어느 테스트인지 적는다)
    - 결정이 바뀌어 폐기 (예: 취소 대사 `NOT_FOUND_PAYMENT` "보류" 검증 → 지금은 `CANCEL_REVIEW`)
    - 5-1로 사라짐 (결제 원자적 구현, 낙관적 락 구현 대상)
    - 필요함
  - 분류 결과 표를 `docs/code-review/` 안 별도 문서로 남기고, 무엇을 쓸지 사용자에게 확인받는다.
  - **2단계. 보강:** 확인받은 것만 테스트로 쓴다. 테스트 추가와 assertion 강화만 하고 구현은 바꾸지 않는다. 테스트가 실제 결함을 드러내면 고치지 않고 먼저 보고한다.
  - **완료 조건:** 분류 표의 "필요함" 항목이 모두 테스트로 채워지거나 사용자가 제외를 확인했고, 결제·주문 패키지와 남은 phase-02 락 전략 테스트가 통과한다.
  - **학습 포인트:** 리팩터링 전에 테스트를 먼저 채우는 이유는 무엇인가? 리뷰 지적이 시간이 지나 낡는 것(결정 변경, 코드 제거)은 어떻게 걸러내나?

- [x] **5-3. 다중 상품 주문·결제**
  - **시작 전에 정할 것** → **모두 정함 (2026-11-30).** 내용은 `intent.md` 2·4·5·6·7절, 논의 과정은 `docs/multi-item-order-discussion.md`
    - [x] 범위 변경: 여러 상품 허용 (최대 20개, 같은 상품 중복 불가). `intent.md` 2·6절 갱신 완료
    - [x] 주문 모델: `order_item(id, order_id, product_id, quantity, unit_price, cancel_status)` 신설. Flyway로 기존 데이터 이관 후 `orders.product_id`·`quantity` 삭제
    - [x] 부분 취소: 5-3에서는 구현하지 않음(이후 반드시 구현). 대신 항목 `cancel_status`(`NOT_CANCELED`/`CANCELED`)는 지금 만든다
    - [x] 일부 상품만 재고 부족: 결제 시작에서는 주문 전체 `FAILED`. **주문 생성에서는 거절 + 주문할 수 없는 상품 전체 목록 응답**(사용자 추가)
  - 재고 차감은 비관적 락 + **상품 id 오름차순으로 잠금**(`docs/lock-comparison.md` 5절). 복구(실패·취소·대사)도 같은 순서로 한다.
  - 결제 금액 = 항목별 `unit_price` × 수량의 합. 서버 계산 금액과 요청 금액·PG 승인 금액 비교는 지금 규칙 그대로 둔다.
  - 락 전 재고 조회(품절 폭주 대응)를 여러 상품에 맞게 바꾼다.
  - **주문 생성 품절 목록 응답** (사용자 결정으로 5-3에 포함): `ErrorResponse`에 `stockShortages`(비면 응답에서 생략) 추가. 항목: `productId`, `requestedQuantity`, `availableStock`, `reason`(`OUT_OF_STOCK`/`NOT_ON_SALE`). 없는 상품 id는 404 `PRODUCT_NOT_FOUND`
  - **데드락 재현 테스트** (학습용, 사용자 결정으로 포함): 두 트랜잭션이 상품 A→B / B→A 순서로 잠가 MySQL이 데드락을 감지하고 한쪽을 롤백(에러 1213)하는 것을 확인한다. 본 구현 코드는 쓰지 않는다
  - **개발 순서**
    1. [x] 문서: `intent.md` 2·3·4·5·6·7절, 이 파일
    2. [x] Flyway `V14`: `order_item` 생성(FK, `uk_order_item_order_product`, `quantity > 0`, `unit_price > 0`, `cancel_status` CHECK) → 이관(단가 = `total_price / quantity`, 주문이 `CANCELED`면 항목 `CANCELED`, 아니면 `NOT_CANCELED`) → `orders.product_id`·`quantity`와 FK·인덱스·CHECK 삭제
    3. [x] 도메인: `OrderItem`, `OrderItemCancelStatus`. `Order.create`는 모든 항목을 검사해 부족한 상품을 모은 뒤 한 번에 거절. 주문 `→ CANCELED` 전이(`markCanceled`, `confirmCanceledByReconciliation`)가 전 항목 `cancel_status`도 바꿈
    4. [x] 주문 생성 API: `CreateOrderRequest.items`(`@NotEmpty`, `@Size(max = 20)`, 항목 `@Valid`), 상품은 `findAllById` 한 번(반복문 안 쿼리 금지), `OrderResponse`에 항목 목록, 예외 핸들러에 품절 목록 매핑
    5. [x] 결제 시작 재고 차감: 락 전 조회는 `IN` 스냅샷 한 번, 락은 `WHERE id IN (...) ORDER BY id FOR UPDATE`, 전부 검사 후 전부 차감
    6. [x] 재고 복구 4곳(승인 실패 `PessimisticLockPaymentStateService.fail`, 취소 완료 `PaymentCancelStateService`, 승인 대사·취소 대사 `PaymentReconciliationStateService`)이 같은 "id 오름차순 잠금 후 복구" 메서드를 씀
    7. [x] 기존 테스트: 단일 상품 주문을 만드는 테스트(약 9개 파일)를 새 요청 형식으로 바꿈. 동작은 같아야 함(회귀 확인)
    8. [x] 새 테스트: 2개 이상 상품의 승인·실패·취소·승인 대사·취소 대사 재고 / A 충분·B 부족 → 전체 `FAILED`, A 재고 그대로 / 생성 시 품절 상품 2개가 목록에 함께 담김 / 취소 완료 후 전 항목 `CANCELED` / [A,B]·[B,A] 동시 주문에 데드락 없음·재고 음수 없음 / 데드락 재현
    9. [x] 검증: 컴파일, 결제·주문 패키지 테스트, 남은 phase-02 락 전략 테스트, `ddl-auto: validate`로 앱 기동
  - **완료 조건:** 상품 2개 이상 주문의 승인·실패·취소·대사에서 재고가 항목마다 맞게 차감·복구된다. 같은 상품 조합을 서로 다른 순서로 담은 주문이 동시에 몰려도 데드락 없이 재고가 음수가 되지 않는다(동시성 테스트). 주문 생성 시 주문할 수 없는 상품이 모두 응답에 담긴다.
  - **학습 포인트:** 여러 행을 잠글 때 데드락은 왜 생기고, 잠금 순서를 고정하면 왜 사라지나? 순서를 고정하지 않으면 MySQL은 어떻게 반응하나(데드락 감지 후 한쪽 롤백)?

- [x] **5-3+. 성능 측정** (사용자 결정으로 추가, 2026-11-30)
  - **왜 지금:** 5-4~5-6은 카드 승인 경로를 거의 바꾸지 않는다. 다만 5-6(Outbox)은 승인 완료 트랜잭션에 INSERT를 하나 더하므로, 이번 결과를 "Outbox 전 기준선"으로 남긴다.
  - **시작 전에 정할 것**
    - [x] 측정 목적: **세 가지 모두** (사용자 결정, 2026-11-30) — ① 처리량 한계(TPS·p95) ② 상품 1개 vs 여러 개 주문(잠그는 행 수에 따른 비용) ③ 겹치는 상품 조합([A,B]·[B,A])이 몰릴 때의 대기
    - [x] 시나리오 목록: 조건까지 적는다 (예: "H200-공유 — 상품 1 × 재고 200, 요청 200 동시") → `docs/performance-test-scenarios.md` (11-30 확정)
    - [x] 기준선: (A로 현재 코드에서 다시 잼) 마지막 측정(`docs/troubleshooting/payment-precheck-stock.md` 8-2·8-3, P)은 5-1·5-3 이전 코드다. 비교는 **현재 코드에서 상품 1개 주문을 다시 재서** 기준선으로 쓴다 (변수 하나만 바꾼다)
  - 시나리오 문서: `docs/performance-test-scenarios.md`
  - k6 스크립트는 기존 것을 재활용하지 않고 `k6/perf/`에 새로 짠다 (사용자 결정, 2026-11-30). 비즈니스 코드는 바꾸지 않는다 (계측용 로그·옵션만 허용)
  - 실행 방법은 `docs/troubleshooting/measurement-guide.md` 4절을 따른다. 측정 전에 확인할 것·방법·예상을 먼저 설명한다.
  - 결과는 `docs/evidence/`에 새 문서로 남긴다. ("무슨 문제 → 그래서 만든 테스트 → 결과 → 알게 된 것")
  - **진행 상태 (2026-11-30)**
    - [x] 시나리오 문서 확정 (목적 3개, p95 1초, 단계 50~500건/초 × 1분, 워밍업 1 + 본 측정 3). 시나리오 묶음 A 기준선 / B 항목 수 / C 담는 순서 / D 처리량 한계
    - [x] 스크립트 작성: `k6/perf/` (`burst.js`, `throughput.js`, `run-burst.sh`, `run-throughput.sh`, `summarize.py`)
    - [x] 측정용 DB `payment_perf` (사용자 생성, V1~V14)
    - [x] 동작 확인만 함 (S1, M5-1, X2-mixed, T1-dist SMOKE → 모두 정합성 통과, 숫자는 쓰지 않음. `build/perf/smoke-*`)
    - [x] 본 측정 A~C: `zsh k6/perf/run-burst.sh build/perf/burst` → `python3 -I k6/perf/summarize.py build/perf/burst build/perf/server.log` (2026-11-30 23:50~23:51, 코드 `b353dca`(src는 `87c3aa5`와 같음). 44회 모두 정합성 통과, 데드락 0. X2-same w·1회차만 약 800ms로 튐 → X2만 재측정(12-01 00:03, `build/perf/burst-x2`): 이번엔 X2-mixed 3회차가 982ms로 튐. 순서와 무관하게 가끔 튀는 것으로 보임, 원인 미확인)
    - [x] 추가 측정 (사용자 요청, 12-01): 요청 1,000건 × 항목 1/20 × 분산/공유 → `build/perf/burst-1000`, 문서 3-4절. M20-1000-공유 p95 4.9초로 기준 1초 초과
    - [x] 가상 스레드 실험 (12-01 00:33~00:35): 서버 옵션 `--spring.threads.virtual.enabled=true` 하나만 더해 1,000건 4개를 `build/perf/burst-1000-vt`로 측정. 16회 정합성 통과, 데드락 0. S1000-분산만 빨라짐(평균 1,062 → 846ms), 나머지는 평균이 늘었음(M20-1000-공유 2,990 → 5,009ms, 최대는 5.3 → 5.4초로 비슷). 예상 중 "공유는 그대로"가 틀림. 서버는 원래 옵션으로 되돌림. 결과는 `payment-performance-burst.md` 3-5절·4절
    - [x] 본 측정 D (12-01 00:49~02:50, 코드 `b0f8abc`(src는 `87c3aa5`와 같음), `build/perf/throughput`, 서버 로그 `build/perf/server-throughput.log`): 16회 정합성 통과, 데드락 0, 실패 응답 0. 회차별 한계(건/초) T1-분산 300/100/200, T1-공유 100/100/200, T5-분산 200/200/200, T5-공유 100/100/100. **이상:** T1-분산 워밍업은 500건/초까지 p95 약 319ms로 통과했는데 본 측정 3회는 200건/초부터 느려짐(같은 부하에서 주문 생성 p95 2.6 → 약 400ms). 원인 미확인
    - [x] 결과 문서 `docs/evidence/` — A~C는 `docs/evidence/payment-performance-burst.md` 작성 (2026-12-01). D는 `docs/evidence/payment-performance-throughput.md` 작성 (2026-12-01). 첫 회차만 빠른 이상(열 스로틀링 추정 등)의 원인을 가리기 전이라 한계값은 확정하지 않음 → **확정 (12-02):** 3307 재측정 본 측정 3회 중앙값으로 T1-분산 600, T1-공유 600, T5-분산 500, T5-공유 400건/초(T5-공유 범위 300~600). `payment-performance-throughput-3307.md` 맨 위 결론. 3306 첫 측정 문서에는 "대체됨"을 적음
    - [x] 추가 실험 (사용자 요청, 12-01 03:33~03:42): DB만 원격 서버(인터넷 너머, TCP 왕복 중앙값 16ms)로 옮겨 T1-분산 1회 → 약 25건/초에서 멈춤(첫 단계 50 미만). 본 측정이 아니라 인프라 배치 실험으로 분리해 `payment-performance-throughput.md` 부록 A에 기록. DB 직접 조회로 정합성 확인(k6 끝 확인은 진행 중 요청을 버려서 어긋남). 서버 기동 명령에 `PERF_DB_HOST` 추가(`performance-test-scenarios.md` 6절)
    - [x] D 재측정 → **원인 확인으로 끝남 (12-02).** 첫 회차만 빠른 현상은 재현됐고(재확인 1), 원인을 재확인 12까지 추적해 맥 Docker Desktop의 VM 디스크 경로로 좁혔다. "쉬는 시간을 두고 4개 시나리오 다시 재기"는 아래 "D 재측정 (3307)"로 대체. (원래 계획: 사용자 결정, 12-01 새벽: 노트북을 식히고 나눠서 잰다). 먼저 식힌 상태 + 새 서버로 T1-분산 2회를 연달아 재서 첫 회차만 빠른 현상이 다시 나오는지 본다. 다시 나오면 회차 사이에 쉬는 시간을 두고 4개 시나리오를 다시 잰다. 회차마다 `pmset -g therm`, `docker stats`, InnoDB 상태를 남긴다
      - [x] 재확인 1 (12-01 17:06~17:21, `build/perf/throughput-recheck`): 식힘 + 새 서버로 T1-분산 2회 → **재현됨.** r1은 500건/초까지 p95 약 316ms, r2는 300건/초부터 느려져 한계 200. 회차 경계에서 열 경고·InnoDB 쓰기 밀림 흔적 없음. 열 vs JVM은 아직 못 가름. `docs/evidence/payment-performance-throughput-recheck.md`
      - [x] 재확인 2 (12-01 17:44~17:59, `build/perf/throughput-recheck2`): 달구기 h1 → 서버만 재기동 → r3 → **r3도 500건/초까지 p95 약 314ms.** 열이 아니라 서버 프로세스 쪽. D 한계값은 측정 조건(서버 2시간 무재기동) 탓으로 낮게 나옴. 후보: 가짜 PG의 `CopyOnWriteArrayList` 멱등키 목록(확인 안 함). `docs/evidence/payment-performance-throughput-recheck2.md`
      - [x] 재확인 3 (12-01 18:17~18:32, `build/perf/throughput-recheck3`): 가짜 PG 기록 끔(`app.pg.fake.record-calls=false` 옵션 추가) + 같은 서버로 T1-분산 r4 → r5 → **r5 다시 느림(한계 300).** 가짜 PG 기록은 원인 아님. r5의 GC 정지 합 0.35초라 GC로도 설명 안 됨. `docs/evidence/payment-performance-throughput-recheck3.md`
      - [x] 재확인 4 (12-01 18:35~18:51, `build/perf/throughput-recheck4`): 재확인 3 + `payment.timing` 계측 → r7 한계 300으로 재현. **2회차에 COMMIT p95가 약 10배(2 → 13~21ms)로 늘고 커넥션 대기가 뒤따름. SQL 실행 시간은 그대로.** MySQL purge 밀림은 원인 아님(History list length 141). `docs/evidence/payment-performance-throughput-recheck4.md`
      - [x] 재확인 5 (12-01 19:15~19:30, `build/perf/throughput-recheck5`): 재확인 4 + 서버 밖 기록(MySQL `performance_schema` COMMIT 누적, fsync, 프로세스별 CPU) → r9 한계 300으로 재현. **MySQL이 잰 COMMIT 평균도 같은 부하에서 0.76 → 5.31ms로 늘었다(JVM 값과 같음). CPU 부족 아님.** COMMIT은 MySQL 안에서 느려졌고, 서버 재기동으로 풀리므로 커넥션(세션) 쪽이 의심됨(확인 안 함). `docs/evidence/payment-performance-throughput-recheck5.md`
      - [x] 재확인 6 (12-01 19:40~19:55, `build/perf/throughput-recheck6`): 재확인 5 + 커넥션 수명 1분(`hikari.max-lifetime=60000`, 세션 id로 교체 확인) → **r11 한계 300으로 그대로 느림.** MySQL COMMIT 평균 0.69 → 5.90ms. 커넥션은 원인 아님. "서버 재기동으로 풀린다"(재확인 2, 1회 관찰)와 맞지 않음. `docs/evidence/payment-performance-throughput-recheck6.md`
      - [x] 재확인 7 (12-01 20:04~20:19, `build/perf/throughput-recheck7`): 재확인 2를 재확인 5 조건·기록으로 다시(서버 A → h2 → 재기동 → r12) → **r12 한계 400.** 400건/초까지는 빨랐지만 500에서 MySQL COMMIT이 다시 느려짐. 재기동은 절반만 효과. `docs/evidence/payment-performance-throughput-recheck7.md`
      - [x] 재확인 8 (12-01 20:26~20:41, `build/perf/throughput-recheck8`): 재확인 5 + 회차 도중 MySQL 쓰기 상태 10초 기록 → r14 한계 300으로 재현. **쓰기 상태(체크포인트·더티 페이지·버퍼 풀)는 원인 아님.** 대신 1초당 fsync가 1,571 → 750~890에서 멈춤(fsync 한 번이 느려진 것으로 추정). `docs/evidence/payment-performance-throughput-recheck8.md`
      - [x] 재확인 9 (12-01 22:00~22:15, `build/perf/throughput-recheck9`): 재확인 8 + 파일 종류별 fsync·쓰기 누적 횟수·시간 10초 기록(`file_summary_by_event_name`, `fsync-sampler.sh`, 집계 `analyze-fsync.py`) → r16 한계 300으로 재현. **같은 부하(r15 22:04, r16 22:11)에서 fsync 한 번이 redo 224 → 487µs, binlog 299 → 738µs, 데이터 파일 266 → 2,174µs(8배), doublewrite 336 → 3,435µs(10배). 횟수는 그대로.** COMMIT이 느려지는 직접 원인은 디스크 fsync가 느려진 것. r16은 100건/초(22:10)부터 이미 느렸다. 디스크가 왜 2회차에 느려지는지, JVM만 재기동한 r12가 왜 400까지 버텼는지는 모름. `docs/evidence/payment-performance-throughput-recheck9.md`
      - [x] 재확인 10 (12-01 22:50~23:20, `build/perf/throughput-recheck10`): 재확인 9 + r17과 r18 사이 15분 쉼(사용자 결정) → **r18도 500건/초까지 p95 약 313ms.** 같은 부하에서 MySQL COMMIT 0.80 → 0.79ms, 데이터 파일 fsync 291 → 291µs로 r17과 같음. 2회차 느려짐은 바로 앞 회차의 쓰기 여파이고 쉬면 풀린다. 쉬는 동안 MySQL 쓰기는 1분 안에 멈췄으므로 남은 여파는 MySQL 밖일 가능성. r17의 "50건/초 밀림" 판정은 단계 경계 집계가 어긋난 것(p95 정상, 총 승인 수 같음). `docs/evidence/payment-performance-throughput-recheck10.md`
      - [x] 재확인 11 (12-02 00:28~00:53, `build/perf/throughput-recheck11`): 재확인 9 + VM `/proc/diskstats`(vda)·맥 `iostat -Id disk0` 10초 기록 + r20 뒤 10분 기록 → r20 한계 200으로 재현. **같은 부하에서 VM 쓰기 한 번 3.7배, flush 한 번 5배.** MySQL COMMIT과 같은 분(00:40)에 뜀. 느려진 곳은 VM 블록 장치 아래이고, ext4만의 문제가 아님. 부하가 멈추면 맥 쓰기도 바로 멈춤(밀린 쓰기 없음). Docker 가상화인지 SSD 내부인지는 못 가름. `docs/evidence/payment-performance-throughput-recheck11.md`
      - [x] 재확인 12 (12-02 01:42~02:37, `build/perf/throughput-recheck12`, 양쪽 빈 DB `payment_v12`): 3306 r21 → r22 / 쉼 15분 / 3307 r23 → r24 → **r22 한계 300, r24 500 이상. Docker 경로에서만 재현.** 같은 부하에서 2회차/1회차 데이터 fsync Docker 7.1배, 맥 1.0배. 빈 DB에서도 재현돼 데이터 크기는 원인 아님. 단 맥 MySQL fsync는 `F_FULLFSYNC`를 쓰지 않음(소스 확인)이라 Docker 층 자체인지 SSD 끝까지 flush하는 비용인지는 못 가름. `docs/evidence/payment-performance-throughput-recheck12.md`
        - (계획 당시 기록) **Docker 가상화 층 vs 맥 SSD(APFS)**. MySQL을 Docker 밖(맥에 Homebrew로 설치된 MySQL 8.0, **포트 3307**, datadir `/opt/homebrew/var/mysql`)으로 바꿔 재확인 11과 같은 측정을 한다 (Python 단독 쓰기 계획은 사용자가 거절)
        - 바꾸는 것은 DB 위치 하나. 같은 날 대조군을 함께 잰다(사용자 지적: 3307만 재면 Docker 때문인지 그날 SSD 상태 때문인지 못 가름). T1-분산, 서버 옵션·가짜 PG 300ms·`record-calls=false`·스케줄러 끔 그대로
          1. 3306(Docker MySQL)으로 서버 기동 → r21 → r22 쉼 없이 (대조군: r22가 느려지는지) → 서버 끔
          2. 15분 쉼 (테스트 10: 15분이면 여파가 풀림)
          3. 3307(맥 MySQL)로 서버 기동 → r23 → r24 쉼 없이 → 부하 없이 10분 기록 → 서버 끔 (전체 약 65분)
        - 확인 결과 (12-02): 쓰기·내구성 설정은 3306과 같음(8.0.43 vs 8.0.46, flush_log_at_trx_commit 1, sync_binlog 1, log_bin ON, doublewrite ON, 버퍼 풀 128MB, redo 100MB, flush_method fsync, io_capacity 200/2000, max_connections 151, REPEATABLE-READ). 계정 `payment`/`payment`로 접속은 됨(`root`/`root`는 거부). 권한은 사용자가 `payment@%`에 부여 완료(12-02 재확인): `payment_perf.*` 전체, `performance_schema` SELECT, `PROCESS`. 샘플러 쿼리(COMMIT 누적, `Innodb_os_log_fsyncs`, 파일별 I/O, InnoDB 상태) 모두 3307에서 동작 확인. `payment_perf`는 아직 테이블 0개라 서버 첫 기동 때 Flyway가 V1~V14를 만든다(r23 전에 기동·마이그레이션 확인). 3307 샘플러는 `mysql -h127.0.0.1 -P3307 -upayment -ppayment`(Homebrew 클라이언트 `/opt/homebrew/opt/mysql@8.0/bin/mysql`)
        - 실행 전 확인: 3307에 측정용 DB(`payment_perf`, V1~V14)가 있는지와 접속 계정(사용자에게 받는다, `.env` 읽지 않음). 내구성·쓰기 설정(`innodb_flush_log_at_trx_commit`, `sync_binlog`, `log_bin`, `innodb_doublewrite`, `innodb_buffer_pool_size`, redo 크기, `innodb_flush_method`)을 Docker MySQL과 비교해 다르면 측정 전에 보고 (다르면 디스크 위치 말고 변수가 하나 더 생김)
        - 샘플러: 3306 구간은 재확인 11 그대로(`disk-sampler.sh` 포함), 3307 구간은 `docker exec payment-mysql mysql`을 3307 접속으로 바꾼다. 디스크 기록은 맥 `iostat -Id disk0`(두 구간 모두), VM vda는 3306 구간만 의미 있음
        - 판정 (대조군 r22가 느려졌을 때만): r24도 느려짐(MySQL fsync·COMMIT이 몇 배) → SSD(APFS) 원인, Docker 무관 / r24는 빠름 → Docker 가상화 층 원인. r22가 빠르면 그날 재현 안 된 것이라 판정하지 않음. 예상은 SSD
        - 참고: 맥의 `fsync()`는 SSD 캐시까지만 밀어 넣는다(MySQL은 macOS에서 기본으로 `F_FULLFSYNC`를 쓰지 않음, 실행 전 확인). 원인이 밝혀져도 코드·설계로 고칠 것은 없다(내구성 설정 완화·COMMIT 합치기는 결제에 불가). 학습 목적의 원인 확정이다. 끝나면 "회차 사이 쉼" 측정 규칙과 D 재측정 여부를 정한다
      - **결정 (사용자, 2026-12-02):** 원인 조사 종료(종착지: 맥 Docker Desktop의 VM 디스크 경로). 처리량 측정은 3307(맥 MySQL, DB `payment_perf`)에서 하고 D 4개 시나리오를 다시 잰다. 평소 개발·자동 테스트는 3306(Docker) 그대로. 정리 문서 `docs/docker-mac-disk-io.md`
      - 계획·진행은 `docs/troubleshooting/throughput-second-run-slowdown.md` (3절 표, 5절 테스트 표, 6절 남은 일). 측정 전에는 확인할 것·방법·예상을 먼저 설명하고, 끝나면 묻지 말고 결과를 바로 분석해 설명한다
    - [x] **D 재측정 (3307)** (사용자 결정, 12-02): D 4개 시나리오를 맥 MySQL(3307, DB `payment_perf`)에서 다시 잰다. 측정 전에 확인할 것·방법·예상을 먼저 설명한다. 500에서 한계가 안 나오면 600·800 단계를 더할지 함께 정한다
      - 완료 (12-02 03:49~06:27, 코드 `ac3fc57`, `build/perf/throughput-3307`): 단계 50~800(600·800 추가, 사용자 결정), 워밍업 1 + 본 측정 3. 16회 정합성 통과, 데드락 0, 실패 응답 0. 회차별 한계(w/1/2/3) T1-분산 600/600/600/600, T1-공유 600/600/600/500, T5-분산 500/500/500/500, T5-공유 400/400/600/300. T5-분산 재고 1,000 → 2,000(800 단계에서 바닥나지 않게). `docs/evidence/payment-performance-throughput-3307.md`
    - 서버는 반드시 `--spring.profiles.active=local`로 띄운다. 빼면 `.env` 때문에 toss 프로필로 뜬다 (문서 6절 "실행")
    - 측정 서버는 평소 꺼 둔다. 측정을 시작할 때 Claude가 문서 6절 명령으로 띄우고, 끝나면 끈다 (사용자 지시, 2026-12-01)
  - **완료 조건:** 정한 시나리오를 워밍업 1회 + 본 측정 3회씩 재서 기록했고, 모든 실행에서 음수 재고·데드락·예상 밖 에러가 없다.
  - **학습 포인트:** 한 주문이 잠그는 상품 행이 늘면 무엇이 늘어나나(락 보유 시간, 커넥션 점유 시간)? 병목이 커넥션 풀에서 상품 행 락으로 옮겨가는 지점이 있나?

- [ ] **5-4. 가상계좌 결제**
  - **시작 전에 정할 것**
    - 새 상태: 입금 대기(예: 주문 `WAITING_FOR_DEPOSIT`)와 그 전이(입금 완료, 입금 기한 만료, 입금 전 취소). `intent.md` 전이표부터 고친다.
    - 재고: 입금 대기 동안 재고를 쥐고 있을지(선차감 유지), 입금 기한을 얼마로 둘지
    - 입금 대기 주문의 만료를 기존 만료(`PENDING → EXPIRED`)와 어떻게 나눌지
  - **진행 상태 (2026-12-03):** 정할 것을 결정 1~10으로 나눠 `docs/virtual-account-discussion.md`에서 하나씩 정하는 중. 결정 1(새 상태, `payment.method` + `payment_virtual_account` 테이블), 결정 2(선차감 유지, 입금 기한 24시간), 결정 3(입금 기한 만료 → 주문·Payment `FAILED` + `VIRTUAL_ACCOUNT_EXPIRED`), 결정 4(만료는 `due_date` + 10분 뒤 토스 조회로 판정, 기존 대사에 세 번째 회차로 합침, 계좌 반납은 E2E 확인 후), 결정 5(웹훅은 확인 요청만 기록하고 조회·전이는 대사가 함, 입금 확정 대기 5분), 결정 6(웹훅 기록 테이블 없음, 등록 웹훅은 `DEPOSIT_CALLBACK` 하나), 결정 7(입금 오류 역행 간선 없음, 확정 대기 5분을 넘긴 입금 취소는 `PAID` 유지 + `log.error`) 확정, 결정 8(입금 전 취소는 같은 `CANCELING`, 거절 시 Payment 상태로 복귀, 성공 시 `CANCELED`, 입금 확인 중이면 취소 409) 확정, 결정 9(`secret` 없는 주문은 비교 없이 대사 조회로 처리, 서명 헤더 검증은 하지 않음), 결정 10(입금 후 취소는 환불 계좌를 받아 토스에 넘기기만, 저장 안 함) 확정. **결정 1~10 확정. `intent.md`·`ARCHITECTURE.md` 반영 완료(2026-12-03). `payment.method`는 승인 요청에 필수로 받는다(구현 전 추가 결정 A). 다음은 아래 구현 순서 1단계.**
  - **구현 순서 (2026-12-03 사용자 확인).** 단계 하나씩 진행하고 끝나면 멈춰 보고한다.
    - [x] 1. 스키마·도메인: V15(`payment.method` + 기존 행 `CARD`, `payment_virtual_account`), `PaymentMethod`, 주문·Payment `WAITING_FOR_DEPOSIT`, 엔티티 전이 메서드, `ApprovePaymentRequest.method` 필수 → 엔티티·마이그레이션 테스트
      - 완료 (2026-12-03): 입금 대기 쪽 간선(발급, 대사 발급, 입금 확정, 기한 만료)만 엔티티에 넣음. 취소 쪽 간선(`WAITING_FOR_DEPOSIT → CANCELING`, 복귀, Payment `WAITING_FOR_DEPOSIT → CANCELED`)은 기존 메서드를 넓히는 일이라 7단계에서 409 검사와 함께. 대상 조회 인덱스는 6단계. 결제·주문 패키지 342개 통과
    - [x] 2. PG 응답 확장: 승인·조회 응답에 상태·결제수단·계좌 정보(은행, 계좌번호, `dueDate`, `secret`). `TossPaymentClient` 파싱, 가짜 PG 가상계좌 시나리오 → 클라이언트 테스트
      - 완료 (2026-12-04): `PgApproveResult`(status·method·virtualAccount), `PgPaymentLookup`(method·virtualAccount), `PgVirtualAccount`. 토스 `method`는 `카드`/`가상계좌`만 바꾸고 나머지(간편결제 등)는 null + `log.warn`(처리는 3단계). `dueDate`는 오프셋 유무 둘 다 읽음(오프셋 있으면 서울 시각). 승인 `WAITING_FOR_DEPOSIT`인데 계좌 정보가 온전하지 않으면 기존 규칙대로 결과 모름. **3단계 전 임시 막음:** `PaymentFacade`가 `WAITING_FOR_DEPOSIT` 결과를 `PAID`로 반영하지 않고 결과 모름으로 남김(TODO, 3단계에서 실제 전이로 교체). 가짜 PG `willIssueVirtualAccount()`, `willLookup(PgPaymentLookup)`. 결제·주문 패키지 361개 통과
    - [ ] 3. 승인 반영: 응답 `WAITING_FOR_DEPOSIT`이면 주문·Payment 전이 + 같은 트랜잭션에서 계좌 행 생성 → `PaymentFacadeTest`
    - [ ] 4. 승인 대사: 조회 `WAITING_FOR_DEPOSIT`이면 `log.error`(④) 대신 전이 + 계좌 행 생성(`secret` NULL) → `PaymentReconciliationTest`
    - [ ] 5. 웹훅 API: `secret` 비교(NULL이면 건너뜀) 후 `check_requested_at`만 기록, 200. 불일치 응답 코드는 이 단계에서 제안 → 컨트롤러 테스트
    - [ ] 6. 입금 대사 회차: 세 번째 회차, 대상 조회(인덱스), 확정 대기 5분, 기한 만료 `FAILED` + 재고 복구 → 대사 테스트
    - [ ] 7. 입금 전 취소: `WAITING_FOR_DEPOSIT → CANCELING`, 입금 확인 중 409, 거절·대사 시 Payment 상태로 복귀, 성공 시 Payment `WAITING_FOR_DEPOSIT → CANCELED` → 취소 테스트
    - [ ] 8. 입금 후 취소: 환불 계좌(가상계좌 + `PAID`일 때 필수), 토스에 넘기기만 → 취소 테스트
    - [ ] 9. 완료 조건: 발급 → 웹훅 → `PAID`, 기한 만료, 웹훅 재전송, 웹훅 유실 후 대사 확정 시나리오 테스트. 실제 토스는 수동 E2E 기록 전부 정한 뒤 `intent.md`에 반영하고 구현한다. 토스 문서로 확인한 사실은 같은 문서 부록에 있다
  - 토스 가상계좌 발급 응답과 입금 완료 웹훅을 공식 문서로 확인한다. 기억에 의존하지 않는다.
  - 웹훅 수신 API: 웹훅 진위 확인, 같은 웹훅 재전송 멱등 처리, 웹훅 유실 대비(대사 조회로 확정)
  - 대사 구현 세부 ④(`WAITING_FOR_DEPOSIT`이 오면 `log.error`만)를 새 흐름에 맞게 바꾼다.
  - **완료 조건:** 가짜 PG로 발급 → 입금 웹훅 → `PAID`, 입금 기한 만료, 웹훅 재전송, 웹훅 유실 후 대사 확정이 테스트로 확인된다. 실제 토스 확인은 수동 E2E로 기록한다.
  - **학습 포인트:** 카드는 우리가 승인을 부르고 응답을 기다리지만, 가상계좌는 결과가 웹훅으로 나중에 온다. "결과 모름"과 "입금 대기"는 무엇이 다른가?

- [ ] **5-5. 승인 쪽 서킷 브레이커**
  - **시작 전에 정할 것**
    - 구현: Resilience4j를 쓸지 직접 만들지
    - 실패로 셀 것: 결과 모름(타임아웃·5xx)과 연결 실패만 셀지. 거절(4xx)은 토스가 정상 동작한 것이라 세지 않는 쪽이 기본
    - 열림 상태에서 고객 응답: 에러 코드와 메시지, 주문·Payment에 기록을 남길지 (PG를 부르기 전 거절이므로 "PG 호출 전 거절" 결정과 맞출지)
    - 열기·반열기 기준값 (운영 근거 없는 초기값, 설정으로 뺀다)
  - 적용 대상은 승인만 시작한다. 취소·대사 조회에 넣을지는 따로 본다. (대사는 이미 "3번 연속 실패 시 회차 중단"이 있다)
  - 재시도(`PgRetry`)와의 순서: 재시도 2번이 서킷 실패 1번인지 2번인지 정한다.
  - **완료 조건:** 가짜 PG가 계속 결과 모름을 주면 서킷이 열려 새 승인 요청이 토스를 부르지 않고 바로 거절된다. 반열기에서 성공하면 닫힌다. 열려 있는 동안 `PAYMENT_UNKNOWN`이 늘지 않는 것을 확인한다.
  - **학습 포인트:** 서킷 브레이커가 없으면 토스 장애 동안 무엇이 쌓이나(결과 모름 건, 묶인 재고, 고객 대기 10초)? 거절을 실패로 세면 무슨 일이 생기나?

- [ ] **5-6. Kafka / Transactional Outbox**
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
