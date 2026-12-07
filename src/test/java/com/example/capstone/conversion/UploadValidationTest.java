package com.example.capstone.conversion;

import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import javax.imageio.ImageIO;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.cos.*;
import com.example.capstone.conversion.config.ConversionProperties;
import com.example.capstone.conversion.service.*;
import com.example.capstone.global.exception.*;
import static org.junit.jupiter.api.Assertions.*;

class UploadValidationTest {
    @TempDir Path root;
    PrivateSourceStorage storage() { return new PrivateSourceStorage(new ConversionProperties(false,root.resolve("private").toString(),System.getProperty("capstone.test.validator-jar"),5,120,false,0,null,0,null,0,0)); }
    static byte[] png() throws Exception { var bytes=new ByteArrayOutputStream();ImageIO.write(new BufferedImage(4,3,BufferedImage.TYPE_INT_RGB),"png",bytes);return bytes.toByteArray(); }
    static byte[] pdf(java.util.function.Consumer<PDDocument> setup) throws Exception { try(var pdf=new PDDocument();var bytes=new ByteArrayOutputStream()) { pdf.addPage(new PDPage());setup.accept(pdf);pdf.save(bytes);return bytes.toByteArray(); } }
    @Test void validatesActualPngJpegPdfWithPrivatePermissions() throws Exception {
        var store=storage();var p=store.put(new ByteArrayInputStream(png()),"image/png");assertEquals(1,p.pages());assertArrayEquals(png(),store.read(p.key(),p.hash(),p.bytes()));assertEquals("rw-------",java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(store.path(p.key()))));
        var jpeg=new ByteArrayOutputStream();ImageIO.write(new BufferedImage(3,2,BufferedImage.TYPE_INT_RGB),"jpeg",jpeg);assertEquals("image/jpeg",store.put(new ByteArrayInputStream(jpeg.toByteArray()),"image/jpeg").type());
        assertEquals(1,store.put(new ByteArrayInputStream(pdf(d->{})),"application/pdf").pages());
    }
    /**
     * 정확히 size바이트인 올바른 PNG. 덧붙이는 자리(보조 청크 npAD)를 넷으로 나눈다. 청크 하나의 한도(10,485,760바이트)는 그대로다.
     */
    static byte[] paddedPng(int size) throws Exception {
        byte[] small=png();int padding=size-small.length;var padded=new ByteArrayOutputStream(size);padded.write(small,0,small.length-12);
        var output=new DataOutputStream(padded);byte[] kind="npAD".getBytes(java.nio.charset.StandardCharsets.US_ASCII);var crc=new java.util.zip.CRC32();
        for(int chunk=0,left=padding-4*12;chunk<4;chunk++) { int n=chunk<3?left/4:left-3*(left/4);byte[] data=new byte[n];output.writeInt(n);output.write(kind);output.write(data);crc.reset();crc.update(kind);crc.update(data);output.writeInt((int)crc.getValue()); }
        padded.write(small,small.length-12,12);assertEquals(size,padded.size());return padded.toByteArray();
    }
    private void rejected(byte[] bytes,String media,ErrorCode expected) { assertEquals(expected,assertThrows(ApiException.class,()->storage().put(new ByteArrayInputStream(bytes),media)).errorCode()); }
    @Test void rejectsDeclaredMismatchDamagedBytesLimitsAndActivePdf() throws Exception {
        rejected(png(),"application/pdf",ErrorCode.UNSUPPORTED_FILE_TYPE);byte[] damaged=png();damaged[damaged.length-1]^=1;rejected(damaged,"image/png",ErrorCode.UNSUPPORTED_FILE_TYPE);
        rejected(new byte[31_457_281],"image/png",ErrorCode.UPLOAD_LIMIT_EXCEEDED);
        rejected(pdf(d->{for(int i=0;i<60;i++)d.addPage(new PDPage());}),"application/pdf",ErrorCode.UPLOAD_LIMIT_EXCEEDED);
        rejected(pdf(d->d.getPage(0).setMediaBox(new org.apache.pdfbox.pdmodel.common.PDRectangle(2000,2000))),"application/pdf",ErrorCode.UPLOAD_LIMIT_EXCEEDED);
        rejected(pdf(d->d.getPage(0).getCOSObject().setFloat(COSName.getPDFName("UserUnit"),100)),"application/pdf",ErrorCode.UPLOAD_LIMIT_EXCEEDED);
        rejected(pdf(d->d.getDocumentCatalog().getCOSObject().setString(COSName.getPDFName("JavaScript"),"forbidden")),"application/pdf",ErrorCode.UNSUPPORTED_FILE_TYPE);
        rejected(pdf(d->{COSArray box=new COSArray();box.add(COSInteger.get(100));box.add(COSInteger.ZERO);box.add(COSInteger.ZERO);box.add(COSInteger.get(100));d.getPage(0).getCOSObject().setItem(COSName.CROP_BOX,box);}),"application/pdf",ErrorCode.UNSUPPORTED_FILE_TYPE);
        try(var files=Files.list(root.resolve("private"))) { assertEquals(0,files.count()); }
    }
    @Test void childTimeoutAndHeapFailureLeaveNoFilesOrProcesses() throws Exception {
        for(String body:java.util.List.of("Thread.sleep(60000);","var allocations=new java.util.ArrayList<byte[]>();while(true)allocations.add(new byte[1024*1024]);")) {
            Path dir=Files.createTempDirectory(root,"child-");Path source=dir.resolve("Probe.java");Files.writeString(source,"public class Probe { public static void main(String[] args)throws Exception { java.nio.file.Files.writeString(java.nio.file.Path.of(args[0]+\".pid\"),Long.toString(ProcessHandle.current().pid()));"+body+"} }");
            int compiled=javax.tools.ToolProvider.getSystemJavaCompiler().run(null,null,null,"-d",dir.toString(),source.toString());assertEquals(0,compiled);
            Path jar=dir.resolve("probe.jar");var manifest=new java.util.jar.Manifest();manifest.getMainAttributes().putValue("Manifest-Version","1.0");manifest.getMainAttributes().putValue("Main-Class","Probe");
            try(var out=new java.util.jar.JarOutputStream(Files.newOutputStream(jar),manifest)) {out.putNextEntry(new java.util.jar.JarEntry("Probe.class"));out.write(Files.readAllBytes(dir.resolve("Probe.class")));out.closeEntry();}
            Path storage=dir.resolve("private");var store=new PrivateSourceStorage(new ConversionProperties(false,storage.toString(),jar.toString(),1,120,false,0,null,0,null,0,0));long start=System.nanoTime();
            assertEquals(body.contains("allocations")?ErrorCode.UPLOAD_LIMIT_EXCEEDED:ErrorCode.UNSUPPORTED_FILE_TYPE,assertThrows(ApiException.class,()->store.put(new ByteArrayInputStream(png()),"image/png")).errorCode());assertTrue(System.nanoTime()-start<java.util.concurrent.TimeUnit.SECONDS.toNanos(8));
            try(var files=Files.list(storage)) { for(Path path:files.toList()) { assertTrue(path.toString().endsWith(".pid"));long pid=Long.parseLong(Files.readString(path));assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));Files.delete(path); } }
        }
    }
    @Test void exactBytePageAndPixelLimitsAndInheritedGeometry() throws Exception {
        byte[] small=png();var crc=new java.util.zip.CRC32();
        var store=storage();assertEquals(31_457_280,store.put(new ByteArrayInputStream(paddedPng(31_457_280)),"image/png").bytes());
        assertEquals(1,store.put(new ByteArrayInputStream(pdf(d->d.getPage(0).setMediaBox(new org.apache.pdfbox.pdmodel.common.PDRectangle(1200,1200)))),"application/pdf").pages());
        assertEquals(60,store.put(new ByteArrayInputStream(pdf(d->{d.getPage(0).setMediaBox(new org.apache.pdfbox.pdmodel.common.PDRectangle(10,10));for(int i=1;i<60;i++)d.addPage(new PDPage(new org.apache.pdfbox.pdmodel.common.PDRectangle(10,10)));})),"application/pdf").pages());
        byte[] giant=small.clone();java.nio.ByteBuffer.wrap(giant,16,8).putInt(5001).putInt(5000);crc.reset();crc.update(giant,12,17);java.nio.ByteBuffer.wrap(giant,29,4).putInt((int)crc.getValue());rejected(giant,"image/png",ErrorCode.UPLOAD_LIMIT_EXCEEDED);
        rejected(pdf(d->d.getPage(0).getCOSObject().removeItem(COSName.MEDIA_BOX)),"application/pdf",ErrorCode.UNSUPPORTED_FILE_TYPE);
        rejected(pdf(d->{try{d.protect(new org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy("owner","user",new org.apache.pdfbox.pdmodel.encryption.AccessPermission()));}catch(Exception e){throw new IllegalStateException(e);}}),"application/pdf",ErrorCode.UNSUPPORTED_FILE_TYPE);
    }
    /**
     * 쪽 크기 검사는 300DPI 기준이고 그려 보는 것은 72DPI다. 300DPI로 25MP 바로 아래(960×1440pt=4000×6000)인 큰 쪽 60장이
     * 운영과 같은 -Xmx256m 자식에서 통과한다(300DPI로 그리던 때는 두 번째 쪽에서 힙이 모자랐다). 25MP를 넘는 쪽은 그대로 거부한다.
     */
    @Test void sixtyLargestAllowedPagesPassWithinHeapAndOversizedPagesStillFail() throws Exception {
        var store=new PrivateSourceStorage(new ConversionProperties(false,root.resolve("private").toString(),System.getProperty("capstone.test.validator-jar"),30,120,false,0,null,0,null,0,0));
        var large=new org.apache.pdfbox.pdmodel.common.PDRectangle(960,1440);
        assertEquals(60,store.put(new ByteArrayInputStream(pdf(d->{d.getPage(0).setMediaBox(large);for(int i=1;i<60;i++)d.addPage(new PDPage(large));})),"application/pdf").pages());
        // 1000×1440pt는 300DPI로 4167×6000px라 25MP를 넘는다. 둘째 쪽의 MediaBox와 첫 쪽의 CropBox를 따로 본다.
        var over=new org.apache.pdfbox.pdmodel.common.PDRectangle(1000,1440);
        rejected(pdf(d->{d.getPage(0).setMediaBox(large);d.addPage(new PDPage(over));}),"application/pdf",ErrorCode.UPLOAD_LIMIT_EXCEEDED);
        rejected(pdf(d->{d.getPage(0).setMediaBox(large);d.getPage(0).getCOSObject().setItem(COSName.CROP_BOX,over.getCOSArray());}),"application/pdf",ErrorCode.UPLOAD_LIMIT_EXCEEDED);
    }
    /** 쪽마다 글과 작은 이미지가 든 60쪽은 통과한다. */
    @Test void sixtyPagesWithTextAndImagesPass() throws Exception {
        var store=new PrivateSourceStorage(new ConversionProperties(false,root.resolve("private").toString(),System.getProperty("capstone.test.validator-jar"),30,120,false,0,null,0,null,0,0));
        byte[] bytes=pdf(d->{try{
            d.removePage(0);var font=new org.apache.pdfbox.pdmodel.font.PDType1Font(org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA);
            var picture=new BufferedImage(200,150,BufferedImage.TYPE_INT_RGB);var g=picture.createGraphics();g.setColor(java.awt.Color.ORANGE);g.fillOval(10,10,180,130);g.dispose();
            var image=org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory.createFromImage(d,picture);
            for(int i=0;i<60;i++) { var page=new PDPage();d.addPage(page);
                try(var content=new PDPageContentStream(d,page)) { content.beginText();content.setFont(font,11);content.newLineAtOffset(72,720);
                    for(int line=0;line<30;line++) { content.showText("Page "+(i+1)+" line "+line+": synthetic lecture notes about caches.");content.newLineAtOffset(0,-14); }
                    content.endText();content.drawImage(image,72,120,200,150); } }
        }catch(Exception e){throw new IllegalStateException(e);}});
        assertEquals(60,store.put(new ByteArrayInputStream(bytes),"application/pdf").pages());
    }
    /**
     * 쪽마다 큰 이미지가 든 스캔형 60쪽은 지금 거부된다. 풀린 stream의 합계 상한(128MiB) 때문이다. 이 상한은 이번에 풀지 않았다.
     * 쪽마다 1240×1754 RGB(A4 150DPI, 풀면 약 6.5MB)라 20쪽 남짓에서 합계를 넘는다. 파일 자체는 압축되어 작다.
     */
    @Test void scannedSixtyPagesOverTheExpandedStreamTotalAreRejected() throws Exception {
        var store=new PrivateSourceStorage(new ConversionProperties(false,root.resolve("private").toString(),System.getProperty("capstone.test.validator-jar"),30,120,false,0,null,0,null,0,0));
        byte[] bytes=pdf(d->{try{
            d.removePage(0);var scan=new BufferedImage(1240,1754,BufferedImage.TYPE_INT_RGB);
            for(int i=0;i<60;i++) { var g=scan.createGraphics();g.setColor(new java.awt.Color(250,250,245-i));g.fillRect(0,0,1240,1754);g.dispose();
                var image=org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory.createFromImage(d,scan);var page=new PDPage();d.addPage(page);
                try(var content=new PDPageContentStream(d,page)) { content.drawImage(image,0,0,612,792); } }
        }catch(Exception e){throw new IllegalStateException(e);}});
        assertTrue(bytes.length<PrivateSourceStorage.MAX_BYTES);
        assertEquals(ErrorCode.UPLOAD_LIMIT_EXCEEDED,assertThrows(ApiException.class,()->store.put(new ByteArrayInputStream(bytes),"application/pdf")).errorCode());
    }
    /** 내려받기 스트림은 크기와 해시를 확인한 뒤에만 열리고, 바뀐 파일은 503이다. */
    @Test void openVerifiesSizeAndHashBeforeStreaming() throws Exception {
        var store=storage();byte[] original=pdf(d->{});var stored=store.put(new ByteArrayInputStream(original),"application/pdf");
        try(var in=store.open(stored.key(),stored.hash(),stored.bytes())) { assertArrayEquals(original,in.readAllBytes()); }
        assertEquals(ErrorCode.CONVERSION_UNAVAILABLE,assertThrows(ApiException.class,()->store.open(stored.key(),stored.hash(),stored.bytes()+1)).errorCode());
        assertEquals(ErrorCode.CONVERSION_UNAVAILABLE,assertThrows(ApiException.class,()->store.open(stored.key(),"0".repeat(64),stored.bytes())).errorCode());
        Path file=store.path(stored.key());byte[] changed=original.clone();changed[changed.length/2]^=1;Files.write(file,changed);
        assertEquals(ErrorCode.CONVERSION_UNAVAILABLE,assertThrows(ApiException.class,()->store.open(stored.key(),stored.hash(),stored.bytes())).errorCode());
        assertEquals(ErrorCode.CONVERSION_UNAVAILABLE,assertThrows(ApiException.class,()->store.open(UUID.randomUUID(),stored.hash(),stored.bytes())).errorCode());
    }
    @Test void rejectsOversizedNestedFormInlineImageBeforeRendering() throws Exception {
        byte[] bytes=pdf(d->{try{
            var form=new org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject(d);form.setBBox(new org.apache.pdfbox.pdmodel.common.PDRectangle(10,10));
            try(var out=form.getCOSObject().createOutputStream()){out.write("BI /W 5001 /H 5000 /CS /RGB /BPC 8 ID x EI".getBytes(java.nio.charset.StandardCharsets.US_ASCII));}
            d.getPage(0).setResources(new PDResources());d.getPage(0).getResources().put(COSName.getPDFName("Nested"),form);
        }catch(Exception e){throw new IllegalStateException(e);}});
        rejected(bytes,"application/pdf",ErrorCode.UPLOAD_LIMIT_EXCEEDED);
    }

}
