package com.example.capstone.conversion.config;

import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterProperties;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;
import com.example.capstone.global.exception.ErrorCode;
import com.example.capstone.global.response.ErrorResponse;

/**
 * multipart 본문을 풀기 전에 Content-Length로 크기를 거른다. multipart는 DispatcherServlet이 핸들러를 고르기 전에 임시 파일로 풀고,
 * spring.servlet.multipart의 30MB/31MB는 모든 경로에 걸린다. 그래서
 * <ul>
 *   <li>POST /api/source-files가 아닌 경로와, 업로드를 받을 수 없는 서버(변환 꺼짐)의 업로드는 이 기능 전의 요청 한도 11MB를 넘으면 413이다.
 *       길이를 미리 알 수 없는 본문(chunked)은 한도를 지킬 수 없어 411이다.</li>
 *   <li>업로드를 받는 서버의 POST /api/source-files만 31MB까지 받는다. 실제 풀기는 이 필터 뒤의 {@link UploadConcurrencyFilter} 안에서 일어난다.</li>
 * </ul>
 * 인증 필터 다음에 돌아 토큰이 없는 요청은 지금처럼 401이다. 인증 필터는 multipart 본문을 읽지 않는다.
 */
@Component
@Order(SecurityFilterProperties.DEFAULT_FILTER_ORDER + 1)
public class MultipartLimitFilter extends OncePerRequestFilter {
    private final ObjectProvider<UploadLimits> limits;
    private final ObjectMapper mapper;

    /** 웹 계층만 띄운 시험에는 저장소가 없어 UploadLimits가 없다. 그때는 업로드도 이 기능 전의 한도로 본다. */
    public MultipartLimitFilter(ObjectProvider<UploadLimits> limits,ObjectMapper mapper) { this.limits=limits;this.mapper=mapper; }

    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        String type=request.getContentType();
        return type==null || !type.toLowerCase(Locale.ROOT).startsWith("multipart/");
    }

    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain) throws ServletException,IOException {
        boolean upload="POST".equals(request.getMethod()) && "/api/source-files".equals(request.getRequestURI());
        UploadLimits current=limits.getIfAvailable();
        long limit=upload && current!=null?current.uploadRequestBytes():UploadLimits.LEGACY_REQUEST_BYTES;
        long length=request.getContentLengthLong();
        if(length<0 && limit<UploadLimits.REQUEST_BYTES) {
            reject(response,HttpServletResponse.SC_LENGTH_REQUIRED,ErrorResponse.of(ErrorCode.VALIDATION_FAILED,"요청 값이 올바르지 않습니다.",Map.of()));
            return;
        }
        if(length>limit) {
            reject(response,HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE,ErrorResponse.of(ErrorCode.UPLOAD_LIMIT_EXCEEDED,"파일 처리 한도를 초과했습니다.",Map.of()));
            return;
        }
        chain.doFilter(request,response);
    }

    private void reject(HttpServletResponse response,int status,ErrorResponse body) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        mapper.writeValue(response.getOutputStream(),body);
    }
}
