package com.example.capstone;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V30(알림의 다른 뜻 판정 저장, #243). 자료가 든 V29 DB에 덧붙여도 기존 행이 그대로이고,
 * 새 표의 제약·삭제 동작·색인이 ERD대로인지 본다.
 */
@Testcontainers
class ReminderSenseSchemaIntegrationTest {
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    private static final String SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String DECISION = "insert into reminder_sense_decision(user_id,note_id,keyword_key,source_note_id,sentence_sha256,prompt_version,model,sense,explains)"
            + " values (?,?,?,?,?,?,?,?,?)";

    private Connection db;

    @AfterEach
    void close() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    @Test
    void 자료가_든_V29_DB에_V30을_덧붙여도_기존_행이_그대로고_표_둘만_는다() throws Exception {
        open("upgrade");
        migrate("29");
        Seed seed = seed();
        execute("update feature_flag set enabled=true, audience='all', updated_by=?, updated_at='2026-12-01T00:00:00Z' where key='reminder'", seed.user());
        List<String> flagsBefore = query("select to_jsonb(f)::text from feature_flag f order by key");
        List<String> notesBefore = query("select to_jsonb(n)::text from note n order by id");
        List<String> tablesBefore = query("select table_name from information_schema.tables where table_schema='public' order by 1");
        assertThat(query("select count(*) from information_schema.tables where table_name like 'reminder_sense%'")).containsExactly("0");

        migrate("30");

        assertThat(query("select max(version::int)::text from flyway_schema_history where success")).containsExactly("30");
        assertThat(query("select to_jsonb(f)::text from feature_flag f order by key")).isEqualTo(flagsBefore);
        assertThat(query("select to_jsonb(n)::text from note n order by id")).isEqualTo(notesBefore);
        List<String> expected = new ArrayList<>(tablesBefore);
        expected.add("reminder_sense_decision");
        expected.add("reminder_sense_run");
        expected.sort(null);
        assertThat(query("select table_name from information_schema.tables where table_schema='public' order by 1")).isEqualTo(expected);
        assertThat(query("select count(*) from reminder_sense_decision")).containsExactly("0");
        assertThat(query("select count(*) from reminder_sense_run")).containsExactly("0");
    }

    @Test
    void 판정은_한_쌍에_하나이고_노트_두_쪽과_사용자를_지우면_함께_지워진다() throws Exception {
        open("decision");
        migrate("30");
        Seed seed = seed();
        UUID other = insert("insert into app_user(display_name) values ('다른 사용자') returning id");
        UUID otherNote = insert("insert into note(user_id, title) values (?, '남의 노트') returning id", other);
        UUID third = insert("insert into note(user_id, title) values (?, '셋째 노트') returning id", seed.user());

        decide(seed.user(), seed.noteA(), "캐시 메모리", seed.noteB());
        assertThat(query("select count(*) from reminder_sense_decision where decided_at is not null")).containsExactly("1");
        // 키워드나 예전 노트가 다르면 다른 쌍이다
        decide(seed.user(), seed.noteA(), "버스", seed.noteB());
        decide(seed.user(), seed.noteA(), "캐시 메모리", third);
        decide(seed.user(), seed.noteB(), "캐시 메모리", seed.noteA());
        assertThat(query("select count(*) from reminder_sense_decision")).containsExactly("4");
        rejects("23505", DECISION, seed.user(), seed.noteA(), "캐시 메모리", seed.noteB(), SHA, "reminder-sense-1", "m", 0.5, 0.5);
        // 같은 쌍은 덮어쓸 수 있다
        execute("insert into reminder_sense_decision(user_id,note_id,keyword_key,source_note_id,sentence_sha256,prompt_version,model,sense,explains)"
                + " values (?,?,?,?,?,'reminder-sense-1','m',0.1,0.2) on conflict (user_id,note_id,keyword_key,source_note_id)"
                + " do update set sense=excluded.sense, explains=excluded.explains",
                seed.user(), seed.noteA(), "캐시 메모리", seed.noteB(), SHA);
        assertThat(query("select sense||'/'||explains from reminder_sense_decision where note_id=? and keyword_key='캐시 메모리' and source_note_id=?",
                seed.noteA(), seed.noteB())).containsExactly("0.1/0.2");
        assertThat(query("select count(*) from reminder_sense_decision")).containsExactly("4");

        // 두 노트 모두 user_id의 노트여야 하고 사용자가 있어야 한다
        rejects("23503", DECISION, seed.user(), seed.noteA(), "k", otherNote, SHA, "p", "m", 0.5, 0.5);
        rejects("23503", DECISION, seed.user(), otherNote, "k", seed.noteB(), SHA, "p", "m", 0.5, 0.5);
        rejects("23503", DECISION, UUID.randomUUID(), seed.noteA(), "k", seed.noteB(), SHA, "p", "m", 0.5, 0.5);

        // 값 검사
        rejects("23514", DECISION, seed.user(), seed.noteA(), "", third, SHA, "p", "m", 0.5, 0.5);
        rejects("23514", DECISION, seed.user(), seed.noteA(), "가".repeat(401), third, SHA, "p", "m", 0.5, 0.5);
        rejects("23514", DECISION, seed.user(), seed.noteA(), "k", third, SHA.toUpperCase(), "p", "m", 0.5, 0.5);
        rejects("23514", DECISION, seed.user(), seed.noteA(), "k", third, SHA.substring(1), "p", "m", 0.5, 0.5);
        rejects("23514", DECISION, seed.user(), seed.noteA(), "k", third, SHA + "0", "p", "m", 0.5, 0.5);
        rejects("23514", DECISION, seed.user(), seed.noteA(), "k", third, SHA, "", "m", 0.5, 0.5);
        rejects("23514", DECISION, seed.user(), seed.noteA(), "k", third, SHA, "p".repeat(81), "m", 0.5, 0.5);
        rejects("23514", DECISION, seed.user(), seed.noteA(), "k", third, SHA, "p", "", 0.5, 0.5);
        rejects("23514", DECISION, seed.user(), seed.noteA(), "k", third, SHA, "p", "m".repeat(121), 0.5, 0.5);
        rejects("23514", DECISION, seed.user(), seed.noteA(), "k", third, SHA, "p", "m", -0.001, 0.5);
        rejects("23514", DECISION, seed.user(), seed.noteA(), "k", third, SHA, "p", "m", 1.001, 0.5);
        rejects("23514", DECISION, seed.user(), seed.noteA(), "k", third, SHA, "p", "m", 0.5, -0.001);
        rejects("23514", DECISION, seed.user(), seed.noteA(), "k", third, SHA, "p", "m", 0.5, 1.001);
        rejects("23514", DECISION, seed.user(), seed.noteA(), "k", third, SHA, "p", "m", Double.NaN, 0.5);
        rejects("23502", DECISION, seed.user(), seed.noteA(), "k", third, SHA, "p", "m", null, 0.5);
        rejects("23502", DECISION, seed.user(), seed.noteA(), "k", third, SHA, "p", "m", 0.5, null);
        execute(DECISION, seed.user(), seed.noteA(), "가".repeat(400), third, SHA, "p".repeat(80), "m".repeat(120), 0, 1);

        // 지금 노트를 지우면 그 노트가 지금 노트인 판정이 지워진다
        execute("delete from note where id=?", seed.noteB());
        assertThat(query("select count(*) from reminder_sense_decision where note_id=? or source_note_id=?", seed.noteB(), seed.noteB())).containsExactly("0");
        assertThat(query("select count(*) from reminder_sense_decision")).containsExactly("2");
        // 예전 노트를 지우면 그 노트가 예전 노트인 판정이 지워진다
        execute("delete from note where id=?", third);
        assertThat(query("select count(*) from reminder_sense_decision")).containsExactly("0");

        // 사용자를 지우면 남은 판정도 지워진다. 다른 사용자의 판정은 남는다
        UUID otherSource = insert("insert into note(user_id, title) values (?, '남의 다른 노트') returning id", other);
        decide(other, otherNote, "k", otherSource);
        decide(seed.user(), seed.noteA(), "k", insert("insert into note(user_id, title) values (?, '다섯째 노트') returning id", seed.user()));
        execute("delete from app_user where id=?", seed.user());
        assertThat(query("select user_id::text from reminder_sense_decision")).containsExactly(other.toString());
    }

    @Test
    void 판정_실행은_노트당_한_행이고_상태별_제약이_있다() throws Exception {
        open("run");
        migrate("30");
        Seed seed = seed();
        UUID other = insert("insert into app_user(display_name) values ('다른 사용자') returning id");
        UUID otherNote = insert("insert into note(user_id, title) values (?, '남의 노트') returning id", other);
        UUID job = UUID.randomUUID();

        // 분석 작업이 없어도 job_id는 막지 않는다(FK가 아니다). 기본값
        execute("insert into reminder_sense_run(user_id,note_id,job_id,status) values (?,?,?,'queued')", seed.user(), seed.noteA(), job);
        assertThat(query("select pairs||'/'||decided||'/'||requeues||'/'||(queued_at is not null)||'/'||coalesce(run_id::text,'-')||'/'||coalesce(started_at::text,'-')"
                + " from reminder_sense_run where note_id=?", seed.noteA())).containsExactly("0/0/0/true/-/-");
        rejects("23505", "insert into reminder_sense_run(user_id,note_id,job_id,status) values (?,?,?,'queued')", seed.user(), seed.noteA(), UUID.randomUUID());
        execute("insert into reminder_sense_run(user_id,note_id,job_id,status) values (?,?,?,'queued')", seed.user(), seed.noteB(), job);
        execute("insert into reminder_sense_run(user_id,note_id,job_id,status) values (?,?,?,'queued')", other, otherNote, job);
        rejects("23503", "insert into reminder_sense_run(user_id,note_id,job_id,status) values (?,?,?,'queued')", seed.user(), otherNote, job);
        rejects("23503", "insert into reminder_sense_run(user_id,note_id,job_id,status) values (?,?,?,'queued')", UUID.randomUUID(), seed.noteA(), job);
        rejects("23502", "insert into reminder_sense_run(user_id,note_id,status) values (?,?,'queued')", other, UUID.randomUUID());

        // 대기 → 실행 중 → 끝남
        execute("update reminder_sense_run set status='running', started_at=now(), run_id=gen_random_uuid(), lease_token=gen_random_uuid(), lease_until=now()+interval '60 seconds'"
                + " where note_id=?", seed.noteA());
        execute("update reminder_sense_run set status='completed', finished_at=now(), pairs=3, decided=3, input_tokens=10, output_tokens=2,"
                + " lease_token=null, lease_until=null where note_id=?", seed.noteA());
        assertThat(query("select status||'/'||coalesce(reason,'-') from reminder_sense_run where note_id=?", seed.noteA())).containsExactly("completed/-");
        // 끝난 행도 다시 대기로 돌릴 수 있다. 시작 시각이 남아 있어도 된다
        execute("update reminder_sense_run set status='queued', finished_at=null, run_id=null, pairs=0, decided=0, requeues=0 where note_id=?", seed.noteA());

        // 상태
        rejects("23514", "update reminder_sense_run set status='done' where note_id=?", seed.noteB());
        rejects("23514", "update reminder_sense_run set status='failed', reason=null, started_at=now(), finished_at=now() where note_id=?", seed.noteB());
        rejects("23514", "update reminder_sense_run set status='completed', reason='STALE', started_at=now(), finished_at=now() where note_id=?", seed.noteB());
        rejects("23514", "update reminder_sense_run set status='queued', reason='STALE' where note_id=?", seed.noteB());
        rejects("23514", "update reminder_sense_run set status='failed', reason='ai_error', started_at=now(), finished_at=now() where note_id=?", seed.noteB());
        rejects("23514", "update reminder_sense_run set status='failed', reason='', started_at=now(), finished_at=now() where note_id=?", seed.noteB());
        for (String status : List.of("partial", "skipped", "failed")) {
            execute("update reminder_sense_run set status=?, reason='STALE', started_at=now(), finished_at=now() where note_id=?", status, seed.noteB());
        }
        execute("update reminder_sense_run set status='failed', reason=?, started_at=now(), finished_at=now() where note_id=?", "A".repeat(1) + "B_".repeat(31) + "C", seed.noteB());
        rejects("23514", "update reminder_sense_run set status='failed', reason=?, started_at=now(), finished_at=now() where note_id=?", "A".repeat(65), seed.noteB());

        // 시각: 대기는 종료 시각이 없고, 실행 중은 시작 시각만 있고, 끝난 상태는 둘 다 있고 순서가 맞다
        execute("update reminder_sense_run set status='queued', reason=null, started_at=null, finished_at=null where note_id=?", seed.noteB());
        rejects("23514", "update reminder_sense_run set finished_at=now() where note_id=?", seed.noteB());
        rejects("23514", "update reminder_sense_run set status='running', lease_token=gen_random_uuid(), lease_until=now() where note_id=?", seed.noteB());
        rejects("23514", "update reminder_sense_run set status='running', started_at=now(), finished_at=now(), lease_token=gen_random_uuid(), lease_until=now() where note_id=?", seed.noteB());
        rejects("23514", "update reminder_sense_run set status='completed', started_at=now() where note_id=?", seed.noteB());
        rejects("23514", "update reminder_sense_run set status='completed', finished_at=now() where note_id=?", seed.noteB());
        rejects("23514", "update reminder_sense_run set status='completed', started_at=now(), finished_at=now()-interval '1 second' where note_id=?", seed.noteB());

        // 살아 있다는 표시: 함께 있거나 함께 없고, 실행 중이면 있다
        rejects("23514", "update reminder_sense_run set lease_token=gen_random_uuid() where note_id=?", seed.noteB());
        rejects("23514", "update reminder_sense_run set lease_until=now() where note_id=?", seed.noteB());
        rejects("23514", "update reminder_sense_run set status='running', started_at=now() where note_id=?", seed.noteB());
        execute("update reminder_sense_run set status='running', started_at=now(), lease_token=gen_random_uuid(), lease_until=now() where note_id=?", seed.noteB());
        execute("update reminder_sense_run set status='queued', started_at=null, lease_token=null, lease_until=null where note_id=?", seed.noteB());

        // 수
        rejects("23514", "update reminder_sense_run set pairs=-1 where note_id=?", seed.noteB());
        rejects("23514", "update reminder_sense_run set decided=-1 where note_id=?", seed.noteB());
        rejects("23514", "update reminder_sense_run set pairs=2, decided=3 where note_id=?", seed.noteB());
        rejects("23514", "update reminder_sense_run set requeues=-1 where note_id=?", seed.noteB());
        rejects("23514", "update reminder_sense_run set input_tokens=-1 where note_id=?", seed.noteB());
        rejects("23514", "update reminder_sense_run set output_tokens=-1 where note_id=?", seed.noteB());
        execute("update reminder_sense_run set pairs=40, decided=40, requeues=2, input_tokens=0, output_tokens=0 where note_id=?", seed.noteB());

        // 노트를 지우면 그 노트의 행이 지워진다
        execute("delete from note where id=?", seed.noteA());
        assertThat(query("select count(*) from reminder_sense_run where note_id=?", seed.noteA())).containsExactly("0");
        assertThat(query("select count(*) from reminder_sense_run")).containsExactly("2");
        // 사용자를 지우면 남은 행이 지워진다
        execute("delete from app_user where id=?", seed.user());
        assertThat(query("select user_id::text from reminder_sense_run")).containsExactly(other.toString());
    }

    @Test
    void 삭제와_조회_색인이_있다() throws Exception {
        open("indexes");
        migrate("30");
        assertThat(query("select indexname from pg_indexes where tablename='reminder_sense_decision' order by 1"))
                .containsExactly("reminder_sense_decision_pkey", "reminder_sense_decision_source_note");
        assertThat(query("select indexdef from pg_indexes where indexname='reminder_sense_decision_pkey'").getFirst())
                .contains("(user_id, note_id, keyword_key, source_note_id)");
        assertThat(query("select indexdef from pg_indexes where indexname='reminder_sense_decision_source_note'").getFirst())
                .contains("(user_id, source_note_id)");
        assertThat(query("select indexname from pg_indexes where tablename='reminder_sense_run' order by 1"))
                .containsExactly("reminder_sense_run_lease", "reminder_sense_run_pkey", "reminder_sense_run_queue");
        assertThat(query("select indexdef from pg_indexes where indexname='reminder_sense_run_pkey'").getFirst()).contains("(user_id, note_id)");
        assertThat(query("select indexdef from pg_indexes where indexname='reminder_sense_run_queue'").getFirst())
                .contains("(queued_at, note_id)").contains("WHERE (status = 'queued'::text)");
        assertThat(query("select indexdef from pg_indexes where indexname='reminder_sense_run_lease'").getFirst())
                .contains("(lease_until)").contains("WHERE (status = 'running'::text)");
        // job_id는 FK가 아니다. 분석 초기화가 분석 작업 행을 지울 때 걸리지 않게 한다
        assertThat(query("select conname from pg_constraint where conrelid='reminder_sense_run'::regclass and contype='f' order by 1"))
                .containsExactly("reminder_sense_run_note_fk", "reminder_sense_run_user_id_fkey");
    }

    private record Seed(UUID user, UUID noteA, UUID noteB) {
    }

    private Seed seed() throws SQLException {
        UUID user = insert("insert into app_user(email, display_name) values ('dev@example.com', '사용자') returning id");
        UUID noteA = insert("insert into note(user_id, title, body) values (?, '이더넷', '여러 노드가 버스 하나를 함께 쓴다.') returning id", user);
        UUID noteB = insert("insert into note(user_id, title, body) values (?, 'CPU 스케줄링', 'FCFS에서는 먼저 온 프로세스가 CPU를 쓴다.') returning id", user);
        return new Seed(user, noteA, noteB);
    }

    private void decide(UUID user, UUID note, String key, UUID source) throws SQLException {
        execute(DECISION, user, note, key, source, SHA, "reminder-sense-1", "gpt-fixture", 0.5, 0.6);
    }

    private void open(String database) throws SQLException {
        try (Connection admin = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            admin.createStatement().execute("create database " + database);
        }
        db = DriverManager.getConnection(url(database), postgres.getUsername(), postgres.getPassword());
    }

    private String url(String database) {
        String url = postgres.getJdbcUrl();
        int slash = url.lastIndexOf('/');
        int query = url.indexOf('?', slash);
        return url.substring(0, slash + 1) + database + (query < 0 ? "" : url.substring(query));
    }

    private void migrate(String target) throws SQLException {
        Flyway.configure().dataSource(url(db.getCatalog()), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration").target(target).load().migrate();
    }

    private UUID insert(String sql, Object... arguments) throws SQLException {
        return UUID.fromString(query(sql, arguments).getFirst());
    }

    private List<String> query(String sql, Object... arguments) throws SQLException {
        try (PreparedStatement statement = prepare(sql, arguments); ResultSet result = statement.executeQuery()) {
            List<String> values = new ArrayList<>();
            while (result.next()) {
                values.add(result.getString(1));
            }
            return values;
        }
    }

    private void execute(String sql, Object... arguments) throws SQLException {
        try (PreparedStatement statement = prepare(sql, arguments)) {
            statement.executeUpdate();
        }
    }

    private PreparedStatement prepare(String sql, Object... arguments) throws SQLException {
        PreparedStatement statement = db.prepareStatement(sql);
        for (int index = 0; index < arguments.length; index++) {
            statement.setObject(index + 1, arguments[index]);
        }
        return statement;
    }

    private void rejects(String sqlState, String sql, Object... arguments) {
        assertThatThrownBy(() -> execute(sql, arguments))
                .isInstanceOf(SQLException.class)
                .satisfies(error -> assertThat(((SQLException) error).getSQLState()).as(sql).isEqualTo(sqlState));
    }
}
