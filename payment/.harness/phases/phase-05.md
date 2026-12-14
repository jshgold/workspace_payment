# Phase 05. 결제 확장과 장애 격리

**목표:** phase-04까지 만든 결제 흐름(시도 기록 → PG → 결과 반영 → 대사)을 유지한 채로, 쓰지 않기로 한 구현을 걷어내고 빠진 테스트를 채우고 결제를 넓힌다(다중 상품, 가상계좌). 그다음 토스 장애가 우리 서버로 번지지 않게 막고(서킷 브레이커), 커밋 뒤에 할 일이 서버가 죽어도 사라지지 않게 한다(Outbox).

**범위**
- 상품 도메인은 이 phase에서 다루지 않는다. 상품 수정, 재고 테이블 분리, 상품 정보 낙관적 락은 하지 않는다. 다중 상품 때문에 재고 차감·복구 호출부가 바뀌는 것만 예외다.
- 상태 enum이나 간선을 추가할 때는 ARCHITECTURE 8번에 따라 `intent.md` 전이표를 먼저 고치고 확인받는다.
- 실제 토스 호출 확인은 phase-04와 같이 작업 끝의 수동 E2E로 모은다. 자동 테스트는 실제 PG를 호출하지 않는다.

---

- 5-1 ~ 5-3+ 완료. 원문은 `.harness/phases/phase-5-done.md`

- [x] **5-4. 가상계좌 결제**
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
    - [x] 3. 승인 반영: 응답 `WAITING_FOR_DEPOSIT`이면 주문·Payment 전이 + 같은 트랜잭션에서 계좌 행 생성 → `PaymentFacadeTest`
      - 완료 (2026-12-04): `PaymentStateService.issueVirtualAccount`(주문 락 → 결제수단 보정 → 전이 → 계좌 행, 중복 반영은 기존 결과 반환, 이벤트 없음). 2단계 임시 막음(결과 모름) 제거. 금액 불일치는 카드와 같은 보상 취소, 반영 실패는 결과 모름(`approved_amount` 없음). 응답에 `virtualAccount`(은행·계좌번호·기한, `secret` 제외), 같은 키 재요청도 같은 계좌(A). 결제수단이 토스 응답과 다르면 응답을 따르고 `log.error`, 실패로 돌려주지 않음(B, `Payment.correctMethod`, `complete`에도 적용). `VirtualAccountApprovalTest` 8개. 결제·주문 패키지 373개 통과
    - [x] 4. 승인 대사: 조회 `WAITING_FOR_DEPOSIT`이면 `log.error`(④) 대신 전이 + 계좌 행 생성(`secret` NULL) → `PaymentReconciliationTest`
      - 완료 (2026-12-10): `PaymentReconciliationStateService.confirmWaitingForDeposit`(주문 락 → 상태 재확인 → 결제수단 보정 → 전이 → 계좌 행 `secret` NULL, 이벤트 없음). 금액이 다르면 `DONE` 금액 불일치와 같은 재취소. 조회에 계좌 정보가 온전하지 않으면 바꾸지 않고 `log.error`, 건너뜀(PG 실패로 세지 않음). `PARTIAL_CANCELED`는 그대로 `log.error`. `PaymentReconciliationTest` VA1~VA5 추가, R11은 `PARTIAL_CANCELED`만. 결제·주문 패키지 377개 통과
    - [x] 5. 웹훅 API: `secret` 비교(NULL이면 건너뜀) 후 `check_requested_at`만 기록, 200. 불일치 응답 코드는 이 단계에서 제안 → 컨트롤러 테스트
      - 완료 (2026-12-12): `POST /api/webhooks/toss/deposit-callback`(`TossWebhookController`, `VirtualAccountWebhookService`). ① `secret` 불일치는 200 + `log.warn`, 찍지 않음 ② 대상 없음(없는 주문·카드·계좌 발급 전)도 200 + `log.warn` ③ 주문 상태·본문 `status`를 보지 않고 찍기만 함 ④ 더티 체킹 대신 `check_requested_at` 한 컬럼 UPDATE(`markCheckRequested`). 행 전체 UPDATE면 대사가 커밋한 `deposit_seen_at`을 NULL로 덮어씀을 테스트로 확인(더티 체킹으로 바꾸면 실패). 주문 락 없음. 형식 오류(`orderId` 없음)만 400. `TossWebhookControllerTest` 7개
    - [x] 6. 입금 대사 회차: 세 번째 회차, 대상 조회(인덱스), 확정 대기 5분, 기한 만료 `FAILED` + 재고 복구 → 대사 테스트
      - 완료 (2026-12-14): `PaymentReconciliationFacade.reconcileDeposits`(승인 → 취소 → 입금, 같은 `runRound`), 수동 API `POST /api/admin/reconciliations/deposits`. 대상 범위 A: 웹훅 확인 요청이 있으면 `PAID`·`FAILED` 주문도 조회하고 상태는 바꾸지 않고 어긋나면 `log.error`만(intent 5절, 7절). 계좌 행은 한 컬럼 UPDATE(`markDepositSeen`, `clearDepositSeen`, `clearCheckRequested`는 읽은 값과 같을 때만). 대상 쿼리는 UNION 두 갈래, V16 `(check_requested_at)` 인덱스, `due_date` 인덱스는 걸지 않음(EXPLAIN: 첫 갈래 새 인덱스 range 4행, 둘째 갈래 `(status, updated_at)` ref 1,000행, 지난 `PAID`·`FAILED` 18,000행은 읽지 않음). 설정 `deposit-confirm-wait: 5m`, `deposit-expiration-grace: 10m`. `DepositReconciliationTest` 17개(F2는 조건부 지우기를 빼면 실패함을 확인). 결제·주문 패키지 402개 통과
    - [x] 7. 입금 전 취소: `WAITING_FOR_DEPOSIT → CANCELING`, 입금 확인 중 409, 거절·대사 시 Payment 상태로 복귀, 성공 시 Payment `WAITING_FOR_DEPOSIT → CANCELED` → 취소 테스트
      - 완료 (2026-12-14): `Order.startCanceling`이 `WAITING_FOR_DEPOSIT`도 받음, `revertToWaitingForDeposit`·`confirmCancelNotAppliedBeforeDepositByReconciliation` 추가, `Payment.cancel`이 `WAITING_FOR_DEPOSIT`도 받음, 돌아갈 곳은 `Payment.returnsToWaitingForDepositWhenCancelFails`로 정함(거절·연결 실패·취소 대사 모두). 입금 확인 중(`check_requested_at` 또는 `deposit_seen_at`)이면 새 키는 409 `DEPOSIT_CHECK_IN_PROGRESS`(`PAYMENT_015`), 기록 없음, 같은 키 재전송은 저장된 결과가 먼저. 계좌 행은 락 없이 읽음(검사 직후 웹훅은 놓칠 수 있음, 7절). 취소 대사가 조회 `WAITING_FOR_DEPOSIT`을 "취소 안 됨"으로 처리(전에는 `log.error`로 빠져 `CANCEL_UNKNOWN`에 머묾). 취소 중 입금(조회 `DONE`, Payment `WAITING_FOR_DEPOSIT`)은 `WAITING_FOR_DEPOSIT`으로 돌려 입금 대사에 넘김. `PaymentCancelTest` 8개·`PaymentReconciliationTest` DC1~DC4·엔티티 테스트 추가. 결제·주문 패키지 420개 통과
    - [x] 8. 입금 후 취소: 환불 계좌(가상계좌 + `PAID`일 때 필수), 토스에 넘기기만 → 취소 테스트
      - 완료 (2026-12-14): `CancelPaymentRequest.refundReceiveAccount`(선택, `@Valid`), 도메인 값 `RefundReceiveAccount`(저장 안 함, `toString` 가림), `Payment.requiresRefundAccountToCancel`(가상계좌 + `APPROVED`). ① 필요한데 없으면 400 `REFUND_ACCOUNT_REQUIRED`(`PAYMENT_016`), 토스 호출·시도 기록 없음, 주문 락 뒤 검사 ② 필요 없는 취소(카드, 입금 전)에 온 계좌는 토스에 보내지 않음. `PaymentClient.cancel`에 환불 계좌 인자 추가(3인자는 null로 위임, 보상 취소는 그대로), 토스 본문 `refundReceiveAccount.{bank, accountNumber, holderName}`(null이면 필드 생략). 결과 모름 재시도도 같은 계좌를 보냄. `PaymentCancelTest` 5개·컨트롤러·토스 클라이언트·엔티티 테스트 추가. 결제·주문 패키지 436개 통과
    - [x] 9. 완료 조건: 발급 → 웹훅 → `PAID`, 기한 만료, 웹훅 재전송, 웹훅 유실 후 대사 확정 시나리오 테스트. 실제 토스는 수동 E2E 기록 전부 정한 뒤 `intent.md`에 반영하고 구현한다. 토스 문서로 확인한 사실은 같은 문서 부록에 있다
      - 자동 시나리오 완료 (2026-12-14): `VirtualAccountScenarioTest` V1(발급 → 웹훅 → `PAID`), V2(기한 만료), V3(웹훅 재전송, `PAID` 뒤 재전송 포함), V4(웹훅 유실 후 기한 만료 판정 조회로 확정) 4개 통과. 승인은 가짜 PG, 웹훅은 MockMvc로 실제 API, 시간 경과는 계좌 행 시각 컬럼 이동. **남은 것: 실제 토스 수동 E2E 기록** (체크는 E2E 기록 후). 절차와 기록: `docs/toss-manual-e2e-virtual-account.md`(카드 E2E 문서와 분리). 시작 전 준비: P1 결제창 해결(2026-12-14), P2 터널·웹훅 등록은 절차 정리, 실행은 사용자(ngrok 미설치), P3 테스트 입금은 개발자센터 테스트 거래내역의 "입금처리・취소" 버튼(토스 문서 확인, 2026-12-14), P4 `validHours` 최대 2160·기본 168 확인, 최소값은 VE4-1에서 확인. **다음: 사용자가 P2(ngrok + 웹훅 등록) → VE1부터 실행**
      - 수동 E2E 완료 (2026-12-15): VE1(발급 → 입금 → 웹훅 → 확정 대기 5분 → 우리 주문 `PAID`), VE2(입금 전 취소), VE3(입금 후 취소, 환불 계좌), VE4(`validHours=1` 기한 만료 → 우리 주문 `FAILED` + `VIRTUAL_ACCOUNT_EXPIRED`) 모두 기대대로. Q1 기한 뒤 입금 막힘, Q2 환불 계좌 없는 취소는 토스 400 `INVALID_REFUND_ACCOUNT_NUMBER`, Q3 입금 후 취소 즉시 토스 결제 `CANCELED`, Q4 조회에 `virtualAccount` 있음, Q5 우리 취소에도 웹훅 옴. `intent.md` 5절 반영, 취소 건 웹훅 표시가 쌓이는 문제는 decisions.md "취소된 주문의 웹훅 표시"(A, 첫 대응 D). 기록: `docs/toss-manual-e2e-virtual-account.md`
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
