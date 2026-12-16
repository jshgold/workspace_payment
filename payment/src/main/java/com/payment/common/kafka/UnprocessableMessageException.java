package com.payment.common.kafka;

/**
 * 다시 처리해도 같은 결과가 나오는 메시지. 소비자는 재시도하지 않고 바로 DLT로 옮긴 뒤 다음 메시지로 넘어간다.
 * (decisions.md "슬랙 소비자 실패 처리") 슬랙 4xx(429 제외), 읽을 수 없는 payload가 여기에 든다.
 * 이 예외가 아닌 실패(슬랙 타임아웃·5xx·429·연결 실패, DB 장애)는 그 메시지에서 멈추고 다시 시도한다.
 */
public class UnprocessableMessageException extends RuntimeException {

    public UnprocessableMessageException(String message, Throwable cause) {
        super(message, cause);
    }
}
