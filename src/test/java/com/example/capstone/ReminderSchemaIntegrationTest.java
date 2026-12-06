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
 * V21(전에 배운 내용 알림 저장, #210). 자료가 든 V20 DB에 덧붙여도 기존 행이 그대로이고,
 * 새 표의 제약과 삭제 동작이 ERD대로인지 본다.
 */
@Testcontainers
class ReminderSchemaIntegrationTest {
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
    void 자료가_든_V20_DB에_V21을_덧붙여도_기존_행이_그대로고_reminder_플래그만_는다() throws Exception {
        open("upgrade");
        migrate("20");
        Seed seed = seed();
        execute("update feature_flag set enabled=true, audience='all', updated_by=?, updated_at='2026-12-01T00:00:00Z' where key='analogy'", seed.user());
        List<String> flagsBefore = query("select to_jsonb(f)::text from feature_flag f order by key");
        List<String> notesBefore = query("select to_jsonb(n)::text from note n order by id");
        assertThat(flagsBefore).hasSize(4);
        assertThat(query("select count(*) from information_schema.tables where table_name like 'reminder%'")).containsExactly("0");

        migrate("21");

        assertThat(query("select max(version::int)::text from flyway_schema_history where success")).containsExactly("21");
        assertThat(query("select to_jsonb(f)::text from feature_flag f where key<>'reminder' order by key")).isEqualTo(flagsBefore);
        assertThat(query("select to_jsonb(n)::text from note n order by id")).isEqualTo(notesBefore);
        assertThat(query("select key||':'||enabled||':'||audience||':'||coalesce(updated_by::text,'-') from feature_flag where key='reminder'"))
                .containsExactly("reminder:false:developers:-");
        assertThat(query("select count(*) from reminder_dismissal")).containsExactly("0");
        assertThat(query("select count(*) from reminder_event")).containsExactly("0");
    }

    @Test
    void 그만_보기는_사용자와_키워드가_기본_키이고_노트를_지워도_남는다() throws Exception {
        open("dismissal");
        migrate(null);
        Seed seed = seed();
        UUID other = insert("insert into app_user(display_name) values ('다른 사용자') returning id");

        execute("insert into reminder_dismissal(user_id, keyword_key) values (?, '캐시 메모리')", seed.user());
        assertThat(query("select count(*) from reminder_dismissal where created_at is not null")).containsExactly("1");
        execute("insert into reminder_dismissal(user_id, keyword_key) values (?, '캐시 메모리')", other);
        rejects("23505", "insert into reminder_dismissal(user_id, keyword_key) values (?, '캐시 메모리')", seed.user());
        rejects("23503", "insert into reminder_dismissal(user_id, keyword_key) values (?, 'x')", UUID.randomUUID());
        rejects("23514", "insert into reminder_dismissal(user_id, keyword_key) values (?, '')", seed.user());
        rejects("23514", "insert into reminder_dismissal(user_id, keyword_key) values (?, repeat('가', 401))", seed.user());
        execute("insert into reminder_dismissal(user_id, keyword_key) values (?, repeat('가', 400))", seed.user());

        execute("delete from note where id in (?, ?)", seed.noteA(), seed.noteB());
        assertThat(query("select count(*) from reminder_dismissal where user_id=?", seed.user())).containsExactly("2");

        execute("delete from app_user where id=?", seed.user());
        assertThat(query("select count(*) from reminder_dismissal")).containsExactly("1");
    }

    @Test
    void 열람_기록의_제약과_두_쪽_노트_삭제_동작() throws Exception {
        open("event");
        migrate(null);
        Seed seed = seed();
        UUID other = insert("insert into app_user(display_name) values ('다른 사용자') returning id");
        UUID otherNote = insert("insert into note(user_id, title) values (?, '남의 노트') returning id", other);
        UUID third = insert("insert into note(user_id, title) values (?, '셋째 노트') returning id", seed.user());

        UUID opened = event(seed.user(), seed.noteA(), seed.noteB(), "opened");
        event(seed.user(), seed.noteA(), seed.noteB(), "opened");
        event(seed.user(), seed.noteA(), seed.noteB(), "navigated");
        assertThat(query("select count(*) from reminder_event where id=? and created_at is not null", opened)).containsExactly("1");
        assertThat(query("select count(*) from reminder_event")).containsExactly("3");

        rejects("23505", "insert into reminder_event(id,user_id,note_id,source_note_id,keyword_key,type) values (?,?,?,?,'k','opened')",
                opened, seed.user(), seed.noteA(), seed.noteB());
        rejects("23514", "insert into reminder_event(id,user_id,note_id,source_note_id,keyword_key,type) values (?,?,?,?,'k','closed')",
                UUID.randomUUID(), seed.user(), seed.noteA(), seed.noteB());
        rejects("23514", "insert into reminder_event(id,user_id,note_id,source_note_id,keyword_key,type) values (?,?,?,?,'','opened')",
                UUID.randomUUID(), seed.user(), seed.noteA(), seed.noteB());
        // 둘 다 user_id의 노트여야 한다
        rejects("23503", "insert into reminder_event(id,user_id,note_id,source_note_id,keyword_key,type) values (?,?,?,?,'k','opened')",
                UUID.randomUUID(), seed.user(), seed.noteA(), otherNote);
        rejects("23503", "insert into reminder_event(id,user_id,note_id,source_note_id,keyword_key,type) values (?,?,?,?,'k','opened')",
                UUID.randomUUID(), seed.user(), otherNote, seed.noteB());
        rejects("23503", "insert into reminder_event(id,user_id,note_id,source_note_id,keyword_key,type) values (?,?,?,?,'k','opened')",
                UUID.randomUUID(), UUID.randomUUID(), seed.noteA(), seed.noteB());

        // 표시가 있던 노트(note_id)를 지우면 그 기록이 지워진다
        event(seed.user(), third, seed.noteB(), "opened");
        event(seed.user(), seed.noteA(), third, "navigated");
        execute("delete from note where id=?", third);
        assertThat(query("select count(*) from reminder_event")).containsExactly("3");
        // 예전 노트(source_note_id)를 지워도 그 기록이 지워진다
        UUID fourth = insert("insert into note(user_id, title) values (?, '넷째 노트') returning id", seed.user());
        event(seed.user(), seed.noteA(), fourth, "opened");
        event(seed.user(), seed.noteB(), seed.noteA(), "opened");
        execute("delete from note where id=?", seed.noteB());
        assertThat(query("select count(*) from reminder_event where note_id=? or source_note_id=?", seed.noteB(), seed.noteB())).containsExactly("0");
        assertThat(query("select count(*) from reminder_event")).containsExactly("1");
        assertThat(query("select source_note_id::text from reminder_event")).containsExactly(fourth.toString());

        // 사용자를 지우면 남은 기록도 지워진다
        execute("delete from app_user where id=?", seed.user());
        assertThat(query("select count(*) from reminder_event")).containsExactly("0");
    }

    @Test
    void 노트_삭제에_쓰는_색인이_있다() throws Exception {
        open("indexes");
        migrate(null);
        assertThat(query("select indexdef from pg_indexes where tablename='reminder_event' and indexname<>'reminder_event_pkey' order by indexname"))
                .hasSize(2)
                .allSatisfy(def -> assertThat(def).contains("(user_id, ").containsAnyOf("(user_id, note_id)", "(user_id, source_note_id)"));
    }

    private record Seed(UUID user, UUID noteA, UUID noteB) {
    }

    private Seed seed() throws SQLException {
        UUID user = insert("insert into app_user(email, display_name) values ('dev@example.com', '사용자') returning id");
        UUID noteA = insert("insert into note(user_id, title, body) values (?, '이더넷', '여러 노드가 버스 하나를 함께 쓴다.') returning id", user);
        UUID noteB = insert("insert into note(user_id, title, body) values (?, 'CPU 스케줄링', 'FCFS에서는 먼저 온 프로세스가 CPU를 쓴다.') returning id", user);
        return new Seed(user, noteA, noteB);
    }

    private UUID event(UUID user, UUID note, UUID source, String type) throws SQLException {
        UUID id = UUID.randomUUID();
        execute("insert into reminder_event(id,user_id,note_id,source_note_id,keyword_key,type) values (?,?,?,?,'캐시 메모리',?)",
                id, user, note, source, type);
        return id;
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
