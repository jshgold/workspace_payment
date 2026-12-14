# front_payment 규칙

이 폴더는 백엔드(`../payment`) 수동 E2E용 **테스트 결제창**이다. 결제 UI가 아니다. 토스페이먼츠 테스트 환경에서 결제창을 열어 `paymentKey`를 받고, 백엔드 승인 API를 부를 curl을 만들어 주는 최소 도구다.
작업 지시는 매번 프롬프트로 받는다. 이 파일은 작업이 바뀌어도 지키는 규칙과 페이지의 현재 동작만 둔다.

## 1. 파일
- `./toss-test-checkout.html` 한 파일이다. 기능을 바꾸면 **이 파일을 수정한다.** 새 페이지를 따로 만들지 않는다(지시가 있을 때만 예외).
- 여는 방법: 이 폴더에서 `python3 -m http.server 8000` → `http://localhost:8000/toss-test-checkout.html`

## 2. 페이지의 현재 동작
기능을 바꾸면 이 절도 같이 고친다.
- 입력: 클라이언트 키(테스트 키, 직접 입력), 주문번호 `orderId`(백엔드 `orders.order_no`, 36자 UUID), 결제 금액(정수, 원), 주문명, 주문 ID(백엔드 내부 PK, 숫자. curl에만 씀)
- 결제수단: `CARD`(기본) / `VIRTUAL_ACCOUNT` 중 선택. 가상계좌를 고르면 `validHours`(입금 기한, 시간, 기본 24, 1~2160) 입력칸이 나오고 `virtualAccount: { validHours }`로 요청한다. 고객 정보·현금영수증은 보내지 않는다(v2 SDK에서 선택값).
- 고른 결제수단은 `successUrl`/`failUrl`에 `?checkoutMethod=...`로 붙여서 돌아온 뒤 curl의 `method`를 채운다. 쿼리에 없으면 성공 화면에서 직접 고르기 전까지 curl을 만들지 않는다.
- 성공(`successUrl`)으로 돌아오면: 쿼리 파라미터 `paymentKey`, `orderId`, `amount`를 크게 표시하고, 값이 채워진 승인 curl(`method` 포함)을 복사 버튼과 함께 보여준다. `Idempotency-Key`는 `crypto.randomUUID()`로 만든다.
- 가상계좌로 돌아온 경우 제목과 안내문에 "계좌 미발급 · 승인 대기, 결제 완료 아님"을 표시한다(계좌는 백엔드 승인 뒤 발급).
- 실패(`failUrl`)로 돌아오면: `code`, `message`를 표시한다.

## 3. 백엔드 승인 API (curl 형식의 기준)
```
curl -X POST "http://localhost:8080/api/orders/{주문ID}/payments/approve" \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: {uuid}" \
  -d '{"amount": {amount}, "paymentKey": "{paymentKey}", "method": "{CARD | VIRTUAL_ACCOUNT}"}'
```
- `method`는 백엔드 필수값이다(2026-12-03부터). 빠지면 400이다. 페이지가 만드는 curl에는 카드·가상계좌 모두 들어간다.
- 백엔드 API 형식이 바뀌면 사용자가 이 절을 고쳐 준다. 백엔드 폴더(`../payment`)는 읽지도 고치지도 않는다.

## 4. 토스 문서 확인
- 구현 전에 토스페이먼츠 공식 문서로 확인한다. 기억에 의존하지 않는다.
- 문서 목록은 https://docs.tosspayments.com/llms.txt 에 있고, 각 문서 URL 뒤에 `.md`를 붙이면 마크다운으로 읽을 수 있다.
- 이 페이지는 결제창 SDK v2를 쓴다. 파라미터는 v2 문서 기준으로 확인한다.

## 5. 제약
- 어떤 키도 파일에 하드코딩하지 않는다. 클라이언트 키는 입력창으로만 받고 localStorage 등에 저장하지 않는다.
- 시크릿 키(`test_sk_...`)는 이 페이지에 절대 넣지 않는다. 페이지에서 토스 서버 API나 백엔드 API를 직접 호출하지 않는다. curl 문자열만 만든다(CORS와 키 관리 문제).
- 프레임워크, 번들러, npm을 쓰지 않는다. 순수 HTML/CSS/JS 한 파일이다.
- 스타일은 최소한으로 하고, 화면은 한국어로 쓴다.
- 결제 금액 기본값은 1000원 근처로 둔다. 고액 간편결제(카카오페이 2억원·3천만원)를 요청했다가 카카오페이가 막은 적이 있다.
- `.env`와 시크릿 파일은 읽지 않는다. git commit이나 push는 하지 않는다.

## 6. 완료 보고
- 바꾼 부분: 전/후 코드 조각
- 확인한 공식 문서 URL, 문서와 다르게 처리한 부분이 있으면 그 이유
- 문서로 확인하지 못했거나 불확실한 부분 (추측으로 채우지 않는다)
- 직접 확인한 결과: 페이지를 열어 결제창이 뜨는지, 성공 화면의 curl이 3절 형식과 맞는지
