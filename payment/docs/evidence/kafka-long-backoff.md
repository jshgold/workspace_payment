# Kafka 소비자 긴 재시도 대기와 그룹 이탈 (phase-06 6-2)

관련: `decisions.md` "슬랙 소비자 실패 처리", "6-2 구현 세부" ②, 논의 `docs/payment-kafka-discussion.md` C절

## 무슨 문제

슬랙 소비자는 5xx·429·타임아웃이면 그 메시지에서 멈추고 1분부터 두 배씩 최대 30분 간격으로 다시 시도한다.
Kafka는 소비자가 `poll()`을 `max.poll.interval.ms`(기본 5분) 안에 다시 부르지 않으면 그 소비자를 그룹에서 뺀다.
재시도 대기가 5분을 넘는 순간(8분째 대기부터) 소비자가 쫓겨나는지, 쫓겨나지 않게 넣은 `ContainerPausingBackOffHandler`(대기 동안 파티션만 세우고 `poll()`은 계속 부름)가 실제로 필요한지 확인하지 않았다.
Spring Kafka 기본 처리기가 이미 긴 대기를 처리한다면 이 장치는 덧붙임이다(CLAUDE.md 2절 14번).

## 그래서 만든 테스트

`PaymentCompletedKafkaLongBackoffTest` L1 — 운영 비율을 줄여 재현: `max.poll.interval.ms` 1초, 재시도 간격 3초.
슬랙 목이 같은 메시지에 503을 두 번 주고 세 번째에 성공한다. 같은 코드를 처리기만 바꿔 두 번 돌렸다.

- 처음 L1은 끝에 "파티션이 할당돼 있다"만 봤다. 기본 처리기로 돌려도 **통과**했다. 쫓겨났다가 다시 들어와 끝에는 할당이 돼 있기 때문이다. 검증이 재가입을 놓쳤다.
- 그래서 "보내기 전과 뒤의 그룹 member id가 같다"(AdminClient `describeConsumerGroups`)로 바꿨다. 쫓겨났다 들어오면 브로커가 새 member id를 준다.

## 결과 (2026-12-16)

| 처리기 | L1 | `poll timeout has expired` | 슬랙 그룹 `partitions lost` | member id |
|---|---|---|---|---|
| `DefaultErrorHandler` 기본(스레드를 재움) | **실패** | 4회 | 2회 | 바뀜 (`...-f236d2be...` → `...-cbdf1c7f...`) |
| `ContainerPausingBackOffHandler`(파티션만 세움) | 통과 | 0회 | 0회 | 그대로 |

기본 처리기 로그 흐름(재시도마다 반복):
```
메시지 처리 실패 1번째 → (스레드가 대기 중, poll 없음)
consumer poll timeout has expired ... sending LeaveGroup
Lost previously assigned partitions [payment-completed-0]
(Re-)joining group → Successfully joined group (새 generation) → 같은 offset부터 다시 시도
```
두 처리기 모두 알림은 결국 3번째에 1번 나갔다. 재시도 횟수 세기도 끊기지 않았다(1번째, 2번째).

## 알게 된 것

- Spring Kafka 4.1.2의 기본 처리기는 긴 대기를 따로 처리하지 않는다. 대기가 `max.poll.interval.ms`를 넘으면 재시도마다 그룹에서 나갔다 들어온다. 그래서 `ContainerPausingBackOffHandler`를 남긴다.
- 우리 조건(그룹마다 소비자 하나)에서 쫓겨나도 알림이 사라지지는 않는다. 같은 소비자가 다시 들어와 같은 offset부터 읽는다. 잃는 것은 슬랙 장애 동안 재시도마다 리밸런스·경고 로그가 반복되는 것, 그리고 소비자가 여럿이 되면 파티션이 재시도마다 다른 소비자로 옮겨 다니는 것이다.
- 테스트가 "끝 상태"만 보면 중간에 쫓겨났다 돌아온 것을 놓친다. 과정에서 바뀌는 값(member id)을 봐야 했다.
