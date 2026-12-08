package com.example.capstone.conversion.worker;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.function.LongSupplier;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.conversion.service.ConversionWire;
import static com.example.capstone.conversion.SyntheticPdf.*;
import static org.junit.jupiter.api.Assertions.*;

/** 지어낸 글로 PDFBox가 만든 PDF만 쓴다. Docker 없이 돈다. */
class PdfTextConverterTest {
    static final ObjectMapper mapper = new ObjectMapper();
    final PdfTextConverter converter = new PdfTextConverter(mapper);
    final ConversionWire wire = new ConversionWire(mapper);

    ObjectNode request(byte[] bytes, int pages, String media) throws Exception {
        var request = mapper.createObjectNode().put("contractRevision", ConversionWire.REVISION).put("jobId", UUID.randomUUID().toString())
                .put("attemptId", UUID.randomUUID().toString()).put("ownerId", UUID.randomUUID().toString()).put("conversionRevision", 1);
        request.putObject("source").put("fileId", UUID.randomUUID().toString()).put("contentSha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))
                .put("mediaType", media).put("byteSize", bytes.length).put("pageCount", pages).put("objectRef", UUID.randomUUID().toString());
        request.putObject("limits").put("maxBytes", 31_457_280).put("maxPages", 60).put("timeoutSeconds", 5).put("maxCostMicrounits", 1000);
        return request;
    }

    JsonNode run(PdfTextConverter engine, List<String> pages) throws Exception {
        byte[] bytes = pdf(pages);
        var request = request(bytes, pages.size(), "application/pdf");
        byte[] raw = engine.convert(request, new ByteArrayInputStream(bytes));
        return wire.validate(raw, request, engine.engineRevision());
    }

    JsonNode run(List<String> pages) throws Exception { return run(converter, pages); }

    String failure(PdfTextConverter engine, byte[] bytes, int pages, String media) {
        try {
            engine.convert(request(bytes, pages, media), new ByteArrayInputStream(bytes));
        } catch (DocumentConverter.Failure failure) {
            return failure.code();
        } catch (Exception other) {
            return "OTHER:" + other;
        }
        return "none";
    }

    @Test void readsEveryPageSeparatelyAndKeepsPageNumbersInMappings() throws Exception {
        var result = run(List.of(lines(1, "alpha"), lines(1, "beta"), lines(1, "gamma")));
        String markdown = result.path("markdown").asString();
        assertEquals(3, result.path("pages").size());
        assertEquals(3, result.path("mappings").size());
        String[] tags = {"alpha", "beta", "gamma"};
        for (int i = 0; i < 3; i++) {
            assertEquals("converted", result.path("pages").get(i).path("status").asString());
            assertTrue(result.path("pages").get(i).path("errorCode").isNull());
            var mapping = result.path("mappings").get(i);
            assertEquals(i + 1, mapping.path("page").asInt());
            assertEquals("verified", mapping.path("status").asString());
            assertEquals("[0,0,1,1]", mapping.path("region").toString());
            assertEquals(mapping.path("quote").asString(), markdown.substring(mapping.path("startOffset").asInt(), mapping.path("endOffset").asInt()));
            assertTrue(mapping.path("quote").asString().contains("synthetic " + tags[i]));
        }
        assertEquals(markdown, String.join("\n\n", List.of(result.path("mappings").get(0).path("quote").asString(), result.path("mappings").get(1).path("quote").asString(), result.path("mappings").get(2).path("quote").asString())));
        assertEquals(0, result.path("costMicrounits").asInt());
        assertEquals(0, result.path("unknownRegions").size());
    }

    @Test void pageWithoutTextIsUnreadableAndHasNoMapping() throws Exception {
        var result = run(List.of(lines(1, "first"), "", lines(1, "third")));
        assertEquals("unreadable", result.path("pages").get(1).path("status").asString());
        assertEquals("NO_TEXT", result.path("pages").get(1).path("errorCode").asString());
        assertEquals(2, result.path("mappings").size());
        assertEquals(1, result.path("mappings").get(0).path("page").asInt());
        assertEquals(3, result.path("mappings").get(1).path("page").asInt());
        assertFalse(result.path("markdown").asString().contains("\n\n\n"));
    }

    @Test void averageBelowThresholdIsNoTextAndThresholdItselfPasses() throws Exception {
        for (var pages : List.of(List.of("", ""), List.of(solid(79), solid(79)), List.of(solid(200), "", "", ""))) {
            byte[] bytes = pdf(pages);
            assertEquals("NO_TEXT", failure(converter, bytes, pages.size(), "application/pdf"), pages.toString());
        }
        var result = run(List.of(solid(80), solid(80)));
        assertEquals(2, result.path("mappings").size());
    }

    @Test void imagesHaveNoTextLayer() throws Exception {
        byte[] bytes = pdf(List.of(lines(1, "x")));
        assertEquals("NO_TEXT", failure(converter, bytes, 1, "image/png"));
        assertEquals("NO_TEXT", failure(converter, bytes, 1, "image/jpeg"));
    }

    @Test void damagedEncryptedAndMismatchedSourcesFail() throws Exception {
        var permission = new AccessPermission();
        byte[] locked = pdf(List.of(lines(1, "x")), new StandardProtectionPolicy("owner", "user", permission));
        byte[] openable = pdf(List.of(lines(1, "x")), new StandardProtectionPolicy("owner", "", permission));
        assertEquals("CONVERSION_FAILED", failure(converter, locked, 1, "application/pdf"));
        assertEquals("CONVERSION_FAILED", failure(converter, openable, 1, "application/pdf"));
        assertEquals("CONVERSION_FAILED", failure(converter, "%PDF-1.7 this is not a document".getBytes(StandardCharsets.US_ASCII), 1, "application/pdf"));
        assertEquals("CONVERSION_FAILED", failure(converter, "plain text".getBytes(StandardCharsets.US_ASCII), 1, "application/pdf"));
        byte[] good = pdf(List.of(lines(1, "x"), lines(1, "y")));
        assertEquals("CONVERSION_FAILED", failure(converter, good, 3, "application/pdf"));
        var wrongSize = request(good, 2, "application/pdf");
        ((ObjectNode) wrongSize.path("source")).put("byteSize", good.length + 1);
        assertThrows(DocumentConverter.Failure.class, () -> converter.convert(wrongSize, new ByteArrayInputStream(good)));
    }

    @Test void pagesPastTheTextLimitFailAndEarlierOnesStay() throws Exception {
        var result = run(List.of(lines(80, "one"), lines(80, "two"), lines(80, "three"), lines(1, "four")));
        assertTrue(result.path("markdown").asString().length() <= 50_000);
        assertEquals("converted", result.path("pages").get(0).path("status").asString());
        assertEquals("converted", result.path("pages").get(1).path("status").asString());
        for (int i = 2; i < 4; i++) {
            assertEquals("failed", result.path("pages").get(i).path("status").asString());
            assertEquals("TEXT_LIMIT", result.path("pages").get(i).path("errorCode").asString());
        }
        assertEquals(2, result.path("mappings").size());
    }

    @Test void sixtyPagesAreReadAndSixtyOneFail() throws Exception {
        var sixty = new java.util.ArrayList<String>();
        for (int i = 0; i < 60; i++) sixty.add(lines(1, "page" + i));
        var result = run(sixty);
        assertEquals(60, result.path("pages").size());
        assertEquals("converted", result.path("pages").get(59).path("status").asString());
        sixty.add(lines(1, "extra"));
        assertEquals("CONVERSION_FAILED", failure(converter, pdf(sixty), 61, "application/pdf"));
    }

    @Test void aSinglePageOverTheLimitFailsTheFile() throws Exception {
        byte[] bytes = pdf(List.of(lines(200, "huge")));
        assertEquals("TEXT_LIMIT", failure(converter, bytes, 1, "application/pdf"));
    }

    @Test void pageWithTooManyGlyphsIsNotReadToTheEnd() throws Exception {
        var small = new PdfTextConverter(mapper, 150, System::nanoTime);
        var result = run(small, List.of(solid(100), solid(300), solid(100)));
        assertEquals("converted", result.path("pages").get(0).path("status").asString());
        assertEquals("TEXT_LIMIT", result.path("pages").get(1).path("errorCode").asString());
        assertEquals("TEXT_LIMIT", result.path("pages").get(2).path("errorCode").asString());
        assertEquals(1, result.path("mappings").size());
    }

    @Test void parsingStopsAfterTheDeadlineAndWhenInterrupted() throws Exception {
        LongSupplier jumping = new LongSupplier() {
            int calls;
            public long getAsLong() { return calls++ == 0 ? 0 : Long.MAX_VALUE / 2; }
        };
        byte[] bytes = pdf(List.of(lines(2, "slow")));
        assertEquals("TIMEOUT", failure(new PdfTextConverter(mapper, 100_000, jumping), bytes, 1, "application/pdf"));
        Thread.currentThread().interrupt();
        try {
            assertEquals("TIMEOUT", failure(converter, bytes, 1, "application/pdf"));
        } finally {
            Thread.interrupted();
        }
    }

    @Test void cleaningKeepsOnlyStorableNfcText() {
        String dirty = "a\u0000b\r\nc\rd‮\ud800e 가 ￿\n";
        String cleaned = PdfTextConverter.clean(dirty);
        assertEquals("ab\nc\nd‮e 가", cleaned);
        assertTrue(java.text.Normalizer.isNormalized(cleaned, java.text.Normalizer.Form.NFC));
        assertEquals(3, PdfTextConverter.visibleChars("a   b\n\tc"));
    }
}
