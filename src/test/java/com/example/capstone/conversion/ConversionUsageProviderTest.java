package com.example.capstone.conversion;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import com.example.capstone.conversion.config.ConversionProperties;
import com.example.capstone.conversion.service.ConversionService;
import com.example.capstone.conversion.service.ConversionUsageService;
import static org.junit.jupiter.api.Assertions.*;

/** externalProvider는 필기 변환을 실제로 받을 수 있는 설정일 때만 나간다(앱이 질문을 보인 뒤 503을 받지 않게). */
class ConversionUsageProviderTest {
    static ConversionUsageService usage(String provider, long budget, long cost, boolean converting) {
        var conversions = Mockito.mock(ConversionService.class);
        Mockito.when(conversions.configured()).thenReturn(converting);
        var config = new ConversionProperties(converting, null, null, 30, 120, false, 0, null, 0, provider, budget, cost);
        return new ConversionUsageService(null, config, null, null, null, conversions);
    }

    @Test void 모든_설정이_갖춰지면_식별자를_준다() { assertEquals("google", usage(" google ", 10, 3, true).externalProvider()); }
    @Test void 식별자가_비면_없다() { assertNull(usage("", 10, 3, true).externalProvider()); }
    @Test void 쪽당_비용이_없으면_없다() { assertNull(usage("google", 10, 0, true).externalProvider()); }
    @Test void 한_달_예산이_없으면_없다() { assertNull(usage("google", 0, 3, true).externalProvider()); }
    @Test void 변환이_꺼져_있으면_없다() { assertNull(usage("google", 10, 3, false).externalProvider()); }
}
