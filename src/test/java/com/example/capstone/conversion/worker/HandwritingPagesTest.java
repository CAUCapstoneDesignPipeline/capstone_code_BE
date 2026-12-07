package com.example.capstone.conversion.worker;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import com.example.capstone.conversion.config.HandwritingProperties;
import com.example.capstone.conversion.worker.HandwritingPages.Page;
import com.example.capstone.conversion.worker.HandwritingPages.Unknown;
import static org.junit.jupiter.api.Assertions.*;

/** 쪽 결과 모으기의 크기 상한과 저장할 수 없는 문자 판정(#238 B3 리뷰). */
class HandwritingPagesTest {
    @Test void 읽지_못한_곳은_결과_크기가_4MiB를_넘지_않게_뒤쪽을_싣지_않는다() {
        Page[] pages = new Page[61];
        List<Unknown> many = new ArrayList<>();
        for (int i = 0; i < HandwritingPages.MAX_UNKNOWN_PER_PAGE; i++) many.add(new Unknown("가".repeat(40), "\u0001".repeat(200)));
        for (int n = 1; n <= 60; n++) pages[n] = new Page(n, "converted", null, "쪽" + n, many, "e", 0, 0, true);
        var assembled = HandwritingPages.assemble(new ObjectMapper(), pages, 60);
        int count = assembled.draft().path("unknownRegions").size();
        assertTrue(count > 0 && count < 12_000, "잘린 수: " + count);
        assertTrue(new ObjectMapper().writeValueAsBytes(assembled.draft()).length < 3 * 1024 * 1024);
        assertEquals(60, assembled.draft().path("mappings").size(), "쪽과 글은 그대로다");
    }

    @Test void 자르기는_코드_포인트_기준이다() {
        assertEquals("😀😀", HandwritingPages.cut("😀😀😀", 2));
        assertEquals("ab", HandwritingPages.cut("ab", 40));
    }

    @Test void 짝_없는_서로게이트와_U0000은_저장할_수_없다() {
        assertTrue(HandwritingWorker.storable("한글 😀 \t\n"));
        assertFalse(HandwritingWorker.storable("a\u0000b"));
        assertFalse(HandwritingWorker.storable("a" + '\ud800'));
        assertFalse(HandwritingWorker.storable('\udc00' + "a"));
    }

    @Test void 동시_수의_곱이_4를_넘으면_시작하지_않는다() {
        assertDoesNotThrow(() -> new HandwritingProperties(1, 1, 1800, 30, 256));
        assertDoesNotThrow(() -> new HandwritingProperties(2, 2, 1800, 30, 256));
        assertDoesNotThrow(() -> new HandwritingProperties(4, 1, 1800, 30, 256));
        assertThrows(IllegalArgumentException.class, () -> new HandwritingProperties(8, 4, 1800, 30, 256));
        assertThrows(IllegalArgumentException.class, () -> new HandwritingProperties(5, 1, 1800, 30, 256));
    }
}
