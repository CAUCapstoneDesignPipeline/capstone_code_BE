package com.example.capstone.global.exception;

/**
 * 응답 본문을 흘려 보내는 도중에 난 실패. 이미 성공 상태와 헤더를 보냈다면 오류 본문을 덧붙이지 않고 연결을 끊어
 * 받는 쪽이 전송 실패로 알게 한다({@link GlobalExceptionHandler}가 다시 던져 서블릿 컨테이너가 연결을 닫는다).
 * 아직 아무것도 보내지 않았다면 보통의 500 오류 응답이 된다.
 */
public class ResponseAbortedException extends RuntimeException {
    public ResponseAbortedException(Throwable cause) {
        super("Streaming response aborted", cause);
    }
}
