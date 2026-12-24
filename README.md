# 주문·결제 백엔드: 재고 동시성과 "결과 모름" 처리

[![CI](https://github.com/jshgold/workspace_payment/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/jshgold/workspace_payment/actions/workflows/ci.yml)

토스페이먼츠와 연동한 커머스 주문·결제 백엔드입니다. 개인 학습 프로젝트입니다.
기능을 넓히기보다 **같은 문제를 여러 방법으로 풀고, 테스트와 측정으로 비교하는 데** 집중했습니다.

- **재고 동시성:** 같은 상품에 주문이 몰려도 재고가 음수가 되거나 초과 판매되지 않아야 합니다.
- **PG 응답 유실:** 타임아웃이나 5xx로 응답을 놓친 결제는 실패로 처리하지 않습니다. "결과 모름" 상태로 남긴 뒤 대사로 확정합니다.
- **결제 이후 처리:** 결제 완료 알림과 배송 접수가 서버가 죽어도 빠지지 않아야 합니다.

> 모든 수치는 노트북 한 대에서 나왔습니다. 대부분 가짜 PG(지연 300ms)를 썼고, 측정은 대부분 1~3회입니다. 같은 조건에서 버전끼리 비교하는 용도로만 씁니다. 운영 트래픽은 없습니다.

## 기술 스택

| 구분 | 사용 |
|---|---|
| 언어·프레임워크 | Java 21, Spring Boot 4.1, Spring Data JPA, QueryDSL |
| 저장소 | MySQL 8.0 (스키마는 Flyway, `ddl-auto: validate`), Redis 7 (Redisson, 락 비교 실험용) |
| 메시징 | Kafka 3.9 (KRaft, 브로커 1개), Transactional Outbox |
| 외부 연동 | 토스페이먼츠 결제 API (카드, 가상계좌), 슬랙 Incoming Webhook |
| 장애 대응 | Resilience4j Circuit Breaker |
| 테스트 | JUnit 5, Testcontainers (MySQL, Redis, Kafka), WireMock, k6 |
| CI | GitHub Actions |

## 다룬 문제와 결과

### 1. 재고 차감 락 전략 6종 비교

**문제:** 락 없이 차감하면 Lost Update로 재고가 틀어집니다.
**한 일:** 락 전략 6종을 같은 동시성 테스트(상품 1개, 스레드 100개, 재고 100·50)로 비교했습니다. 판정식은 `성공 건수 + 남은 재고 == 초기 재고`입니다.

| 전략 | 재고 100: 성공 / 남은 재고 | 비고 |
|---|---|---|
| 락 없음 | 100 / **90** | Lost Update 재현 |
| 조건부 UPDATE | 100 / 0 | |
| 비관적 락 (`PESSIMISTIC_WRITE`) | 100 / 0 | **채택** |
| 낙관적 락 (`@Version`) | 100 / 0 | 재시도 498회 |
| MySQL Named Lock, 비즈니스 풀과 공유 | **9** / 91 | 한 요청이 커넥션 2개를 써서 풀 고갈 |
| Redisson, leaseTime 초과 | 10 / 90 | 상호 배제 깨짐 |

**결론:** 정합성과 속도로는 우열이 가려지지 않았습니다(재고 100과 50에서 속도 순서가 뒤집힘). 그래서 **도메인 규칙을 `Product` 엔티티 한 곳에 둘 수 있는** 비관적 락을 골랐습니다.
→ [`payment/docs/lock-comparison.md`](payment/docs/lock-comparison.md)

### 2. 재고 차감 시점: PG 승인 뒤에서 결제 시작으로

**문제:** 처음에는 PG 승인 뒤에 재고를 차감했습니다. 재고 1개에 100건이 몰리면 100건이 모두 승인되고, 99건은 보상 취소됐습니다. 보상 취소도 외부 호출이라 실패할 수 있습니다.
**한 일:** 결제 시작 트랜잭션에서 재고를 먼저 차감하도록 바꿨습니다. 재고가 모자라면 PG를 부르지 않습니다.
**결과:** 재고 1, 동시 100건 부하에서 PG 승인/취소가 **100/99회에서 1/0회**로 줄었습니다. 진 요청의 평균 응답도 779ms에서 216ms로 줄었습니다.
→ [`payment/docs/troubleshooting/payment-stock-deduction-timing.md`](payment/docs/troubleshooting/payment-stock-deduction-timing.md)

### 3. 결제를 "승인 결과"가 아니라 "시도 기록"으로 재설계

**문제:** Payment 행이 승인 성공 뒤에만 생겼습니다. 그래서 타임아웃 난 결제는 무엇을 시도했는지 남지 않아 PG에 다시 조회할 수 없었습니다.
**한 일:**
- PG를 호출하기 **전에** `REQUESTED`로 시도를 기록합니다(멱등키, `paymentKey`, 금액).
- "진행 중"(`PAYING`)과 "결과 모름"(`PAYMENT_UNKNOWN`)을 다른 상태로 나눴습니다. 대사 대상을 경과 시간이 아니라 상태로 고를 수 있습니다.
- 대사는 PG를 **조회만** 하고 승인을 다시 보내지 않습니다.
- 되돌아가는 간선(`PAYING → PENDING`)을 없앴습니다. 실패한 주문은 `FAILED`로 끝나고, 다시 결제하려면 새 주문을 만듭니다.

**결과:** 재설계 전에 실패하던 재현 테스트 8개가 **기대값을 바꾸지 않고** 모두 통과했습니다.
→ [`payment/docs/evidence/before-redesign.md`](payment/docs/evidence/before-redesign.md), [`payment/docs/payment-redesign-discussion.md`](payment/docs/payment-redesign-discussion.md)

### 4. 품절 상품에 요청이 몰리면 다른 API까지 느려짐

**문제:** 재설계 뒤, 경합에서 진 요청이 상품 행 락을 쥔 채 실패 기록과 커밋을 했습니다. 진 요청 199건이 한 줄로 서면서 커넥션을 붙잡았습니다.
**한 일:** 락을 잡기 전에 재고를 한 번 조회해서 "확실히 안 되는" 요청을 먼저 거릅니다. 락 안에서 한 번 더 판정합니다.
**결과:** 동시 1,000건에서 결제와 무관한 상품 조회 응답이 약 1.0초에서 **0.34초**로 줄었습니다(같은 날 전후 교차 측정). 대신 재고가 충분할 때는 3~6% 느려졌고, 이 비용도 기록했습니다.
→ [`payment/docs/troubleshooting/payment-precheck-stock.md`](payment/docs/troubleshooting/payment-precheck-stock.md)

### 5. 여러 상품 주문의 잠금 순서와 데드락

**문제:** 주문 하나에 상품을 여러 개 담으면서 상품 행을 여러 개 잠그게 됐습니다. 순서가 다른 주문끼리 데드락이 날 수 있습니다.
**한 일:** 잠그는 방법 하나만 바꾼 대조 실험을 했습니다. 조건은 상품 A·B, [A,B] 주문 50건과 [B,A] 주문 50건 동시입니다.

| 잠그는 방법 | 성공 | 데드락 |
|---|---|---|
| 담긴 순서대로 한 행씩 | 50 | **50** (4회 반복, 매번 약 절반) |
| id 오름차순으로 한 행씩 | 100 | 0 |
| 본 구현 (`IN (...) ORDER BY id FOR UPDATE`) | 100 | 0 |

**알게 된 것:** 데드락이 나도 롤백 덕분에 재고는 맞았습니다. 데드락은 정합성 문제가 아니라 **가용성** 문제였습니다. 차감과 모든 복구 경로가 같은 순서로 잠그도록 한 곳(`OrderStockService`)으로 모았습니다.
→ [`payment/docs/evidence/multi-item-lock-order.md`](payment/docs/evidence/multi-item-lock-order.md)

### 6. 처리량 측정과 Docker 디스크 문제 추적

**한 일:** k6로 초당 50건부터 800건까지 올리며 승인 p95 1초를 넘는 지점을 쟀습니다.
**문제:** 회차마다 한계가 300/100/200건으로 흔들렸습니다. 테스트 12번을 거쳐 원인을 맥 Docker Desktop VM의 디스크 경로로 좁혔습니다. 쉬지 않고 이어 돈 두 번째 회차부터 fsync가 느려졌습니다.
**결과:** Docker 밖 MySQL에서 다시 재서 한계를 확정했습니다. 상품 1개 주문은 **600건/초**, 상품 5개 주문은 400~500건/초입니다(커넥션 풀 10, 가짜 PG 300ms).
→ [`payment/docs/evidence/payment-performance-throughput-3307.md`](payment/docs/evidence/payment-performance-throughput-3307.md), [`payment/docs/docker-mac-disk-io.md`](payment/docs/docker-mac-disk-io.md)

같은 측정에서 알게 된 것:
- 잠그는 행 수 자체는 비용이 작았습니다. **같은 행에 요청이 몰릴 때** 비용이 커졌습니다. 항목 20개를 200건이 공유하면 승인 응답이 평균 1.47초였고, 항목 1개는 0.5초였습니다.
- 가상 스레드를 켜자 짧은 트랜잭션은 빨라졌습니다. 경합이 있는 경우는 오히려 느려졌습니다. 병목이 Tomcat 스레드에서 커넥션 풀 앞으로 옮겨 갔습니다.
→ [`payment/docs/evidence/payment-performance-burst.md`](payment/docs/evidence/payment-performance-burst.md)

### 7. 토스 실제 연동: 카드, 가상계좌, 서킷 브레이커

- **멱등성:** 같은 `Idempotency-Key`로 재요청하면 첫 결과를 돌려줍니다. 같은 주문에 동시 요청 10건이 와도 PG 호출은 1회입니다. PG 재시도는 결과 모름일 때만, 같은 PG 키로 1번 합니다.
- **가짜 PG와 실제 토스의 차이:** "이미 처리됨" 응답이 409가 아니라 400으로 왔습니다. 토스 에러 코드 목록과 대조해서, 일반 거절로 닫히던 `PROVIDER_ERROR`를 결과 모름으로 다시 분류했습니다.
- **가상계좌:** 웹훅은 상태를 바꾸지 않고 "다시 확인하라"는 표시만 남깁니다. 상태는 입금 대사의 조회 결과로만 바꿉니다. 은행의 입금 취소가 `PAID`를 뒤집지 않도록, 입금을 처음 본 뒤 확정 대기 시간을 둡니다.
- **서킷 브레이커:** 승인이 응답하지 않는 일이 몰리면 서킷을 열고, 결제 시작 **전에** 503으로 거절합니다. 그래서 재고와 주문이 그대로 남습니다. 토스가 응답한 거절은 실패로 세지 않습니다.

→ [`payment/docs/toss-manual-e2e.md`](payment/docs/toss-manual-e2e.md), [`payment/.harness/virtual-account.md`](payment/.harness/virtual-account.md)

### 8. 결제 완료 후처리: Outbox와 Kafka

**문제:** 결제 완료 알림이 `AFTER_COMMIT` 이벤트로 메모리에만 있었습니다. 커밋 직후 서버가 죽으면 알림이 사라집니다.
**한 일:**
- 결제 완료와 **같은 트랜잭션에** Outbox 행을 남깁니다. 워커가 이 행을 Kafka `payment-completed` 토픽으로 보냅니다.
- 소비자 그룹은 둘입니다: 슬랙 알림, 배송 접수.
- 슬랙 4xx(그 메시지만 실패)는 바로 DLT로 보냅니다. 5xx·429(슬랙 전체 장애)는 그 메시지에서 멈추고 백오프로 다시 시도합니다.

**알게 된 것:** 재시도 대기가 `max.poll.interval.ms`를 넘으면 Spring Kafka 기본 처리기에서 소비자가 그룹에서 쫓겨났다가 다시 들어옵니다. 대조 실험으로 확인했고, 쫓겨나지 않는 처리기를 남겼습니다. 처음 테스트는 끝 상태만 봐서 이 현상을 놓쳤고, 그룹 member id가 바뀌는지로 검증을 고쳤습니다.
→ [`payment/docs/evidence/payment-outbox-slack.md`](payment/docs/evidence/payment-outbox-slack.md), [`payment/docs/evidence/kafka-long-backoff.md`](payment/docs/evidence/kafka-long-backoff.md)

## 상태 전이

주문 상태는 11개입니다. 예를 들어 `PENDING → PAYING → PAYMENT_UNKNOWN → (대사) → PAID`처럼 바뀝니다. **전이표에 있는 간선만 허용하고**, 전이는 엔티티의 도메인 메서드에서만 일어납니다. 여러 경로(고객 요청, 대사, 만료)가 동시에 같은 주문을 바꿔도 한 번만 반영되도록 락을 잡은 뒤 현재 상태를 검사합니다.

- 그림: [`payment/docs/state-diagram.md`](payment/docs/state-diagram.md) (Order, Payment, PaymentCancel, OrderItem, Delivery)
- 기준 전이표: [`payment/.harness/state-transitions.md`](payment/.harness/state-transitions.md)

## 결제 승인 흐름

돈이 걸린 외부 호출은 모두 같은 3단계로 처리합니다. **락이나 트랜잭션을 쥔 채 PG를 부르지 않습니다.**

```mermaid
sequenceDiagram
    participant C as 클라이언트
    participant F as PaymentFacade (트랜잭션 없음)
    participant DB as MySQL
    participant PG as 토스

    C->>F: 승인 요청 (Idempotency-Key)
    F->>DB: ① 짧은 트랜잭션: 주문 PAYING, Payment REQUESTED, 재고 차감 (id 오름차순 잠금)
    F->>PG: ② 트랜잭션 밖에서 승인 호출
    alt 성공
        F->>DB: ③ PAID / APPROVED + Outbox 행
    else 명확한 거절
        F->>DB: ③ FAILED + 재고 복구
    else 타임아웃·5xx
        F->>DB: ③ PAYMENT_UNKNOWN → 대사가 조회로 확정
    end
```

## 저장소 구조

| 폴더 | 내용 |
|---|---|
| [`payment/`](payment/) | 백엔드 (이 문서가 설명하는 프로젝트) |
| [`front_payment/`](front_payment/) | 수동 E2E용 토스 테스트 결제창 (HTML 한 장). 결제창에서 `paymentKey`를 받아 백엔드 승인 API를 부를 curl을 만들어 줍니다 |

## 실행 방법

```bash
cd payment

# MySQL, Redis, Kafka
docker compose up -d

# 기본 프로필(local): 가짜 PG
./gradlew bootRun

# 실제 토스 테스트 키 (TOSS_SECRET_KEY 환경변수 필요)
./gradlew bootRun --args='--spring.profiles.active=local,toss'
```

- `local` 프로필은 `docker-compose.yml`이 만드는 DB `payment`에 접속합니다. 스키마는 서버가 뜰 때 Flyway가 만듭니다.
- `SLACK_WEBHOOK_URL`이 비어 있으면 슬랙 대신 로그로 알림을 남깁니다.

테스트는 Testcontainers를 쓰므로 Docker만 떠 있으면 됩니다.

```bash
./gradlew test --tests "*MultiItemLockOrderTest" --console=plain
./gradlew test --tests "*PessimisticLockStockDecreaseServiceTest" --console=plain
```

`main`으로 올린 PR과 `main` 푸시마다 GitHub Actions가 `./gradlew test`를 실행합니다([`ci.yml`](.github/workflows/ci.yml)). 이 검사를 통과해야 `main`에 머지할 수 있습니다. 측정용 테스트(`@Tag("measurement")`)는 제외합니다.

부하 측정 스크립트는 `payment/k6/perf/`에 있습니다. 시나리오 정의는 [`payment/docs/performance-test-scenarios.md`](payment/docs/performance-test-scenarios.md)에 있습니다.

## 패키지 구조

```
com.payment
├── product    상품, 재고 (락 전략 구현체 포함)
├── order      주문, 주문 항목, 만료
├── payment    승인, 취소, 대사, 가상계좌 웹훅, Outbox, 서킷 브레이커
├── delivery   배송 접수 (Kafka 소비자)
└── common     예외, Kafka 설정, 공통 설정
```

각 도메인은 `controller → facade → service → domain` 방향으로만 의존합니다. 외부 I/O와 DB 트랜잭션을 나눠야 할 때 facade를 씁니다. `REQUIRES_NEW`는 쓰지 않습니다. 커넥션 2개를 동시에 쥐어 풀 데드락이 날 수 있기 때문입니다.

## 진행 상황 (2026-12-24)

| 단계 | 내용 | 상태 |
|---|---|---|
| phase-00 ~ 02 | 환경 세팅, 상품 CRUD, 재고 차감 락 전략 비교 | 완료 |
| phase-03 ~ 04 | 주문·결제, 멱등성, 토스 실제 연동, 대사·만료 | 완료 |
| phase-05 | 다중 상품 주문, 성능 측정, 가상계좌, 승인 서킷 브레이커 | 완료 |
| phase-06 | 결제 완료 Outbox, 슬랙 알림, Kafka, 배송 접수 | 완료 |
| phase-07 | 새 기능 없이 지금까지의 설계 결정 되짚기 | 완료 |
| phase-08 | phase-07에서 미뤄 둔 작업 3개(서킷 거절 기록, 취소 서킷, 환불 계좌 로그), 부분 취소, 서버 두 대 대응 | 초안 (구현 전) |

## 알려진 한계

범위 밖이라 알고 둔 것들입니다. 전체 목록은 [`payment/docs/known-limitations.md`](payment/docs/known-limitations.md)에 있습니다.

- 인증·인가가 없습니다. API는 `memberId`를 요청으로 받습니다.
- 부분 취소가 없습니다. 결제와 취소는 주문 전체 단위입니다. phase-08에서 구현할 예정입니다.
- 서버 한 대를 전제로 합니다. 스케줄러(대사, 만료, Outbox 워커)가 여러 대에서 동시에 돌 때의 문제는 phase-08에서 재현할 예정입니다.
- 결과 모름 동안 **같은 주문**의 재결제는 막지만, 같은 회원의 **새 주문** 결제는 서버가 막지 않습니다. 화면 안내와 카드사 알림에 맡깁니다.
- 가상계좌 웹훅의 서명 헤더는 검증하지 않습니다. 웹훅은 상태를 바꾸지 않고 대사 조회만 앞당기므로, 위조 웹훅이 와도 조회가 한 번 늘 뿐입니다.
- 입금 확정 대기(5분)를 넘겨 은행이 입금을 취소하면 `PAID` 주문을 되돌리지 않습니다. `log.error`를 남기고 사람이 처리합니다.
- 슬랙이 Kafka 보관 기간(7일)보다 오래 죽어 있으면, 막혀 있던 알림 메시지가 지워집니다.

## 문서 지도

| 위치 | 내용 |
|---|---|
| [`payment/.harness/intent.md`](payment/.harness/intent.md) | 도메인 용어, 비즈니스 규칙 (규칙의 기준 문서) |
| [`payment/.harness/decisions.md`](payment/.harness/decisions.md) | 설계 결정 기록: 무엇을 골랐는지, 왜 골랐는지, 언제 정했는지 |
| [`payment/.harness/phases/`](payment/.harness/phases/) | 단계별 작업 목록 (phase-00 ~ 08) |
| [`payment/docs/evidence/`](payment/docs/evidence/) | 실험·측정 기록: 문제 → 테스트 → 결과 → 알게 된 것 |
| [`payment/docs/troubleshooting/`](payment/docs/troubleshooting/) | 문제 추적 기록 |

## AI와 함께 작업한 방식

Claude Code를 페어 프로그래머로 썼습니다. AI가 설계를 정하지 않도록 규칙을 두었습니다.

- 프로젝트 규칙(`CLAUDE.md`, `.harness/`)에 따라 **작업 하나만 하고 멈춰서 보고**합니다. 락 전략 같은 설계 결정은 구현 전에 제안하고 확인을 받습니다.
- 외부 호출이 있는 작업은 구현 전에 5가지를 점검합니다: 호출 전에 시도 기록이 남는가, 결과 모름을 표현할 수 있는가, 상태가 역행하는가, 락을 쥔 채 호출하는가, 재전송에 어떤 응답을 주는가.
- 결정 기록의 "이유" 칸은 직접 썼습니다.
- 커밋마다 **구현 코드를 뺀** 테스트와 요구사항만 다른 AI에 보내 테스트를 리뷰받았습니다. 구현에 맞춰 테스트를 합리화하지 못하게 하려는 것입니다.
