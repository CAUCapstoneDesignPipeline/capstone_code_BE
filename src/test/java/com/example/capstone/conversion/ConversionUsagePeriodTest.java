package com.example.capstone.conversion;

import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import com.example.capstone.conversion.config.ConversionProperties;
import com.example.capstone.conversion.service.ConversionUsageService;
import static org.junit.jupiter.api.Assertions.*;

/** 달(Asia/Seoul)의 경계와 필기 변환 설정의 허용 범위. DB 없이 돈다. */
class ConversionUsagePeriodTest {
    static LocalDate period(String instant) { return ConversionUsageService.periodOf(Instant.parse(instant)); }

    @Test void 달은_서울_기준_1일_0시에_바뀐다() {
        assertEquals(LocalDate.of(2026, 12, 1), period("2026-12-31T14:59:59.999Z"));
        assertEquals(LocalDate.of(2027, 1, 1), period("2026-12-31T15:00:00Z"));
        assertEquals(LocalDate.of(2026, 12, 1), period("2026-11-30T15:00:00Z"));
        assertEquals(LocalDate.of(2026, 11, 1), period("2026-11-30T14:59:59Z"));
        assertEquals(LocalDate.of(2026, 3, 1), period("2026-02-28T15:00:00Z"));
        assertEquals(LocalDate.of(2028, 3, 1), period("2028-02-29T15:00:00Z"), "윤년의 2월 29일은 아직 2월이 아니라 3월 1일 0시부터 3월이다");
        assertEquals(LocalDate.of(2028, 2, 1), period("2028-02-29T14:59:59Z"));
    }

    @Test void 다음_달_시작_시각은_서울_0시를_UTC로_적은_값이다() {
        assertEquals(Instant.parse("2026-12-31T15:00:00Z"), ConversionUsageService.resetAt(LocalDate.of(2026, 12, 1)));
        assertEquals(Instant.parse("2027-01-31T15:00:00Z"), ConversionUsageService.resetAt(LocalDate.of(2027, 1, 1)));
        assertEquals(Instant.parse("2027-02-28T15:00:00Z"), ConversionUsageService.resetAt(LocalDate.of(2027, 2, 1)));
        assertEquals(Instant.parse("2027-05-31T15:00:00Z"), ConversionUsageService.resetAt(LocalDate.of(2027, 5, 1)));
    }

    static ConversionProperties props(int limit, String provider, long budget, long cost) {
        return new ConversionProperties(false, null, null, 30, 120, false, 0, null, limit, provider, budget, cost);
    }

    @Test void 기본값은_한도_없음과_필기_변환_받지_않음이다() {
        var defaults = props(0, "", 0, 0);
        assertNull(defaults.externalProvider());
        assertFalse(defaults.handwritingBudgeted());
        assertNull(props(0, "  ", 0, 0).externalProvider());
        assertNull(props(0, null, 0, 0).externalProvider());
    }

    @Test void 식별자와_쪽당_비용과_예산이_모두_있어야_받는다() {
        assertTrue(props(0, "google", 10, 1).handwritingBudgeted());
        assertFalse(props(0, "google", 0, 1).handwritingBudgeted());
        assertFalse(props(0, "google", 10, 0).handwritingBudgeted());
        assertFalse(props(0, "", 10, 1).handwritingBudgeted());
        assertEquals("google", props(0, " google ", 10, 1).externalProvider());
    }

    @Test void 허용_범위를_벗어난_값은_거절한다() {
        assertDoesNotThrow(() -> props(100_000, "x".repeat(80), 0, 0));
        assertThrows(IllegalArgumentException.class, () -> props(100_001, "", 0, 0));
        assertThrows(IllegalArgumentException.class, () -> props(-1, "", 0, 0));
        assertThrows(IllegalArgumentException.class, () -> props(0, "x".repeat(81), 0, 0));
        assertThrows(IllegalArgumentException.class, () -> props(0, "", -1, 0));
        assertThrows(IllegalArgumentException.class, () -> props(0, "", 0, -1));
        assertDoesNotThrow(() -> props(0, "", ConversionProperties.MAX_MICROUNITS, ConversionProperties.MAX_MICROUNITS));
        assertThrows(IllegalArgumentException.class, () -> props(0, "", ConversionProperties.MAX_MICROUNITS + 1, 1));
        assertThrows(IllegalArgumentException.class, () -> props(0, "", 1, ConversionProperties.MAX_MICROUNITS + 1));
        // 한 달 예산 이하로만 오르는 지출에 쪽당 비용을 더해도 bigint를 넘지 않는다
        assertTrue(ConversionProperties.MAX_MICROUNITS + ConversionProperties.MAX_MICROUNITS < Long.MAX_VALUE);
    }
}
