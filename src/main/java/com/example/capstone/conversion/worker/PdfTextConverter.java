package com.example.capstone.conversion.worker;

import java.io.IOException;
import java.io.InputStream;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.client.AiResponseValidator;

/**
 * 글자 층이 있는 PDF에서 쪽마다 따로 글을 뽑는 변환 엔진. 외부 서비스를 부르지 않아 비용은 0이다.
 * 손글씨·스캔본의 글자 인식은 하지 않는다. 글자가 없는 파일은 NO_TEXT로 실패한다.
 * conversion.enabled가 꺼진 서버에는 등록되지 않는다.
 */
@Component
@ConditionalOnProperty(prefix = "capstone.conversion", name = "enabled", havingValue = "true")
public class PdfTextConverter implements DocumentConverter {
    public static final String ENGINE_REVISION = "pdf-text-pdfbox-1";
    /** 공백을 뺀 글자 수의 쪽당 평균이 이보다 작으면 글자를 읽을 수 없는 파일로 본다. */
    static final int MIN_AVERAGE_CHARS = 80;
    static final int MAX_MARKDOWN_CHARS = 50_000;
    static final int MAX_PAGES = 60;
    static final int MAX_BYTES = 31_457_280;
    /** 한 쪽의 글자 위치 수 상한. 한도 안에 들어올 수 없는 쪽을 끝까지 읽지 않는다. */
    static final int MAX_GLYPHS_PER_PAGE = 100_000;
    private static final String SEPARATOR = "\n\n";

    private final ObjectMapper mapper;
    private final int maxGlyphsPerPage;
    private final LongSupplier nanoClock;

    @Autowired
    public PdfTextConverter(ObjectMapper mapper) { this(mapper, MAX_GLYPHS_PER_PAGE, System::nanoTime); }

    PdfTextConverter(ObjectMapper mapper, int maxGlyphsPerPage, LongSupplier nanoClock) {
        this.mapper = mapper;
        this.maxGlyphsPerPage = maxGlyphsPerPage;
        this.nanoClock = nanoClock;
    }

    @Override public String engineRevision() { return ENGINE_REVISION; }

    @Override
    public byte[] convert(JsonNode request, InputStream privateSource) throws Exception {
        JsonNode source = request.path("source");
        // PNG·JPEG에는 글자 층이 없다.
        if (!"application/pdf".equals(source.path("mediaType").asString())) throw new Failure("NO_TEXT");
        byte[] bytes = privateSource.readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES || bytes.length != source.path("byteSize").asLong() || !startsWithPdfHeader(bytes)) throw new Failure("CONVERSION_FAILED");
        long seconds = Math.max(1, Math.min(120, request.path("limits").path("timeoutSeconds").asInt(120)));
        long deadline = nanoClock.getAsLong() + seconds * 1_000_000_000L;

        List<Page> pages;
        try (PDDocument document = Loader.loadPDF(bytes)) {
            if (document.isEncrypted()) throw new Failure("CONVERSION_FAILED");
            int count = document.getNumberOfPages();
            if (count < 1 || count > MAX_PAGES || count != source.path("pageCount").asInt()) throw new Failure("CONVERSION_FAILED");
            pages = read(document, count, deadline);
        } catch (Failure failure) {
            throw failure;
        } catch (IOException | RuntimeException broken) {
            if (Thread.currentThread().isInterrupted()) throw new Failure("TIMEOUT");
            throw new Failure("CONVERSION_FAILED");
        }
        return result(request, pages);
    }

    private static boolean startsWithPdfHeader(byte[] bytes) {
        return bytes.length >= 5 && bytes[0] == '%' && bytes[1] == 'P' && bytes[2] == 'D' && bytes[3] == 'F' && bytes[4] == '-';
    }

    private enum State { TEXT, BLANK, LIMIT }

    private record Page(int number, State state, String text) { }

    /** 쪽 순서대로 읽는다. 변환 결과 한도를 넘기 시작한 쪽부터는 읽지 않고 TEXT_LIMIT으로 둔다. */
    private List<Page> read(PDDocument document, int count, long deadline) throws Failure, IOException {
        List<Page> pages = new ArrayList<>(count);
        int used = 0;
        long visible = 0;
        boolean limited = false, anyText = false;
        for (int number = 1; number <= count; number++) {
            if (limited) { pages.add(new Page(number, State.LIMIT, null)); continue; }
            String text = extract(document, number, deadline);
            if (text == null) { limited = true; pages.add(new Page(number, State.LIMIT, null)); continue; }
            long chars = visibleChars(text);
            visible += chars;
            if (chars == 0) { pages.add(new Page(number, State.BLANK, null)); continue; }
            int add = text.codePointCount(0, text.length()) + (anyText ? SEPARATOR.length() : 0);
            if (used + add > MAX_MARKDOWN_CHARS) { limited = true; pages.add(new Page(number, State.LIMIT, null)); continue; }
            used += add;
            anyText = true;
            pages.add(new Page(number, State.TEXT, text));
        }
        // 한도로 읽기를 멈춘 파일은 이미 글이 충분히 많아 평균을 따지지 않는다.
        if (!limited && visible < (long) MIN_AVERAGE_CHARS * count) throw new Failure("NO_TEXT");
        if (!anyText) throw new Failure(limited ? "TEXT_LIMIT" : "NO_TEXT");
        return pages;
    }

    /** 한 쪽의 글. 한 쪽이 한도에 들어올 수 없을 만큼 크면 null이다. */
    private String extract(PDDocument document, int number, long deadline) throws Failure, IOException {
        Guard stripper = new Guard(maxGlyphsPerPage, nanoClock, deadline);
        stripper.setLineSeparator("\n");
        stripper.setStartPage(number);
        stripper.setEndPage(number);
        String raw;
        try {
            raw = stripper.getText(document);
        } catch (RuntimeException | IOException failure) {
            if (stripper.timedOut) throw new Failure("TIMEOUT");
            if (stripper.overflow) return null;
            throw failure;
        }
        if (stripper.timedOut) throw new Failure("TIMEOUT");
        if (stripper.overflow) return null;
        String text = clean(raw);
        return text.codePointCount(0, text.length()) > MAX_MARKDOWN_CHARS ? null : text;
    }

    /** 줄바꿈을 \n으로 맞추고, JSON·DB에 담을 수 없는 제어 문자와 짝 없는 서로게이트를 없앤 뒤 NFC로 정규화한다. */
    static String clean(String raw) {
        StringBuilder sb = new StringBuilder(raw.length());
        String text = raw.replace("\r\n", "\n").replace('\r', '\n');
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (cp >= 0xD800 && cp <= 0xDFFF) continue;
            if (cp == 0xFFFE || cp == 0xFFFF || cp == ' ' || cp == ' ') continue;
            if (Character.getType(cp) == Character.CONTROL && cp != '\n' && cp != '\t') continue;
            sb.appendCodePoint(cp);
        }
        return Normalizer.normalize(sb.toString(), Normalizer.Form.NFC).strip();
    }

    static long visibleChars(String text) {
        return text.codePoints().filter(cp -> !Character.isWhitespace(cp) && !Character.isSpaceChar(cp)).count();
    }

    private byte[] result(JsonNode request, List<Page> pages) {
        StringBuilder markdown = new StringBuilder();
        ObjectNode out = mapper.createObjectNode();
        var pageList = mapper.createArrayNode();
        var mappings = mapper.createArrayNode();
        for (Page page : pages) {
            ObjectNode row = pageList.addObject().put("page", page.number());
            switch (page.state()) {
                case TEXT -> {
                    if (!markdown.isEmpty()) markdown.append(SEPARATOR);
                    int start = markdown.length();
                    markdown.append(page.text());
                    ObjectNode mapping = mappings.addObject().put("page", page.number()).put("startOffset", start).put("endOffset", markdown.length()).put("quote", page.text()).put("status", "verified");
                    mapping.putArray("region").add(0).add(0).add(1).add(1);
                    row.put("status", "converted").putNull("errorCode");
                }
                case BLANK -> row.put("status", "unreadable").put("errorCode", "NO_TEXT");
                case LIMIT -> row.put("status", "failed").put("errorCode", "TEXT_LIMIT");
            }
        }
        String body = markdown.toString();
        for (String key : List.of("contractRevision", "jobId", "attemptId", "ownerId", "conversionRevision")) out.set(key, request.path(key));
        out.put("sourceSha256", request.path("source").path("contentSha256").asString()).put("resultRevision", 1).put("engineRevision", ENGINE_REVISION)
                .put("markdown", body).put("markdownSha256", AiResponseValidator.hash(body));
        out.set("pages", pageList);
        out.set("mappings", mappings);
        out.putArray("unknownRegions");
        out.put("costMicrounits", 0);
        return mapper.writeValueAsBytes(out);
    }

    /** 글자 위치마다 중단 요청·마감·개수 상한을 본다. 쪽 하나를 끝없이 읽는 파일이 작업 스레드를 붙잡지 못하게 한다. */
    private static final class Guard extends PDFTextStripper {
        private final int max;
        private final LongSupplier clock;
        private final long deadline;
        private int glyphs;
        boolean overflow, timedOut;

        Guard(int max, LongSupplier clock, long deadline) { this.max = max; this.clock = clock; this.deadline = deadline; }

        @Override
        protected void processTextPosition(TextPosition text) {
            if (Thread.currentThread().isInterrupted() || clock.getAsLong() > deadline) { timedOut = true; throw new Stop(); }
            if (++glyphs > max) { overflow = true; throw new Stop(); }
            super.processTextPosition(text);
        }
    }

    private static final class Stop extends RuntimeException {
        Stop() { super("Conversion stopped", null, false, false); }
    }
}
