package com.example.capstone.conversion.validation;

import java.awt.image.BufferedImage;
import java.util.Random;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 쪽 이미지를 상한(4MiB, 6,250,000픽셀, 한 변 8,192)에 맞추는 순서(rules.md "쪽 이미지와 AI 호출"). */
class PageRendererFitTest {
    static BufferedImage plain(int w, int h) { return new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB); }
    static BufferedImage noise(int w, int h) {
        var image = plain(w, h); var random = new Random(7);
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) image.setRGB(x, y, random.nextInt(0x1000000));
        return image;
    }

    @Test void 상한_안이면_그_크기의_PNG다() throws Exception {
        var out = PageRendererMain.fit(plain(1241, 1754), 2.0 / 3);
        assertEquals("image/png", out.type());
        assertEquals(1241, out.width());
        assertEquals(1754, out.height());
    }

    @Test void 픽셀은_상한_안인데_4MiB를_넘으면_같은_크기의_JPEG다() throws Exception {
        // 잡음 1000×1000은 PNG로 약 3MB를 넘고 JPEG 품질 90이면 그보다 작다. 크기를 조금 키워 PNG만 4MiB를 넘게 한다.
        var out = PageRendererMain.fit(noise(1300, 1300), 2.0 / 3);
        assertEquals("image/jpeg", out.type());
        assertEquals(1300, out.width());
        assertTrue(out.bytes().length <= PageRendererMain.MAX_BYTES);
    }

    @Test void 픽셀이나_변이_상한을_넘으면_비율을_지켜_가장_큰_크기로_줄인다() throws Exception {
        var out = PageRendererMain.fit(plain(3000, 3000), 0.5);
        assertTrue((long) out.width() * out.height() <= PageRendererMain.MAX_PIXELS);
        assertEquals(out.width(), out.height());
        assertTrue(out.width() >= 2490, "가장 큰 크기: " + out.width());
        var wide = PageRendererMain.fit(plain(9000, 400), 0.5);
        assertTrue(wide.width() <= PageRendererMain.MAX_SIDE);
        assertEquals(9000.0 / 400, (double) wide.width() / wide.height(), 0.1);
    }

    @Test void JPEG로도_넘으면_줄이고_하한에서도_넘으면_실패다() throws Exception {
        var out = PageRendererMain.fit(noise(2400, 2400), 2.0 / 3);
        assertTrue(out.bytes().length <= PageRendererMain.MAX_BYTES);
        assertTrue(out.width() < 2400 && out.width() >= 1600, "하한(3분의 2) 위에서 줄인다: " + out.width());
        assertThrows(PageRendererMain.DoesNotFit.class, () -> PageRendererMain.fit(noise(2400, 2400), 1.0));
    }

    @Test void 한_변이_16픽셀보다_작으면_보내지_않는다() {
        assertThrows(Exception.class, () -> PageRendererMain.fit(plain(4, 3), 0.5));
    }
}
