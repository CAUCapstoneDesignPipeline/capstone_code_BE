package com.example.capstone.conversion.controller;

import java.util.UUID;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.http.*;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import tools.jackson.databind.JsonNode;
import org.springframework.core.io.InputStreamResource;
import com.example.capstone.conversion.config.UploadLimits;
import com.example.capstone.conversion.dto.response.ConversionUsageResponse;
import com.example.capstone.conversion.service.*;

@RestController
@SecurityRequirement(name="bearerAuth")
public class ConversionController {
    private final ConversionService service;private final ConversionCleanup cleanup;private final UploadLimits limits;private final ConversionUsageService usage;
    public ConversionController(ConversionService service,ConversionCleanup cleanup,UploadLimits limits,ConversionUsageService usage) { this.service=service;this.cleanup=cleanup;this.limits=limits;this.usage=usage; }
    private UUID user(Jwt jwt) { return UUID.fromString(jwt.getSubject()); }
    @PostMapping(value="/api/source-files",consumes="multipart/form-data")
    @ResponseStatus(HttpStatus.CREATED)
    public ResponseEntity<JsonNode> upload(@AuthenticationPrincipal Jwt jwt,MultipartHttpServletRequest request) throws Exception {
        if(request.getMultiFileMap().size()!=1 || !request.getMultiFileMap().containsKey("file") || request.getMultiFileMap().get("file").size()!=1 || !request.getParameterMap().isEmpty())throw ConversionErrors.invalid();
        var parts=request.getParts();if(!parts.isEmpty() && (parts.size()!=1 || parts.stream().anyMatch(p->!p.getName().equals("file"))))throw ConversionErrors.invalid();
        var file=request.getFile("file");if(file==null)throw ConversionErrors.invalid();if(file.getSize()>limits.uploadFileBytes())throw ConversionErrors.limit();
        try(var input=file.getInputStream()) { return ResponseEntity.status(201).cacheControl(CacheControl.noStore()).body(service.upload(user(jwt),input,file.getContentType())); }
    }
    /** 확인을 마친 파일을 흘려 보낸다. 파일 전체를 byte[]로 읽지 않으므로 동시 내려받기가 힙을 채우지 않는다. */
    @GetMapping("/api/source-files/{fileId}") public ResponseEntity<InputStreamResource> download(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID fileId) {
        var value=service.download(user(jwt),fileId);String suffix=switch(value.media()){case "image/png"->"png";case "image/jpeg"->"jpg";default->"pdf";};
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=\"source."+suffix+"\"").header("X-Content-Type-Options","nosniff").contentType(MediaType.APPLICATION_OCTET_STREAM).contentLength(value.size()).body(new InputStreamResource(value.content()));
    }
    @DeleteMapping("/api/source-files/{fileId}") @ResponseStatus(HttpStatus.NO_CONTENT)
    public ResponseEntity<Void> deleteSource(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID fileId) { service.deleteSource(user(jwt),fileId);cleanup.deletePending();return ResponseEntity.noContent().build(); }
    @PostMapping("/api/conversions") @ResponseStatus(HttpStatus.ACCEPTED)
    public ResponseEntity<JsonNode> start(@AuthenticationPrincipal Jwt jwt,@RequestBody JsonNode request) { return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(service.start(user(jwt),request)); }
    /** 이번 달 필기 변환 쪽 수. 필기 변환(convert_handwriting)이 이 계정에 꺼져 있으면 404다. */
    @Operation(summary = "이번 달 필기 변환 쪽 수", description = "이 계정이 이번 달 필기 변환으로 쓴 쪽 수(usedPages)와 진행 중인 작업이 잡아 둔 쪽 수(pendingPages), 한도(limitPages, 0이면 없음), "
            + "달이 바뀌는 시각(resetAt, Asia/Seoul 기준 매달 1일 00:00)을 줍니다. 답하기 전에 이 계정의 마감 지난 변환 작업을 끝내고 잡아 둔 쪽을 돌려줍니다. "
            + "externalProvider는 서버 설정에 외부 모델 회사 식별자가 있을 때만 옵니다. 필기 변환(convert_handwriting)이 이 계정에 꺼져 있으면 404입니다.")
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "이번 달 사용량과 한도"),
        @ApiResponse(responseCode = "401", description = "UNAUTHENTICATED: 액세스 토큰이 없거나 만료되었습니다."),
        @ApiResponse(responseCode = "404", description = "NOT_FOUND: 필기 변환이 이 계정에 꺼져 있습니다.")
    })
    @GetMapping("/api/conversion-usage") public ResponseEntity<ConversionUsageResponse> usage(@AuthenticationPrincipal Jwt jwt) { return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(usage.current(user(jwt))); }
    @GetMapping("/api/conversions/{conversionId}") public JsonNode get(@AuthenticationPrincipal Jwt jwt,@PathVariable("conversionId") UUID id) { return service.get(user(jwt),id); }
    @DeleteMapping("/api/conversions/{conversionId}") @ResponseStatus(HttpStatus.NO_CONTENT)
    public ResponseEntity<Void> cancel(@AuthenticationPrincipal Jwt jwt,@PathVariable("conversionId") UUID id) { service.cancel(user(jwt),id);return ResponseEntity.noContent().build(); }
    @GetMapping("/api/conversions/{conversionId}/result") public JsonNode result(@AuthenticationPrincipal Jwt jwt,@PathVariable("conversionId") UUID id) { return service.result(user(jwt),id); }
    @PostMapping("/api/conversions/{conversionId}/confirm") @ResponseStatus(HttpStatus.CREATED)
    public ResponseEntity<JsonNode> confirm(@AuthenticationPrincipal Jwt jwt,@PathVariable("conversionId") UUID id,@RequestBody JsonNode request) { return ResponseEntity.status(201).cacheControl(CacheControl.noStore()).body(service.confirm(user(jwt),id,request)); }
}
