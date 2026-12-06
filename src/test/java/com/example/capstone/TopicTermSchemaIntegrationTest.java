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
 * V22(주제의 수강 학기, #210). 자료가 든 V21 DB에 덧붙여도 기존 행이 그대로이고 새 열이 NULL이며,
 * 새 제약이 ERD대로 동작하는지 본다.
 */
@Testcontainers
class TopicTermSchemaIntegrationTest {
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
    void 자료가_든_V21_DB에_V22를_덧붙여도_기존_행이_그대로고_새_열은_비어_있다() throws Exception {
        open("upgrade");
        migrate("21");
        UUID user = insert("insert into app_user(email, display_name) values ('dev@example.com', '사용자') returning id");
        UUID root = insert("insert into topic(user_id, name, color_slot) values (?, '운영체제', 3) returning id", user);
        insert("insert into topic(user_id, parent_id, name) values (?, ?, '메모리') returning id", user, root);
        insert("insert into topic(user_id, name) values (?, '색 없는 주제') returning id", user);
        insert("insert into note(user_id, topic_id, title, body) values (?, ?, '스케줄링', '본문') returning id", user, root);
        List<String> topicsBefore = query("select to_jsonb(t)::text from topic t order by id");
        List<String> notesBefore = query("select to_jsonb(n)::text from note n order by id");
        List<String> flagsBefore = query("select to_jsonb(f)::text from feature_flag f order by key");
        assertThat(topicsBefore).hasSize(3);
        assertThat(query("select count(*) from information_schema.columns where table_name='topic' and column_name in ('term_year','term')"))
                .containsExactly("0");

        migrate(null);

        assertThat(query("select max(version::int)::text from flyway_schema_history where success")).containsExactly("22");
        assertThat(query("select (to_jsonb(t) - 'term_year' - 'term')::text from topic t order by id")).isEqualTo(topicsBefore);
        assertThat(query("select count(*) from topic where term_year is null and term is null")).containsExactly("3");
        assertThat(query("select to_jsonb(n)::text from note n order by id")).isEqualTo(notesBefore);
        assertThat(query("select to_jsonb(f)::text from feature_flag f order by key")).isEqualTo(flagsBefore);
        assertThat(query("select column_name||':'||data_type||':'||is_nullable||':'||coalesce(column_default,'-') from information_schema.columns "
                + "where table_name='topic' and column_name in ('term_year','term') order by column_name"))
                .containsExactly("term:text:YES:-", "term_year:smallint:YES:-");
    }

    @Test
    void 연도_범위_학기_값_짝_최상위_제약이_걸려_있다() throws Exception {
        open("constraints");
        migrate(null);
        UUID user = insert("insert into app_user(email, display_name) values ('dev@example.com', '사용자') returning id");
        UUID root = insert("insert into topic(user_id, name) values (?, '운영체제') returning id", user);
        UUID child = insert("insert into topic(user_id, parent_id, name) values (?, ?, '메모리') returning id", user, root);

        for (String term : List.of("first", "summer", "second", "winter")) {
            execute("update topic set term_year=2000, term=? where id=?", term, root);
            execute("update topic set term_year=2100, term=? where id=?", term, root);
        }
        execute("update topic set term_year=null, term=null where id=?", root);
        assertThat(query("select count(*) from topic where term_year is null and term is null")).containsExactly("2");

        rejects("23514", "update topic set term_year=1999, term='first' where id=?", root);
        rejects("23514", "update topic set term_year=2101, term='first' where id=?", root);
        rejects("23514", "update topic set term_year=2026, term='spring' where id=?", root);
        rejects("23514", "update topic set term_year=2026, term='FIRST' where id=?", root);
        rejects("23514", "update topic set term_year=2026 where id=?", root);
        rejects("23514", "update topic set term='first' where id=?", root);
        execute("update topic set term_year=2026, term='first' where id=?", root);
        rejects("23514", "update topic set term=null where id=?", root);
        rejects("23514", "update topic set term_year=null where id=?", root);
        // 하위 주제에는 값이 없다
        rejects("23514", "update topic set term_year=2026, term='first' where id=?", child);
        // 값이 있는 최상위 주제를 다른 주제 아래로 옮기려면 먼저 비워야 한다
        UUID other = insert("insert into topic(user_id, name) values (?, '다른 주제') returning id", user);
        rejects("23514", "update topic set parent_id=? where id=?", other, root);
        execute("update topic set term_year=null, term=null, parent_id=? where id=?", other, root);
        rejects("23514", "insert into topic(user_id, parent_id, name, term_year, term) values (?, ?, '새 하위', 2026, 'first')", user, other);
        execute("insert into topic(user_id, name, term_year, term) values (?, '새 최상위', 2026, 'second')", user);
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
