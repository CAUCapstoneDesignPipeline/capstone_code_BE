package com.example.capstone.global.request;

import java.io.IOException;
import java.io.InputStream;
import jakarta.servlet.http.HttpServletRequest;

/**
 * 크기 한도까지만 읽은 요청 본문. 본문을 바이트로 받아 플래그를 확인한 뒤 해석하는 엔드포인트가 쓴다.
 * 한도를 넘으면 나머지는 읽지 않고 tooLarge만 알린다. 호출자는 플래그·소유 확인을 마친 뒤에 읽는다.
 */
public record LimitedBody(byte[] bytes, boolean tooLarge) {
    /** 작은 JSON 요청(연결 만들기, 일괄 분석 접수)의 본문 한도. noteIds 500개를 담아도 이보다 작다. */
    public static final int SMALL_JSON_BYTES = 65_536;

    public static LimitedBody read(HttpServletRequest request, int limit) throws IOException {
        if (request.getContentLengthLong() > limit) return new LimitedBody(new byte[0], true);
        // 한도보다 1바이트 더 읽어 넘는지만 본다. 넘으면 나머지는 읽지 않는다.
        try (InputStream in = request.getInputStream()) {
            byte[] body = in.readNBytes(limit + 1);
            return body.length > limit ? new LimitedBody(new byte[0], true) : new LimitedBody(body, false);
        }
    }
}
