package com.example.capstone.conversion.worker;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;
import com.example.capstone.conversion.config.ConversionProperties;
import com.example.capstone.conversion.config.HandwritingProperties;
import com.example.capstone.conversion.service.ChildProcessSlot;
import com.example.capstone.conversion.validation.PageRendererMain;

/**
 * 필기 변환의 쪽 하나를 따로 띄운 JVM({@link PageRendererMain})에서 그린다. 올릴 때의 검증({@code PrivateSourceStorage.validate})과 같은 방식이다.
 * <ul>
 *   <li>자식에게는 원본 사본의 경로, 형식, 쪽 번호, 출력 파일 경로만 넘긴다. 환경 변수를 비우고 LANG만 둔다(DB·JWT·AI 토큰과 JVM 주입 옵션을 넘기지 않는다).</li>
 *   <li>힙 상한(-Xmx, 기본 256MiB)과 -XX:+ExitOnOutOfMemoryError, 시간 제한(기본 30초, 남은 마감이 더 짧으면 그만큼)을 건다. 넘으면 자식을 죽이고 그 쪽의 실패다.</li>
 *   <li>OOM·시간 초과·비정상 종료·형식이 틀린 출력은 모두 그 쪽의 실패다(fail closed). 표준 오류는 버린다.</li>
 *   <li>출력 이미지는 4MiB까지만 읽고, 머리 바이트가 알린 형식과 맞는지 본 뒤 곧바로 지운다.</li>
 *   <li>자식 JVM은 올릴 때의 검증과 합쳐 서버 전체에서 한 번에 하나다({@link ChildProcessSlot}). 메모리 상한은 Java 힙이고 OS의 RSS 상한이나 네트워크 차단이 아니다.</li>
 * </ul>
 */
@Component
public class PageRenderer {
    public static final long MAX_IMAGE_BYTES=4L*1024*1024;
    private final String validatorJar;
    private final int heapMb,seconds;
    private final ChildProcessSlot slot;

    @org.springframework.beans.factory.annotation.Autowired
    public PageRenderer(ConversionProperties config,HandwritingProperties handwriting,ChildProcessSlot slot) { this(config.validatorJar(),handwriting.renderHeapMb(),handwriting.renderSeconds(),slot); }
    /** 시험이 힙 상한을 설정 범위 밖(예: OOM을 일으킬 만큼 작게)으로 둘 때 쓴다. */
    PageRenderer(String validatorJar,int heapMb,int seconds,ChildProcessSlot slot) { this.validatorJar=validatorJar;this.heapMb=heapMb;this.seconds=seconds;this.slot=slot; }

    public record Image(String mediaType,byte[] bytes) {
        @Override public String toString() { return "PageImage[mediaType="+mediaType+", bytes="+bytes.length+"]"; }
    }
    /** 그 쪽을 그리지 못함. 작업의 쪽 결과는 failed·CONVERSION_FAILED다. */
    public static final class Failed extends Exception { public Failed() { super("Page render failed",null,false,false); } }

    /**
     * source(검증을 마친 원본, 읽기만 한다)의 page쪽을 그려 상한 안의 PNG나 JPEG를 돌려준다. remaining은 작업 마감까지 남은 시간이다.
     * 자식 JVM 자리(검증과 함께 쓴다)는 remaining 안에서 기다리고, 그 기다림은 렌더 제한(render-seconds)에서 빼지 않는다. 자리는 이 쪽을 그린 뒤 곧바로 놓는다.
     */
    public Image render(Path source,String mediaType,int page,Path work,Duration remaining) throws Failed,InterruptedException {
        if(remaining.toMillis()<=0 || validatorJar==null || validatorJar.isBlank())throw new Failed();
        long started=System.nanoTime();
        if(!slot.tryAcquire(remaining.toMillis()))throw new Failed();
        Path out=work.resolve(UUID.randomUUID()+".img");Process child=null;
        try {
            long left=Math.min(seconds*1000L,remaining.toMillis()-TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started));if(left<=0)throw new Failed();
            var builder=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),"-Xms16m","-Xmx"+heapMb+"m",
                    "-XX:+ExitOnOutOfMemoryError","-Djava.awt.headless=true","-cp",Path.of(validatorJar).toAbsolutePath().toString(),
                    PageRendererMain.class.getName(),source.toString(),mediaType,Integer.toString(page),out.toString());
            builder.environment().clear();builder.environment().put("LANG","C.UTF-8");
            builder.redirectError(ProcessBuilder.Redirect.DISCARD);
            child=builder.start();
            if(!child.waitFor(left,TimeUnit.MILLISECONDS))throw new Failed();
            byte[] status=child.getInputStream().readNBytes(128);
            if(child.exitValue()!=0 || status.length>=128)throw new Failed();
            String[] parts=new String(status,StandardCharsets.US_ASCII).split(" ");
            if(parts.length!=4 || !parts[0].equals("OK") || !(parts[1].equals("image/png") || parts[1].equals("image/jpeg")))throw new Failed();
            if(!Files.isRegularFile(out,LinkOption.NOFOLLOW_LINKS) || Files.size(out)<1 || Files.size(out)>MAX_IMAGE_BYTES)throw new Failed();
            byte[] bytes;
            try(var in=Files.newInputStream(out,LinkOption.NOFOLLOW_LINKS)) { bytes=in.readNBytes((int)MAX_IMAGE_BYTES+1); }
            if(bytes.length>MAX_IMAGE_BYTES || !matches(parts[1],bytes))throw new Failed();
            return new Image(parts[1],bytes);
        } catch(Failed|InterruptedException known) { throw known; }
        catch(Exception broken) { throw new Failed(); }
        finally {
            if(child!=null) {
                if(child.isAlive())child.destroyForcibly();
                try { child.waitFor(5,TimeUnit.SECONDS); } catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                try { child.getInputStream().close();child.getErrorStream().close();child.getOutputStream().close(); } catch(Exception ignored) { /* 닫기 실패는 결과를 바꾸지 않는다 */ }
            }
            try { Files.deleteIfExists(out); } catch(Exception ignored) { /* 작업이 끝나면 작업 폴더째 지운다 */ }
            slot.release();
        }
    }

    private static boolean matches(String type,byte[] bytes) {
        if(type.equals("image/png"))return bytes.length>=8 && Arrays.equals(Arrays.copyOf(bytes,8),new byte[]{(byte)137,80,78,71,13,10,26,10});
        return bytes.length>=3 && bytes[0]==(byte)0xFF && bytes[1]==(byte)0xD8 && bytes[2]==(byte)0xFF;
    }
}
