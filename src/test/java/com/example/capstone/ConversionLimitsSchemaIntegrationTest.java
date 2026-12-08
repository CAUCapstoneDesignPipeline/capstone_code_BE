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
 * V27(필기 변환과 쪽 수 한도의 저장 구조, #238). 자료가 든 V26 DB에 덧붙여도 기존 행이 그대로 읽히고(새 열은 기본값),
 * 표 둘·플래그 행 둘이 늘며 source_file의 한도가 30MiB·60쪽으로 넓어진다.
 */
@Testcontainers
class ConversionLimitsSchemaIntegrationTest {
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    private static final String HASH = "a".repeat(64);

    private Connection db;

    @AfterEach
    void close() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    @Test
    void 자료가_든_V26_DB에_덧붙여도_기존_행이_그대로고_새_열은_기본값이다() throws Exception {
        open("upgrade");
        migrate("26");
        UUID user = insert("insert into app_user(email, display_name) values ('dev@example.com', '사용자') returning id");
        UUID file = UUID.randomUUID();
        UUID job = UUID.randomUUID();
        execute("insert into source_file(id, user_id, object_key, media_type, content_sha256, byte_size, page_count) "
                + "values (?, ?, gen_random_uuid(), 'application/pdf', ?, 10485760, 20)", file, user, HASH);
        execute("insert into conversion_job(id, user_id, file_id, idempotency_key, status, engine_revision) "
                + "values (?, ?, ?, 'k1', 'succeeded', 'pdf-text-pdfbox-1')", job, user, file);
        execute("update feature_flag set enabled=true, audience='all', updated_by=? where key='login_tutorial'", user);
        List<String> flagsBefore = query("select to_jsonb(f)::text from feature_flag f order by key");
        List<String> filesBefore = query("select to_jsonb(f)::text from source_file f order by id");
        List<String> jobsBefore = query("select to_jsonb(j)::text from conversion_job j order by id");
        assertThat(flagsBefore).hasSize(8);

        migrate("27");

        assertThat(query("select max(version::int)::text from flyway_schema_history where success")).containsExactly("27");
        assertThat(query("select to_jsonb(f)::text from feature_flag f where key not in ('in_note_find','convert_handwriting') order by key"))
                .isEqualTo(flagsBefore);
        assertThat(query("select key||':'||enabled||':'||audience||':'||coalesce(updated_by::text,'-') from feature_flag "
                + "where key in ('in_note_find','convert_handwriting') order by key"))
                .containsExactly("convert_handwriting:false:developers:-", "in_note_find:false:developers:-");
        assertThat(query("select count(*) from feature_flag")).containsExactly("10");
        assertThat(query("select to_jsonb(f)::text from source_file f order by id")).isEqualTo(filesBefore);
        // 기존 열은 그대로이고 새 열은 글자 층 작업의 기본값이다
        String newColumns = "'handwritten','trace_id','started_at','finished_pages','usage_period','reserved_pages','counted_pages',"
                + "'page_calls','input_tokens','output_tokens','page_engine_revisions'";
        assertThat(query("select (to_jsonb(j) - array[" + newColumns + "])::text from conversion_job j order by id")).isEqualTo(jobsBefore);
        assertThat(query("select handwritten||':'||finished_pages||':'||reserved_pages||':'||page_calls||':'||"
                + "(trace_id is null and started_at is null and usage_period is null and counted_pages is null and input_tokens is null "
                + "and output_tokens is null and page_engine_revisions is null) from conversion_job"))
                .containsExactly("false:0:0:0:true");
        assertThat(query("select count(*) from conversion_page_usage")).containsExactly("0");
        assertThat(query("select count(*) from conversion_spend")).containsExactly("0");
    }

    @Test
    void 넓힌_파일_한도와_새_표와_열의_제약() throws Exception {
        open("fresh");
        migrate(null);
        assertThat(query("select enabled||':'||audience from feature_flag where key in ('in_note_find','convert_handwriting')"))
                .containsExactly("false:developers", "false:developers");
        // V6가 만든 이름 그대로 다시 만들었다
        assertThat(query("select conname from pg_constraint where conrelid='source_file'::regclass and contype='c' order by conname"))
                .contains("source_file_byte_size_check", "source_file_page_count_check");

        UUID user = insert("insert into app_user(email, display_name) values ('a@example.com', '사용자') returning id");
        String sourceFile = "insert into source_file(id, user_id, object_key, media_type, content_sha256, byte_size, page_count) "
                + "values (?, ?, gen_random_uuid(), 'application/pdf', ?, ?, ?)";
        UUID file = UUID.randomUUID();
        execute(sourceFile, file, user, HASH, 31_457_280L, 60);
        execute(sourceFile, UUID.randomUUID(), user, HASH, 1L, 1);
        rejects("23514", sourceFile, UUID.randomUUID(), user, HASH, 31_457_281L, 1);
        rejects("23514", sourceFile, UUID.randomUUID(), user, HASH, 0L, 1);
        rejects("23514", sourceFile, UUID.randomUUID(), user, HASH, 1L, 61);
        rejects("23514", sourceFile, UUID.randomUUID(), user, HASH, 1L, 0);

        // conversion_job의 새 열
        String job = "insert into conversion_job(id, user_id, file_id, idempotency_key, status, engine_revision, handwritten, trace_id, usage_period, "
                + "finished_pages, reserved_pages, counted_pages, page_calls) values (gen_random_uuid(), ?, ?, ?, 'cancelled', 'e', ?, ?, ?::date, ?, ?, ?, ?)";
        UUID trace = UUID.randomUUID();
        execute(job, user, file, "h1", true, trace, "2026-12-01", 60, 60, 60, 120);
        rejects("23505", job, user, file, "h2", true, trace, "2026-12-01", 0, 0, null, 0);
        rejects("23514", job, user, file, "t1", false, UUID.randomUUID(), null, 0, 0, null, 0);
        rejects("23514", job, user, file, "t2", false, null, "2026-12-01", 0, 0, null, 0);
        rejects("23514", job, user, file, "t3", true, null, null, 61, 0, null, 0);
        rejects("23514", job, user, file, "t4", true, null, null, 0, -1, null, 0);
        rejects("23514", job, user, file, "t5", true, null, null, 0, 61, null, 0);
        rejects("23514", job, user, file, "t6", true, null, null, 0, 0, 61, 0);
        rejects("23514", job, user, file, "t7", true, null, null, 0, 0, -1, 0);
        rejects("23514", job, user, file, "t8", true, null, null, 0, 0, null, -1);
        execute(job, user, file, "t9", false, null, null, 0, 0, 0, 0);

        // 계정의 달마다 쪽 수
        String usage = "insert into conversion_page_usage(user_id, period, used_pages, reserved_pages) values (?, ?::date, ?, ?)";
        execute(usage, user, "2026-12-01", 0, 60);
        execute(usage, user, "2026-11-01", 100, 0);
        rejects("23505", usage, user, "2026-12-01", 0, 0);
        rejects("23514", usage, user, "2026-10-01", -1, 0);
        rejects("23514", usage, user, "2026-10-01", 0, -1);
        rejects("23503", usage, UUID.randomUUID(), "2026-12-01", 0, 0);
        assertThat(query("select updated_at is not null from conversion_page_usage where user_id=? and period='2026-12-01'", user))
                .containsExactly("t");

        // 서버 전체의 달마다 지출
        execute("insert into conversion_spend(period) values ('2026-12-01')");
        assertThat(query("select page_calls||':'||cost_microunits||':'||(updated_at is not null) from conversion_spend"))
                .containsExactly("0:0:true");
        rejects("23505", "insert into conversion_spend(period) values ('2026-12-01')");
        rejects("23514", "insert into conversion_spend(period, page_calls) values ('2026-11-01', -1)");
        rejects("23514", "insert into conversion_spend(period, cost_microunits) values ('2026-11-01', -1)");

        // 사용자를 지우면 그 사용자의 쪽 수 줄도 지워진다. 지출은 사용자와 묶이지 않아 남는다
        UUID leaving = insert("insert into app_user(email, display_name) values ('b@example.com', '떠날 사용자') returning id");
        execute(usage, leaving, "2026-12-01", 3, 0);
        execute("delete from app_user where id=?", leaving);
        assertThat(query("select count(*) from conversion_page_usage where user_id=?", leaving)).containsExactly("0");
        assertThat(query("select count(*) from conversion_page_usage where user_id=?", user)).containsExactly("2");
        assertThat(query("select count(*) from conversion_spend")).containsExactly("1");
    }

    /** 쪽을 잡아 둔 필기 작업에는 세는 달이 있어야 한다(#238 B3). 달이 비면 정산이 사용량 줄을 찾지 못해 잡아 둔 쪽이 풀리지 않는다. */
    @Test
    void 쪽을_잡아_둔_작업에는_세는_달이_있어야_한다() throws Exception {
        open("reserved_period");
        migrate("27");
        UUID user = insert("insert into app_user(email, display_name) values ('c@example.com', '사용자') returning id");
        UUID file = UUID.randomUUID();
        execute("insert into source_file(id, user_id, object_key, media_type, content_sha256, byte_size, page_count) "
                + "values (?, ?, gen_random_uuid(), 'application/pdf', ?, 10, 3)", file, user, HASH);
        String job = "insert into conversion_job(id, user_id, file_id, idempotency_key, status, engine_revision, handwritten, usage_period, reserved_pages) "
                + "values (gen_random_uuid(), ?, ?, ?, 'queued', 'e', ?, ?::date, ?)";
        // 덧붙이기 전의 행: 글자 층 작업과 달이 있는 필기 작업
        execute(job, user, file, "before-text", false, null, 0);
        execute("update conversion_job set status='succeeded' where idempotency_key='before-text'");
        execute(job, user, file, "before-handwriting", true, "2026-12-01", 3);

        migrate(null);

        assertThat(query("select idempotency_key||':'||reserved_pages from conversion_job order by idempotency_key"))
                .containsExactly("before-handwriting:3", "before-text:0");
        execute("update conversion_job set status='failed' where idempotency_key='before-handwriting'");
        rejects("23514", job, user, file, "no-period", true, null, 1);
        execute(job, user, file, "released", true, null, 0);
        rejects("23514", "update conversion_job set reserved_pages=2, usage_period=null where idempotency_key='before-handwriting'");
        execute("update conversion_job set reserved_pages=0, usage_period=null where idempotency_key='before-handwriting'");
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
        var config = Flyway.configure().dataSource(url(db.getCatalog()), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration");
        if (target != null) {
            config.target(target);
        }
        config.load().migrate();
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

    private void rejects(String state, String sql, Object... arguments) {
        assertThatThrownBy(() -> execute(sql, arguments)).isInstanceOfSatisfying(SQLException.class,
                error -> assertThat(error.getSQLState()).as(sql).isEqualTo(state));
    }

    private PreparedStatement prepare(String sql, Object... arguments) throws SQLException {
        PreparedStatement statement = db.prepareStatement(sql);
        for (int index = 0; index < arguments.length; index++) {
            statement.setObject(index + 1, arguments[index]);
        }
        return statement;
    }
}
