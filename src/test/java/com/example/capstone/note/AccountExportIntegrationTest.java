package com.example.capstone.note;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import jakarta.persistence.EntityManagerFactory;
import com.example.capstone.note.service.NoteExportService;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** GET /account/export(연결한 노트 제안): 범위, 구조, 이름 고치기, 스트리밍, 인증. */
@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class AccountExportIntegrationTest extends ApiIntegrationSupport {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    @Autowired NoteExportService exportService;
    @Autowired EntityManagerFactory entityManagerFactory;

    private ResultActions export(String query, String token) throws Exception { return call("GET", "/api/account/export" + query, null, token); }

    private Map<String, String> unzip(ResultActions result) throws Exception {
        byte[] bytes = result.andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        Map<String, String> entries = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8)) {
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                assertThat(entries).doesNotContainKey(entry.getName());
                entries.put(entry.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        // 어떤 내보내기든 항목 경로는 묶음 밖으로 나가지 못한다.
        for (String path : entries.keySet()) {
            assertThat(path).isNotEmpty().doesNotStartWith("/").doesNotContain("\\").doesNotEndWith("/");
            for (String part : path.split("/", -1)) { assertThat(part).isNotEmpty().isNotIn(".", ".."); }
        }
        return entries;
    }

    private UUID subTopic(String name, UUID parent) throws Exception {
        return UUID.fromString(json(call("POST", "/api/topics", mapper.writeValueAsString(Map.of("name", name, "parentId", parent.toString())))
                .andExpect(status().isCreated())).path("id").asString());
    }

    @Test
    void 인증이_없으면_401이다() throws Exception {
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/account/export"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error.code").value("UNAUTHENTICATED"));
        export("", "invalid").andExpect(status().isUnauthorized());
        export("?includeLinked=true", "invalid").andExpect(status().isUnauthorized());
    }

    @Test
    void 노트가_없으면_빈_zip이고_헤더가_붙는다() throws Exception {
        ResultActions result = export("", bearer);
        assertThat(unzip(result)).isEmpty();
        result.andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Content-Type", "application/zip"));
        String disposition = result.andReturn().getResponse().getHeader("Content-Disposition");
        assertThat(disposition).matches("attachment; filename=\"capstone-notes-\\d{8}\\.zip\"");
    }

    @Test
    void 주제_폴더_구조로_본문_그대로_내보내고_미분류는_맨_위에_둔다() throws Exception {
        UUID os = topic("운영체제");
        UUID sched = subTopic("스케줄링", os);
        UUID deep = subTopic("선점형", sched);
        note("미분류 노트", null, "# 제목\n\n본문  끝 공백 \n한글과 emoji 🙂");
        note("프로세스", os, "프로세스 본문");
        note("라운드 로빈", sched, "RR");
        note("타임 퀀텀", deep, "");
        topic("빈 주제");

        Map<String, String> entries = unzip(export("", bearer));
        assertThat(entries).containsOnlyKeys("미분류 노트.md", "운영체제/프로세스.md", "운영체제/스케줄링/라운드 로빈.md", "운영체제/스케줄링/선점형/타임 퀀텀.md");
        assertThat(entries.get("미분류 노트.md")).isEqualTo("# 제목\n\n본문  끝 공백 \n한글과 emoji 🙂");
        assertThat(entries.get("운영체제/스케줄링/선점형/타임 퀀텀.md")).isEmpty();
        // 미분류 노트가 맨 위에 온다.
        assertThat(entries.keySet().iterator().next()).isEqualTo("미분류 노트.md");
    }

    @Test
    void 연결된_노트는_기본으로_빼고_includeLinked면_지금_속한_주제와_제목으로_넣는다() throws Exception {
        UUID os = topic("운영체제");
        note("직접 쓴 노트", os, "직접");
        UUID linked = note("연결된 노트", os, "바깥 본문");
        UUID linkedLoose = note("연결된 미분류", null, "바깥 본문2");
        jdbc.update("update note set source='folder', external_path='2학기/os/linked.md' where id=?", linked);
        jdbc.update("update note set source='folder', external_path='loose.md' where id=?", linkedLoose);

        assertThat(unzip(export("", bearer))).containsOnlyKeys("운영체제/직접 쓴 노트.md");
        assertThat(unzip(export("?includeLinked=false", bearer))).containsOnlyKeys("운영체제/직접 쓴 노트.md");
        Map<String, String> all = unzip(export("?includeLinked=true", bearer));
        assertThat(all).containsOnlyKeys("운영체제/직접 쓴 노트.md", "운영체제/연결된 노트.md", "연결된 미분류.md");
        assertThat(all.get("운영체제/연결된 노트.md")).isEqualTo("바깥 본문");
    }

    @Test
    void includeLinked가_true_false가_아니면_400이고_아무것도_보내지_않는다() throws Exception {
        note("노트", null, "본문");
        for (String value : new String[] {"yes", "1", "", "TRUE", "maybe", "true,false"}) {
            ResultActions result = export("?includeLinked=" + value, bearer);
            result.andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.error.details.fields[0].field").value("includeLinked"));
            assertThat(result.andReturn().getResponse().getContentType()).startsWith("application/json");
        }
    }

    @Test
    void 다른_사용자의_노트와_주제는_묶음에_섞이지_않는다() throws Exception {
        UUID mine = topic("내 주제");
        note("내 노트", mine, "내 본문");
        UUID theirTopic = UUID.fromString(json(call("POST", "/api/topics", "{\"name\":\"남의 주제\"}", otherBearer).andExpect(status().isCreated())).path("id").asString());
        call("POST", "/api/notes", mapper.writeValueAsString(Map.of("title", "남의 노트", "topicId", theirTopic.toString(), "body", "남의 본문")), otherBearer).andExpect(status().isCreated());
        UUID theirLinked = UUID.fromString(json(call("POST", "/api/notes", "{\"title\":\"남의 연결 노트\",\"topicId\":null,\"body\":\"남의 연결 본문\"}", otherBearer)
                .andExpect(status().isCreated())).path("id").asString());
        jdbc.update("update note set source='folder', external_path='x.md' where id=?", theirLinked);
        // 같은 제목·주제 이름이어도 내 묶음에는 내 것만 들어간다.
        UUID sameName = UUID.fromString(json(call("POST", "/api/topics", "{\"name\":\"내 주제\"}", otherBearer).andExpect(status().isCreated())).path("id").asString());
        call("POST", "/api/notes", mapper.writeValueAsString(Map.of("title", "내 노트", "topicId", sameName.toString(), "body", "남의 같은 제목 본문")), otherBearer).andExpect(status().isCreated());

        for (String query : new String[] {"", "?includeLinked=true"}) {
            Map<String, String> mine1 = unzip(export(query, bearer));
            assertThat(mine1).containsOnlyKeys("내 주제/내 노트.md");
            assertThat(mine1.get("내 주제/내 노트.md")).isEqualTo("내 본문");
        }
        Map<String, String> theirs = unzip(export("?includeLinked=true", otherBearer));
        assertThat(theirs.keySet()).noneMatch(path -> path.contains("내 노트.md") && theirs.get(path).equals("내 본문"));
        assertThat(theirs).containsKeys("남의 주제/남의 노트.md", "남의 연결 노트.md", "내 주제/내 노트.md");
        assertThat(theirs.get("내 주제/내 노트.md")).isEqualTo("남의 같은 제목 본문");
    }

    @Test
    void 쓸_수_없는_제목과_주제_이름은_고치고_겹치면_번호를_붙인다() throws Exception {
        UUID colon = topic("1:1 질문?");
        UUID dots = topic("..");
        UUID reserved = topic("aux");
        UUID plain = topic("Docs");
        UUID plainLower = topic("docs");
        note(".", colon, "점 하나");
        note("...", colon, "점 셋");
        note("nul", colon, "예약 nul");
        note("CON.v2", colon, "예약 CON");
        note("a<b>:c|d", colon, "금지 글자");
        note("끝에 점.", colon, "끝 점");
        note("Readme", plain, "대문자");
        note("README", plain, "전부 대문자");
        note("readme", plain, "소문자");
        note("x", dots, "dots 안");
        note("y", reserved, "reserved 안");
        note("z", plainLower, "소문자 주제");
        // 폴더 이름이 파일 이름과 같아지는 경우.
        topic("same.md");
        note("same", null, "폴더와 같은 이름");

        Map<String, String> entries = unzip(export("", bearer));
        assertThat(entries).containsOnlyKeys(
                "1_1 질문_/_.md", "1_1 질문_/_ (1).md", "1_1 질문_/_nul.md", "1_1 질문_/_CON.v2.md", "1_1 질문_/a_b__c_d.md", "1_1 질문_/끝에 점.md",
                "Docs/README.md", "Docs/Readme (1).md", "Docs/readme (2).md", "docs (1)/z.md",
                "_/x.md", "_aux/y.md", "same (1).md");
        assertThat(entries.get("1_1 질문_/_nul.md")).isEqualTo("예약 nul");
        assertThat(entries.get("_/x.md")).isEqualTo("dots 안");
        assertThat(entries.get("same (1).md")).isEqualTo("폴더와 같은 이름");
    }

    @Test
    void 플래그와_무관하게_늘_열려_있다() throws Exception {
        jdbc.update("update feature_flag set enabled=false, audience='developers' where key in ('connections_home','folder_link')");
        note("노트", null, "본문");
        assertThat(unzip(export("", bearer))).containsOnlyKeys("노트.md");
        jdbc.update("update feature_flag set enabled=true, audience='all' where key in ('connections_home','folder_link')");
        assertThat(unzip(export("", bearer))).containsOnlyKeys("노트.md");
    }

    @Test
    void 큰_계정도_본문을_노트_하나씩_읽어_바로_쓴다() throws Exception {
        UUID topic = topic("대량");
        int count = 400;
        jdbc.batchUpdate("insert into note (id,user_id,topic_id,title,body,version,input_revision,created_at,updated_at) values (?,?,?,?,?,0,0,now(),now())",
                java.util.stream.IntStream.range(0, count).mapToObj(i -> new Object[] {UUID.randomUUID(), userId, topic, "노트 " + i, ("본문 " + i + " ").repeat(2000)}).toList());
        // 다른 사용자의 노트가 더 있어도 내 것만 센다.
        jdbc.update("insert into note (id,user_id,topic_id,title,body,version,input_revision,created_at,updated_at) values (?,?,null,'남의 노트','남의 본문',0,0,now(),now())",
                UUID.randomUUID(), otherId);

        var statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.setStatisticsEnabled(true);
        statistics.clear();
        List<Long> statementsAtEntry = new ArrayList<>();
        List<String> paths = new ArrayList<>();
        exportService.export(userId, false, (path, modifiedAt, body) -> {
            assertThat(body).startsWith("본문 ");
            paths.add(path);
            statementsAtEntry.add(statistics.getPrepareStatementCount());
        });
        statistics.setStatisticsEnabled(false);
        assertThat(paths).hasSize(count);
        // 항목 k를 쓰는 시점에 실행된 쿼리는 목록 조회 몇 개와 지금까지 읽은 본문(k개)뿐이다. 전체를 먼저 읽었다면 첫 항목에서 이미 count개를 넘는다.
        long first = statementsAtEntry.get(0);
        assertThat(first).isLessThanOrEqualTo(4);
        for (int k = 0; k < count; k++) { assertThat(statementsAtEntry.get(k)).isEqualTo(first + k); }

        // 같은 계정을 HTTP로 받아도 모든 노트가 한 번씩 들어 있다.
        Map<String, String> entries = unzip(export("", bearer));
        assertThat(entries).hasSize(count);
        assertThat(entries.get("대량/노트 7.md")).isEqualTo("본문 7 ".repeat(2000));
    }

    @Test
    void 주제가_아주_깊어도_항목_이름이_한도_안이고_노트가_빠지지_않는다() throws Exception {
        // 4바이트 글자 50자(200바이트) 주제를 400단계 잇대면 경로만 80,000바이트로 zip 항목 이름 한도(65,535바이트)를 넘는다.
        String name = "\uD835\uDD38".repeat(50);
        UUID parent = topic(name);
        for (int depth = 1; depth < 400; depth++) parent = subTopic(name, parent);
        note("가장 깊은 노트", parent, "깊은 본문");
        note("맨 위 노트", null, "위 본문");
        Map<String, String> entries = unzip(export("", bearer));
        assertThat(entries).hasSize(2);
        assertThat(entries).containsEntry("맨 위 노트.md", "위 본문");
        String deep = entries.keySet().stream().filter(path -> path.endsWith("가장 깊은 노트.md")).findFirst().orElseThrow();
        assertThat(entries.get(deep)).isEqualTo("깊은 본문");
        assertThat(deep.getBytes(StandardCharsets.UTF_8).length).isLessThan(4_000);
        assertThat(deep).startsWith(name + "/" + name + "/");
    }

    @Test
    void 항목_수정_시각은_노트의_수정_시각이다() throws Exception {
        UUID id = note("노트", null, "본문");
        Instant updated = Instant.parse("2026-03-04T05:06:07Z");
        jdbc.update("update note set updated_at=? where id=?", java.sql.Timestamp.from(updated), id);
        byte[] bytes = export("", bearer).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        try (var zip = new java.util.zip.ZipFile(writeTemp(bytes))) {
            assertThat(zip.getEntry("노트.md").getLastModifiedTime().toInstant()).isEqualTo(updated);
        }
    }

    private java.io.File writeTemp(byte[] bytes) throws Exception {
        java.io.File file = java.io.File.createTempFile("export", ".zip");
        file.deleteOnExit();
        java.nio.file.Files.write(file.toPath(), bytes);
        return file;
    }
}
