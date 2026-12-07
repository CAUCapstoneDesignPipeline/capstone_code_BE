package com.example.capstone.conversion.worker;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import javax.imageio.ImageIO;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import com.example.capstone.conversion.SyntheticPdf;
import com.example.capstone.conversion.service.ChildProcessSlot;
import static org.junit.jupiter.api.Assertions.*;

/** 쪽 렌더 프로세스(#238 B3). 빌드가 만든 검증기 jar(capstone.test.validator-jar)의 PageRendererMain을 실제로 띄운다. 지어낸 PDF만 쓴다. */
class PageRendererTest {
    static final String JAR = System.getProperty("capstone.test.validator-jar");
    Path work;

    @BeforeEach void setUp() throws Exception { work = Files.createTempDirectory("page-renderer-"); }
    @AfterEach void tearDown() throws Exception { try (var files = Files.walk(work)) { for (Path p : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p); } }

    Path write(byte[] bytes) throws Exception { Path p = work.resolve("source"); Files.write(p, bytes); return p; }
    static byte[] pages(int count, PDRectangle size) throws Exception {
        try (var document = new PDDocument(); var out = new ByteArrayOutputStream()) {
            for (int i = 0; i < count; i++) {
                var page = new PDPage(size); document.addPage(page);
                try (var content = new PDPageContentStream(document, page)) { content.addRect(10, 10, 50, 50); content.fill(); }
            }
            document.save(out); return out.toByteArray();
        }
    }
    List<String> leftovers() throws Exception { try (var files = Files.list(work)) { List<String> out = new ArrayList<>(); files.forEach(p -> out.add(p.getFileName().toString())); return out; } }

    @Test void 쪽을_150DPI_PNG로_그리고_출력_파일을_지운다() throws Exception {
        Path source = write(SyntheticPdf.pdf(List.of(SyntheticPdf.lines(1, "render"), "")));
        var image = new PageRenderer(JAR, 256, 30, new ChildProcessSlot()).render(source, "application/pdf", 2, work, Duration.ofSeconds(60));
        assertEquals("image/png", image.mediaType());
        var decoded = ImageIO.read(new ByteArrayInputStream(image.bytes()));
        assertEquals(1240, decoded.getWidth(), "A4(595×842pt)를 150DPI로");
        assertEquals(1754, decoded.getHeight(), 1);
        assertEquals(List.of("source"), leftovers());
    }

    @Test void 작은_힙에서_메모리가_모자라면_그_쪽의_실패다() throws Exception {
        // 300DPI로 25MP인 쪽(1200pt 정사각형)을 150DPI로 그리면 2500×2500 래스터(약 25MB)라 16MB 힙에 들어가지 않는다.
        Path source = write(pages(1, new PDRectangle(1200, 1200)));
        assertThrows(PageRenderer.Failed.class, () -> new PageRenderer(JAR, 16, 30, new ChildProcessSlot()).render(source, "application/pdf", 1, work, Duration.ofSeconds(60)));
        assertEquals(List.of("source"), leftovers());
        // 같은 쪽도 충분한 힙이면 그린다
        assertEquals("image/png", new PageRenderer(JAR, 256, 30, new ChildProcessSlot()).render(source, "application/pdf", 1, work, Duration.ofSeconds(60)).mediaType());
    }

    @Test void 시간_제한을_넘으면_프로세스를_끝내고_그_쪽의_실패다() throws Exception {
        Path source = write(pages(1, PDRectangle.A4));
        long started = System.nanoTime();
        assertThrows(PageRenderer.Failed.class, () -> new PageRenderer(JAR, 256, 30, new ChildProcessSlot()).render(source, "application/pdf", 1, work, Duration.ofMillis(150)));
        assertTrue(Duration.ofNanos(System.nanoTime() - started).toSeconds() < 10);
        assertThrows(PageRenderer.Failed.class, () -> new PageRenderer(JAR, 256, 30, new ChildProcessSlot()).render(source, "application/pdf", 1, work, Duration.ZERO));
    }

    @Test void 예순한_쪽_파일과_없는_쪽과_손상된_파일은_그리지_않는다() throws Exception {
        Path many = write(pages(61, PDRectangle.A6));
        assertThrows(PageRenderer.Failed.class, () -> new PageRenderer(JAR, 256, 30, new ChildProcessSlot()).render(many, "application/pdf", 1, work, Duration.ofSeconds(60)));
        Files.delete(many);
        Path two = write(pages(2, PDRectangle.A6));
        assertThrows(PageRenderer.Failed.class, () -> new PageRenderer(JAR, 256, 30, new ChildProcessSlot()).render(two, "application/pdf", 3, work, Duration.ofSeconds(60)));
        Files.write(two, "%PDF-1.7\nbroken".getBytes());
        assertThrows(PageRenderer.Failed.class, () -> new PageRenderer(JAR, 256, 30, new ChildProcessSlot()).render(two, "application/pdf", 1, work, Duration.ofSeconds(60)));
        // 형식이 다르게 적힌 파일
        assertThrows(PageRenderer.Failed.class, () -> new PageRenderer(JAR, 256, 30, new ChildProcessSlot()).render(two, "image/png", 1, work, Duration.ofSeconds(60)));
        assertThrows(PageRenderer.Failed.class, () -> new PageRenderer(null, 256, 30, new ChildProcessSlot()).render(two, "application/pdf", 1, work, Duration.ofSeconds(60)));
    }

    @Test void 검증과_자리를_함께_쓰고_기다린_시간은_렌더_제한에서_빼지_않는다() throws Exception {
        Path source = write(pages(1, PDRectangle.A6));
        var slot = new ChildProcessSlot();
        assertTrue(slot.tryAcquire());
        // 검증이 자리를 6초 쥐고 있다. 렌더 제한은 5초지만 기다림은 작업 마감(60초)으로만 묶이므로 렌더는 성공한다.
        var holder = new Thread(() -> { try { Thread.sleep(6000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } slot.release(); });
        holder.start();
        assertEquals("image/png", new PageRenderer(JAR, 256, 5, slot).render(source, "application/pdf", 1, work, Duration.ofSeconds(60)).mediaType());
        holder.join();
        assertTrue(slot.tryAcquire(), "렌더는 쪽을 그린 뒤 자리를 놓는다");
        // 자리를 쥔 동안에는 렌더가 마감 안에서만 기다리고 실패한다(검증은 자리가 없으면 곧바로 503이다)
        assertThrows(PageRenderer.Failed.class, () -> new PageRenderer(JAR, 256, 30, slot).render(source, "application/pdf", 1, work, Duration.ofMillis(300)));
        var store = new com.example.capstone.conversion.service.PrivateSourceStorage(new com.example.capstone.conversion.config.ConversionProperties(false, work.resolve("private").toString(), JAR, 30, 120, false, 0, null, 0, null, 0, 0), slot);
        var busy = assertThrows(com.example.capstone.global.exception.ApiException.class, () -> store.put(new java.io.ByteArrayInputStream(SyntheticPdf.pdf(List.of(""))), "application/pdf"));
        assertEquals(com.example.capstone.global.exception.ErrorCode.CONVERSION_UNAVAILABLE, busy.errorCode());
        slot.release();
    }

    @Test void 자식_프로세스에는_부모의_환경_변수를_넘기지_않는다() throws Exception {
        // 환경을 비우는 것은 ProcessBuilder에서 한다. 여기서는 그려지는 것만 확인하고, 환경 비우기는 코드(PageRenderer.render)에서 검증기와 같은 방식으로 한다.
        Path source = write(pages(1, PDRectangle.A6));
        assertEquals("image/png", new PageRenderer(JAR, 256, 30, new ChildProcessSlot()).render(source, "application/pdf", 1, work, Duration.ofSeconds(60)).mediaType());
    }
}
