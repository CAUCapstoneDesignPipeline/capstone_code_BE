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

/**
 * V26(로그인 튜토리얼 기능 플래그, #235). 자료가 든 V25 DB에 덧붙여도 기존 행과 표가 그대로이고,
 * 꺼짐·developers인 login_tutorial 행 하나만 는다.
 */
@Testcontainers
class LoginTutorialSchemaIntegrationTest {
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
    void 자료가_든_V25_DB에_V26을_덧붙여도_기존_행이_그대로고_login_tutorial_플래그만_는다() throws Exception {
        open("upgrade");
        migrate("25");
        UUID user = insert("insert into app_user(email, display_name) values ('dev@example.com', '사용자') returning id");
        insert("insert into note(user_id, title, body) values (?, '이더넷', '여러 노드가 버스 하나를 함께 쓴다.') returning id", user);
        execute("update feature_flag set enabled=true, audience='all', updated_by=?, updated_at='2026-12-01T00:00:00Z' where key='reminder'", user);
        List<String> flagsBefore = query("select to_jsonb(f)::text from feature_flag f order by key");
        List<String> notesBefore = query("select to_jsonb(n)::text from note n order by id");
        List<String> tablesBefore = query("select table_name from information_schema.tables where table_schema='public' order by table_name");
        assertThat(flagsBefore).hasSize(7);
        assertThat(query("select count(*) from feature_flag where key='login_tutorial'")).containsExactly("0");

        migrate("26");

        assertThat(query("select max(version::int)::text from flyway_schema_history where success")).containsExactly("26");
        assertThat(query("select to_jsonb(f)::text from feature_flag f where key<>'login_tutorial' order by key")).isEqualTo(flagsBefore);
        assertThat(query("select to_jsonb(n)::text from note n order by id")).isEqualTo(notesBefore);
        assertThat(query("select table_name from information_schema.tables where table_schema='public' order by table_name"))
                .isEqualTo(tablesBefore);
        assertThat(query("select key||':'||enabled||':'||audience||':'||coalesce(updated_by::text,'-') from feature_flag where key='login_tutorial'"))
                .containsExactly("login_tutorial:false:developers:-");
        assertThat(query("select count(*) from feature_flag")).containsExactly("8");
    }

    @Test
    void 빈_DB에_처음부터_적용해도_login_tutorial은_꺼짐이다() throws Exception {
        open("fresh");
        migrate(null);
        assertThat(query("select enabled||':'||audience from feature_flag where key='login_tutorial'")).containsExactly("false:developers");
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
}
