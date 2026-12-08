package com.example.capstone.note;

import java.io.IOException;
import java.io.OutputStream;
import java.util.List;
import java.util.UUID;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import com.example.capstone.global.exception.ResponseAbortedException;
import com.example.capstone.note.service.NoteExportService;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 내보내기를 쓰는 도중에 실패하면 잘린 zip을 성공 응답으로 끝내지 않는다. 쓰는 쪽을 모의 객체로 바꿔 실패를 낸다. */
@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class AccountExportFailureIntegrationTest extends ApiIntegrationSupport {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    @MockitoBean NoteExportService export;

    @Test
    void 아무것도_보내기_전에_실패하면_보통의_500이고_zip_헤더가_남지_않는다() throws Exception {
        when(export.plan(any(UUID.class), eq(false))).thenReturn(List.of());
        doThrow(new IOException("synthetic")).when(export).writeZip(any(UUID.class), anyList(), any(OutputStream.class));
        call("GET", "/api/account/export", null).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error.code").value("INTERNAL"))
                .andExpect(header().doesNotExist("Content-Disposition"));
    }

    @Test
    void 일부를_보낸_뒤_실패하면_오류를_덧붙이지_않고_컨테이너로_넘겨_연결을_끊는다() throws Exception {
        when(export.plan(any(UUID.class), eq(false))).thenReturn(List.of());
        doAnswer(invocation -> {
            OutputStream out = invocation.getArgument(2);
            out.write(new byte[] {'P', 'K', 3, 4});
            out.flush();
            throw new IllegalStateException("synthetic");
        }).when(export).writeZip(any(UUID.class), anyList(), any(OutputStream.class));
        // 처리되지 않은 예외로 서블릿 밖까지 나가야 컨테이너가 응답을 마무리하지 않고 연결을 닫는다.
        assertThatThrownBy(() -> call("GET", "/api/account/export", null))
                .isInstanceOf(ServletException.class).hasCauseInstanceOf(ResponseAbortedException.class);
    }

    @Test
    void 경로를_정하다_실패하면_헤더를_쓰기_전이라_보통의_오류_응답이다() throws Exception {
        when(export.plan(any(UUID.class), eq(false))).thenThrow(new IllegalStateException("synthetic"));
        call("GET", "/api/account/export", null).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error.code").value("INTERNAL"))
                .andExpect(header().doesNotExist("Content-Disposition"));
        assertThat(jdbc.queryForObject("select count(*) from note where user_id=?", Integer.class, userId)).isZero();
    }
}
