package com.example.capstone.conversion.validation;

import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSNumber;
import org.apache.pdfbox.io.RandomAccessReadBufferedFile;
import org.apache.pdfbox.pdfparser.PDFParser;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;

/**
 * 필기 변환의 쪽 하나를 이미지로 그리는 별도 프로세스(#238, docs #73). 믿을 수 없는 파일을 여는 일이라 BE 본 JVM에서 하지 않는다.
 * 힙 상한·시간 제한·환경 변수 비우기는 부모({@code PageRenderer})가 건다. 올릴 때의 검증기와 같은 jar에 들어가 같은 방식으로 배포된다.
 *
 * <pre>java -cp upload-validator.jar ...PageRendererMain &lt;원본&gt; &lt;mediaType&gt; &lt;쪽 번호&gt; &lt;출력 파일&gt;</pre>
 *
 * 상한에 맞추는 순서(rules.md "쪽 이미지와 AI 호출"):
 * <ol>
 *   <li>150DPI의 PNG로 그린다(이미지 원본은 원본 크기). 상한 안이면 그대로다.</li>
 *   <li>픽셀·변은 상한 안인데 4MiB를 넘으면 같은 크기의 JPEG(품질 90)다.</li>
 *   <li>그래도 넘거나 픽셀·변 상한을 넘을 때만 비율을 지켜 상한에 들어가는 가장 큰 크기로 줄이고 1·2를 다시 한다.</li>
 *   <li>하한(PDF 쪽은 150DPI 크기의 3분의 2, 곧 100DPI. 이미지 원본은 2분의 1)에서도 넘으면 실패다(종료 코드 4).</li>
 * </ol>
 * 성공하면 출력 파일(새로 만든다)에 이미지를 쓰고 표준 출력에 {@code OK <mediaType> <가로> <세로>}를 쓴다. 그 밖의 실패는 종료 코드 2다.
 */
public final class PageRendererMain {
    static final int DPI=150;
    static final long MAX_BYTES=4L*1024*1024;
    static final long MAX_PIXELS=6_250_000L;
    static final int MAX_SIDE=8192,MIN_SIDE=16;
    /** 원본 쪽 크기의 상한(올릴 때의 검증과 같은 25MP). 이보다 큰 쪽은 그리지 않는다. */
    private static final long SOURCE_PIXELS=25_000_000L;
    private static final int MAX_PAGES=60;
    private static final long MAX_SOURCE_BYTES=31_457_280L;
    private static final float JPEG_QUALITY=0.9f;
    static final class DoesNotFit extends Exception { DoesNotFit() { super(null,null,false,false); } }

    private PageRendererMain() { }

    public static void main(String[] args) {
        try {
            if(args.length!=4)throw new IOException();
            Path source=Path.of(args[0]),out=Path.of(args[3]);String type=args[1];int page=Integer.parseInt(args[2]);
            if(page<1 || page>MAX_PAGES || Files.size(source)<1 || Files.size(source)>MAX_SOURCE_BYTES)throw new IOException();
            ImageIO.setUseCache(false);
            Encoded encoded=switch(type) {
                case "application/pdf"->fit(pdf(source,page),2.0/3);
                case "image/png","image/jpeg"-> { if(page!=1)throw new IOException();yield fit(image(source),0.5); }
                default->throw new IOException();
            };
            Files.write(out,encoded.bytes(),StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);
            System.out.print("OK "+encoded.type()+" "+encoded.width()+" "+encoded.height());
            System.out.flush();
            System.exit(0);
        } catch(DoesNotFit tooLarge) { System.exit(4); }
        catch(Throwable failure) { System.exit(2); }
    }

    record Encoded(String type,byte[] bytes,int width,int height) { }

    private static BufferedImage pdf(Path source,int page) throws Exception {
        try(var input=new RandomAccessReadBufferedFile(source.toFile());var document=new PDFParser(input).parse(false)) {
            if(document.isEncrypted() || document.getNumberOfPages()<page || document.getNumberOfPages()>MAX_PAGES)throw new IOException();
            var cos=document.getPage(page-1).getCOSObject();COSBase rawUnit=inherited(cos,"UserUnit");
            double unit=rawUnit instanceof COSNumber n?n.floatValue():1;
            if(rawUnit!=null && !(rawUnit instanceof COSNumber))throw new IOException();
            if(!Double.isFinite(unit) || unit<=0 || unit>75000)throw new IOException();
            var box=document.getPage(page-1).getCropBox();
            double w=Math.ceil(box.getWidth()*unit*DPI/72),h=Math.ceil(box.getHeight()*unit*DPI/72);
            if(!Double.isFinite(w) || !Double.isFinite(h) || w<1 || h<1 || w*h>SOURCE_PIXELS/4.0*1.05)throw new IOException(); // 올릴 때 300DPI로 25MP 이하인 쪽이다. 올림 차이만 받고 fit이 줄인다
            return new PDFRenderer(document).renderImageWithDPI(page-1,(float)(DPI*unit),ImageType.RGB);
        }
    }

    private static COSBase inherited(COSDictionary page,String name) throws IOException {
        var seen=java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<COSDictionary,Boolean>());
        while(page!=null) {
            if(!seen.add(page))throw new IOException();
            COSBase found=page.getDictionaryObject(COSName.getPDFName(name));if(found!=null)return found;
            page=page.getDictionaryObject(COSName.PARENT) instanceof COSDictionary parent?parent:null;
        }
        return null;
    }

    private static BufferedImage image(Path source) throws Exception {
        try(var stream=ImageIO.createImageInputStream(source.toFile())) {
            var readers=ImageIO.getImageReaders(stream);if(!readers.hasNext())throw new IOException();var reader=readers.next();
            try {
                reader.setInput(stream,true,true);long w=reader.getWidth(0),h=reader.getHeight(0);
                if(w<1 || h<1 || w*h>SOURCE_PIXELS)throw new IOException();
                var decoded=reader.read(0);if(decoded==null)throw new IOException();
                if(decoded.getType()==BufferedImage.TYPE_INT_RGB)return decoded;
                // 투명도와 색 공간을 흰 바탕의 RGB로 맞춘다(JPEG로 바꿀 수 있게).
                var rgb=new BufferedImage(decoded.getWidth(),decoded.getHeight(),BufferedImage.TYPE_INT_RGB);var g=rgb.createGraphics();
                try { g.setColor(java.awt.Color.WHITE);g.fillRect(0,0,rgb.getWidth(),rgb.getHeight());g.drawImage(decoded,0,0,null); } finally { g.dispose(); }
                decoded.flush();return rgb;
            } finally { reader.dispose(); }
        }
    }

    /** 계약의 순서대로 상한에 맞춘다. floor는 시작 크기에 대한 하한 비율이다. */
    static Encoded fit(BufferedImage original,double floor) throws Exception {
        int w0=original.getWidth(),h0=original.getHeight();
        int minW=Math.max(1,(int)Math.ceil(w0*floor)),minH=Math.max(1,(int)Math.ceil(h0*floor));
        BufferedImage current=original;
        double scale=Math.min(1,Math.min(Math.sqrt((double)MAX_PIXELS/((double)w0*h0)),(double)MAX_SIDE/Math.max(w0,h0)));
        for(int round=0;round<12;round++) {
            if(scale<1) {
                int w=(int)Math.floor(w0*scale),h=(int)Math.floor(h0*scale);
                if(w<minW || h<minH) { w=minW;h=minH; }
                current=scaled(original,w,h);
            }
            int w=current.getWidth(),h=current.getHeight();
            if(w<MIN_SIDE || h<MIN_SIDE)throw new IOException();
            boolean withinPixels=(long)w*h<=MAX_PIXELS && w<=MAX_SIDE && h<=MAX_SIDE;
            boolean atFloor=w<=minW || h<=minH;
            if(withinPixels) {
                byte[] png=png(current);if(png.length<=MAX_BYTES)return new Encoded("image/png",png,w,h);
                byte[] jpeg=jpeg(current);if(jpeg.length<=MAX_BYTES)return new Encoded("image/jpeg",jpeg,w,h);
                if(atFloor)throw new DoesNotFit();
                // 바이트 수는 대략 픽셀 수에 비례한다. 상한에 들어갈 만큼 줄이되 한 번에 조금 더 줄여 되풀이를 줄인다.
                scale=Math.min(scale,1)*Math.sqrt((double)MAX_BYTES/jpeg.length)*0.95;
            } else {
                if(atFloor)throw new DoesNotFit();
                scale=Math.min(scale,Math.min(Math.sqrt((double)MAX_PIXELS/((double)w0*h0)),(double)MAX_SIDE/Math.max(w0,h0)));
            }
        }
        throw new DoesNotFit();
    }

    private static BufferedImage scaled(BufferedImage source,int w,int h) {
        var out=new BufferedImage(w,h,BufferedImage.TYPE_INT_RGB);var g=out.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(RenderingHints.KEY_RENDERING,RenderingHints.VALUE_RENDER_QUALITY);
            g.drawImage(source,0,0,w,h,null);
        } finally { g.dispose(); }
        return out;
    }

    private static byte[] png(BufferedImage image) throws IOException {
        var out=new ByteArrayOutputStream();if(!ImageIO.write(image,"png",out))throw new IOException();return out.toByteArray();
    }

    private static byte[] jpeg(BufferedImage image) throws IOException {
        var writer=ImageIO.getImageWritersByFormatName("jpeg").next();var out=new ByteArrayOutputStream();
        try(var stream=ImageIO.createImageOutputStream(out)) {
            writer.setOutput(stream);var param=writer.getDefaultWriteParam();param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);param.setCompressionQuality(JPEG_QUALITY);
            writer.write(null,new IIOImage(image,null,null),param);
        } finally { writer.dispose(); }
        return out.toByteArray();
    }
}
