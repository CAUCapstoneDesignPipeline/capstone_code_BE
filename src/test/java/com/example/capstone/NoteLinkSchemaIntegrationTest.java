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
 * V23(연결한 노트 저장, #213). 자료가 든 V22 DB에 덧붙여도 기존 행이 기본값으로 그대로 읽히고,
 * 새 표와 열의 제약, 연결을 지울 때의 SET NULL이 ERD대로인지 본다.
 */
@Testcontainers
class NoteLinkSchemaIntegrationTest {
    private static final String SHA = "9f2c4e1a7b3d5f6081a2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718";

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
    void 자료가_든_V22_DB에_V23을_덧붙여도_기존_행은_기본값으로_그대로고_플래그_둘이_꺼진_채_는다() throws Exception {
        open("upgrade");
        migrate("22");
        UUID user = insert("insert into app_user(email, display_name) values ('dev@example.com', '사용자') returning id");
        UUID root = insert("insert into topic(user_id, name, color_slot, term_year, term) values (?, '운영체제', 3, 2026, 'first') returning id", user);
        UUID note = insert("insert into note(user_id, topic_id, title, body, version) values (?, ?, '스케줄링', '본문', 2) returning id", user, root);
        insert("insert into note(user_id, title) values (?, '미분류 노트') returning id", user);
        insert("insert into analysis_job(id, note_id, note_version, status, extractor, user_id, lifecycle_state) "
                + "values (gen_random_uuid(), ?, 2, 'succeeded', 'fixture', ?, 'succeeded') returning id", note, user);
        execute("update feature_flag set enabled=true, audience='all', updated_by=? where key='analogy'", user);
        List<String> notesBefore = query("select to_jsonb(n)::text from note n order by id");
        List<String> topicsBefore = query("select to_jsonb(t)::text from topic t order by id");
        List<String> jobsBefore = query("select to_jsonb(j)::text from analysis_job j order by id");
        List<String> flagsBefore = query("select to_jsonb(f)::text from feature_flag f order by key");
        assertThat(query("select count(*) from information_schema.tables where table_name='note_link'")).containsExactly("0");

        migrate("23");

        assertThat(query("select max(version::int)::text from flyway_schema_history where success")).containsExactly("23");
        assertThat(query("select (to_jsonb(n) - 'source' - 'link_id' - 'external_path' - 'external_sha256' - 'external_modified_at' "
                + "- 'external_seen_seq' - 'external_missing' - 'example_set')::text from note n order by id")).isEqualTo(notesBefore);
        assertThat(query("select count(*) from note where source='manual' and link_id is null and external_path is null and external_sha256 is null "
                + "and external_modified_at is null and external_seen_seq is null and not external_missing and example_set is null"))
                .containsExactly("2");
        assertThat(query("select (to_jsonb(t) - 'example_set')::text from topic t order by id")).isEqualTo(topicsBefore);
        assertThat(query("select count(*) from topic where example_set is null")).containsExactly("1");
        assertThat(query("select (to_jsonb(j) - 'queue_class')::text from analysis_job j order by id")).isEqualTo(jobsBefore);
        assertThat(query("select queue_class from analysis_job")).containsExactly("single");
        assertThat(query("select to_jsonb(f)::text from feature_flag f where key not in ('connections_home','folder_link') order by key"))
                .isEqualTo(flagsBefore);
        assertThat(query("select key||':'||enabled||':'||audience||':'||coalesce(updated_by::text,'-') from feature_flag "
                + "where key in ('connections_home','folder_link') order by key"))
                .containsExactly("connections_home:false:developers:-", "folder_link:false:developers:-");
        assertThat(query("select count(*) from note_link")).containsExactly("0");
    }

    @Test
    void 새_열과_연결_표의_제약이_걸려_있고_연결을_지우면_노트의_link_id만_비운다() throws Exception {
        open("constraints");
        migrate(null);
        UUID user = insert("insert into app_user(email, display_name) values ('dev@example.com', '사용자') returning id");
        UUID other = insert("insert into app_user(email, display_name) values ('other@example.com', '다른 사용자') returning id");
        UUID link = insert("insert into note_link(user_id, kind, name) values (?, 'folder', '강의 노트') returning id", user);
        assertThat(query("select sync_seq||':'||(sync_id is null)||':'||(last_synced_at is null) from note_link")).containsExactly("0:true:true");

        // note_link
        rejects("23514", "insert into note_link(user_id, kind, name) values (?, 'notion', '노션')", user);
        rejects("23514", "insert into note_link(user_id, kind, name) values (?, 'folder', '')", user);
        rejects("23514", "insert into note_link(user_id, kind, name) values (?, 'folder', ?)", user, "가".repeat(101));
        rejects("23514", "update note_link set sync_id=gen_random_uuid() where id=?", link);
        rejects("23514", "update note_link set sync_seq=-1 where id=?", link);
        execute("update note_link set sync_id=gen_random_uuid(), sync_started_at=now(), sync_seq=1 where id=?", link);

        // 직접 쓴 노트는 바깥 경로가 없고, 연결된 노트는 바깥 경로가 있다
        rejects("23514", "insert into note(user_id, title, source) values (?, '출처 틀림', 'notion')", user);
        rejects("23514", "insert into note(user_id, title, external_path) values (?, '경로만', 'a.md')", user);
        rejects("23514", "insert into note(user_id, title, source) values (?, '경로 없음', 'folder')", user);
        rejects("23514", "insert into note(user_id, title, source, external_path) values (?, '빈 경로', 'folder', '')", user);
        rejects("23514", "insert into note(user_id, title, source, external_path) values (?, '긴 경로', 'folder', ?)", user, "a".repeat(1025));
        rejects("23514", "insert into note(user_id, title, source, external_path, external_sha256) values (?, '해시', 'folder', 'a.md', 'XYZ')", user);
        rejects("23514", "insert into note(user_id, title, source, external_path, external_seen_seq) values (?, '차수', 'folder', 'a.md', -1)", user);
        rejects("23514", "insert into note(user_id, title, example_set) values (?, '예시', '')", user);
        rejects("23514", "insert into topic(user_id, name, example_set) values (?, '예시 주제', '')", user);
        execute("insert into note(user_id, title, example_set) values (?, '예시 노트', 'cs-basics')", user);
        execute("insert into topic(user_id, name, example_set) values (?, '예시 주제', 'cs-basics')", user);

        UUID linked = insert("insert into note(user_id, title, source, link_id, external_path, external_sha256, external_modified_at, external_seen_seq) "
                + "values (?, '프로세스', 'folder', ?, '운영체제/프로세스.md', ?, now(), 1) returning id", user, link, SHA);
        // 직접 쓴 노트는 연결을 가질 수 없고, 같은 연결의 같은 경로는 하나다
        rejects("23514", "insert into note(user_id, title, link_id) values (?, '직접', ?)", user, link);
        rejects("23505", "insert into note(user_id, title, source, link_id, external_path) values (?, '같은 경로', 'folder', ?, '운영체제/프로세스.md')", user, link);
        // 다른 사용자의 연결은 가리킬 수 없다
        rejects("23503", "insert into note(user_id, title, source, link_id, external_path) values (?, '남의 연결', 'folder', ?, 'b.md')", other, link);

        // 연결을 지우면 노트는 남고 link_id만 비며, 바깥 경로와 출처는 남는다. 끊긴 노트끼리는 경로가 겹쳐도 된다
        execute("delete from note_link where id=?", link);
        assertThat(query("select source||':'||(link_id is null)||':'||external_path||':'||external_sha256 from note where id=?", linked))
                .containsExactly("folder:true:운영체제/프로세스.md:" + SHA);
        execute("insert into note(user_id, title, source, external_path) values (?, '프로세스 사본', 'folder', '운영체제/프로세스.md')", user);

        // 사용자를 지우면 연결도 지운다
        UUID second = insert("insert into note_link(user_id, kind, name) values (?, 'folder', '다른 폴더') returning id", other);
        execute("delete from app_user where id=?", other);
        assertThat(query("select count(*) from note_link where id=?", second)).containsExactly("0");
    }

    @Test
    void 분석_작업의_queue_class는_single과_batch만_받는다() throws Exception {
        open("queue");
        migrate(null);
        UUID user = insert("insert into app_user(email, display_name) values ('dev@example.com', '사용자') returning id");
        UUID note = insert("insert into note(user_id, title) values (?, '노트') returning id", user);
        UUID job = insert("insert into analysis_job(id, note_id, note_version, status, extractor, user_id, lifecycle_state) "
                + "values (gen_random_uuid(), ?, 0, 'succeeded', 'fixture', ?, 'succeeded') returning id", note, user);
        assertThat(query("select queue_class from analysis_job where id=?", job)).containsExactly("single");
        execute("update analysis_job set queue_class='batch' where id=?", job);
        rejects("23514", "update analysis_job set queue_class='bulk' where id=?", job);
        rejects("23502", "update analysis_job set queue_class=null where id=?", job);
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
