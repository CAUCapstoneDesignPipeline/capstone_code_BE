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
 * V24(근거로 쓰인 노트의 삭제, #217). 자료가 든 V23 DB에 덧붙여도 기존 행이 그대로이고,
 * 노트를 지워도 분석 작업 행이 원래 노트 id로 남으며, 작업을 만들 때는 여전히 같은 사용자의 노트가 있어야 한다.
 */
@Testcontainers
class NoteDeleteSchemaIntegrationTest {
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    private Connection db;

    @AfterEach
    void close() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    @Test
    void 자료가_든_V23_DB에_V24를_덧붙여도_행은_그대로고_노트를_지우면_작업_행이_남는다() throws Exception {
        open("upgrade");
        migrate("23");
        UUID user = insert("insert into app_user(email, display_name) values ('a@example.com', '사용자') returning id");
        UUID note = insert("insert into note(user_id, title, body, version) values (?, '스케줄링', '본문', 2) returning id", user);
        UUID job = insert("insert into analysis_job(id, note_id, note_version, status, extractor, user_id, lifecycle_state) "
                + "values (gen_random_uuid(), ?, 2, 'succeeded', 'fixture', ?, 'succeeded') returning id", note, user);
        List<String> jobsBefore = query("select to_jsonb(j)::text from analysis_job j order by id");
        List<String> notesBefore = query("select to_jsonb(n)::text from note n order by id");
        assertThat(query("select count(*) from pg_constraint where conrelid='analysis_job'::regclass and contype='f' and confrelid='note'::regclass"))
                .containsExactly("2");

        migrate(null);

        assertThat(query("select max(version::int)::text from flyway_schema_history where success")).containsExactly("24");
        assertThat(query("select to_jsonb(j)::text from analysis_job j order by id")).isEqualTo(jobsBefore);
        assertThat(query("select to_jsonb(n)::text from note n order by id")).isEqualTo(notesBefore);
        assertThat(query("select count(*) from pg_constraint where conrelid='analysis_job'::regclass and contype='f' and confrelid='note'::regclass"))
                .containsExactly("0");
        // 사용자를 가리키는 FK는 그대로다
        assertThat(query("select count(*) from pg_constraint where conrelid='analysis_job'::regclass and contype='f' and confrelid='app_user'::regclass"))
                .containsExactly("1");

        execute("delete from note where id=?", note);
        assertThat(query("select note_id||':'||user_id||':'||status from analysis_job where id=?", job))
                .containsExactly(note + ":" + user + ":succeeded");
    }

    @Test
    void 작업은_같은_사용자의_있는_노트에만_만든다() throws Exception {
        open("trigger");
        migrate(null);
        UUID user = insert("insert into app_user(email, display_name) values ('a@example.com', '사용자') returning id");
        UUID other = insert("insert into app_user(email, display_name) values ('b@example.com', '다른 사용자') returning id");
        UUID note = insert("insert into note(user_id, title) values (?, '노트') returning id", user);
        UUID theirs = insert("insert into note(user_id, title) values (?, '남의 노트') returning id", other);
        String create = "insert into analysis_job(id, note_id, note_version, status, extractor, user_id, lifecycle_state) "
                + "values (gen_random_uuid(), ?, 0, 'pending', 'fixture', ?, 'queued')";
        rejects("23503", create, UUID.randomUUID(), user);
        rejects("23503", create, theirs, user);
        UUID job = insert(create + " returning id", note, user);
        rejects("23503", "update analysis_job set note_id=? where id=?", theirs, job);
        rejects("23503", "update analysis_job set user_id=? where id=?", other, job);
        // user_id가 없는 예전 작업은 노트만 본다
        rejects("23503", "insert into analysis_job(note_id, note_version, extractor) values (?, 0, 'legacy')", UUID.randomUUID());
        execute("update analysis_job set status='succeeded', lifecycle_state='succeeded' where id=?", job);
        insert("insert into analysis_job(note_id, note_version, extractor) values (?, 0, 'legacy') returning id", note);

        execute("delete from note where id=?", note);
        assertThat(query("select count(*) from analysis_job where note_id=?", note)).containsExactly("2");
        // 사용자를 지울 때는 분석 작업이 여전히 막는다(탈퇴는 작업을 먼저 지운다)
        rejects("23503", "delete from app_user where id=?", user);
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
