package com.example.capstone.conversion;

import java.io.ByteArrayOutputStream;
import java.util.List;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;

/** 테스트 안에서 PDFBox로 만드는 지어낸 PDF. 개인 PDF는 쓰지 않는다. */
public final class SyntheticPdf {
    private SyntheticPdf() { }

    /** 쪽마다 글(빈 문자열이면 글자 없는 쪽)을 줄 단위로 얹은 PDF. */
    public static byte[] pdf(List<String> pages) throws Exception { return pdf(pages, null); }

    public static byte[] pdf(List<String> pages, StandardProtectionPolicy protection) throws Exception {
        try (var document = new PDDocument(); var out = new ByteArrayOutputStream()) {
            var font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            for (String text : pages) {
                var page = new PDPage(PDRectangle.A4);
                document.addPage(page);
                if (text.isEmpty()) continue;
                try (var content = new PDPageContentStream(document, page)) {
                    content.beginText();
                    content.setFont(font, 3);
                    content.setLeading(3.6f);
                    content.newLineAtOffset(30, 820);
                    for (String line : text.split("\n")) { content.showText(line); content.newLine(); }
                    content.endText();
                }
            }
            if (protection != null) document.protect(protection);
            document.save(out);
            return out.toByteArray();
        }
    }

    /** 공백 없는 글자 수가 정확히 chars인 한 줄. */
    public static String solid(int chars) { return "x".repeat(chars); }

    /** 문장 하나(공백 포함 약 60자)를 줄마다 반복한 글. 줄 수 × 약 280자다. */
    public static String lines(int count, String tag) {
        var sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            if (i > 0) sb.append('\n');
            sb.append(("synthetic " + tag + " line " + i + " about cache invalidation and consistency. ").repeat(4).strip());
        }
        return sb.toString();
    }
}
