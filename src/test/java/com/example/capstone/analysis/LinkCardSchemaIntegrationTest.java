package com.example.capstone.analysis;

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
 * V33(연결형 카드 저장)과 V34(기능 플래그 link_cards, docs #92). V32까지 적용한 DB에 기존 종류의 결과를 심은 뒤
 * 슈퍼유저가 아니고 TEMP 권한이 없는 계정으로 적용한다(운영과 같은 조건). 기존 행은 그대로이고 kind 값 목록만 넓어지며,
 * 새 표의 제약과 플래그의 처음 값이 계약대로인지 본다.
 */
@Testcontainers
class LinkCardSchemaIntegrationTest {
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    private Connection db;
    private String user;

    @AfterEach
    void close() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    @Test
    void V33_V34는_운영_권한으로_적용되고_기존_행은_그대로이며_kind에_link만_더한다() throws Exception {
        open("link_cards");
        migrate("32");
        UUID owner = insert("insert into app_user(email, display_name) values ('dev@example.com', '사용자') returning id");
        UUID a = insert("insert into note(user_id, title, body) values (?, '재시도 정책', '클라이언트는 응답 시간이 초과되면 같은 요청을 재전송한다.') returning id", owner);
        UUID b = insert("insert into note(user_id, title, body) values (?, 'HTTP 메서드', '멱등한 연산은 여러 번 실행해도 결과가 같다.') returning id", owner);
        UUID job = job(owner, a, "2026-12-09T01:00:00Z");
        UUID graph = result(owner, job, "graph", "g");
        UUID analogy = result(owner, job, "analogy", "n");
        rejects("23514", "update analysis_result set kind='link' where id=?", graph);
        String before = query("select string_agg(to_jsonb(r)::text, '|' order by id) from analysis_result r").getFirst();
        String flagsBefore = query("select string_agg(key||':'||enabled||':'||audience, ',' order by key) from feature_flag").getFirst();

        migrate(null);

        assertThat(query("select max(version::int)::text from flyway_schema_history where success")).containsExactly("37");
        assertThat(query("select string_agg(to_jsonb(r)::text, '|' order by id) from analysis_result r")).containsExactly(before);
        assertThat(query("select pg_get_constraintdef(oid) from pg_constraint where conrelid='analysis_result'::regclass and conname='analysis_result_kind'"))
                .singleElement().asString().contains("'graph'", "'derivation'", "'analogy'", "'link'");
        assertThat(query("select count(*) from pg_constraint c join pg_class t on t.oid=c.conrelid where t.relname in ('analysis_result','analysis_link') and not c.convalidated"))
                .containsExactly("0");
        // 플래그: 새 행 하나만 더하고 처음 값은 꺼짐·개발자 계정이다
        assertThat(query("select string_agg(key||':'||enabled||':'||audience, ',' order by key) from feature_flag where key<>'link_cards'")).containsExactly(flagsBefore);
        assertThat(query("select enabled||':'||audience||':'||(updated_by is null) from feature_flag where key='link_cards'")).containsExactly("false:developers:true");

        // 앱 계정과 같은 역할로 연결형 카드를 쓸 수 있다. reach는 null일 수 있고 warnings는 기본값이 빈 배열이다.
        UUID link = result(owner, job, "link", "l");
        String card = """
                insert into analysis_link(result_id,user_id,a_note_id,b_note_id,a_note_version,b_note_version,a_start_offset,a_end_offset,a_quote,
                 b_start_offset,b_end_offset,b_quote,reach,warnings,pair_fingerprint) values (?,?,?,?,0,0,0,5,'클라이언트',0,3,'멱등한',?,cast(? as jsonb),?)""";
        execute(card, link, owner, a, b, null, "[]", "a".repeat(64));
        assertThat(query("select coalesce(reach,'-')||':'||warnings::text from analysis_link where result_id=?", link)).containsExactly("-:[]");
        execute("insert into recommendation_external_knowledge(user_id,result_id,status,summary,source_url) values (?,?,'found','요약','https://example.com/a')", owner, link);
        UUID other = result(owner, job, "link", "m");
        rejects("23514", card, other, owner, a, b, "far", "[]", "b".repeat(64));
        rejects("23514", card, other, owner, a, b, "hop", "[\"maybe_wrong\"]", "b".repeat(64));
        rejects("23514", card, other, owner, a, b, "hop", "[\"note_may_be_wrong\",\"note_may_be_wrong\"]", "b".repeat(64));
        rejects("23514", card, other, owner, a, b, "hop", "{}", "b".repeat(64));
        rejects("23514", card, other, owner, a, b, "hop", "[]", "B".repeat(64));
        rejects("23514", card, other, owner, a, a, "hop", "[]", "b".repeat(64));
        execute(card, other, owner, a, b, "hop", "[\"conclusion_may_be_wrong\",\"note_may_be_wrong\"]", "b".repeat(64));
        rejects("23514", "insert into analysis_result(id,user_id,job_id,external_ref,identity_sha256,kind,conclusion,conditions,trace,detail,derivation_status,soundness,novelty_note_ids,"
                + "fingerprint_sha256,recommendation_id,recommendation_revision,content_sha256,claim_sha256,claim_id) values (gen_random_uuid(),?,?,'x',repeat('c',64),'bogus','결론','[]','[]','{}',"
                + "'conclusion','sound','[]',repeat('c',64),gen_random_uuid(),1,repeat('c',64),repeat('c',64),gen_random_uuid())", owner, job);

        // 노트를 지우면 그 쪽 id만 비고 행은 남는다. 결과를 지우면 카드와 출처가 함께 지워진다.
        execute("delete from note where id=?", b);
        assertThat(query("select (a_note_id is not null)||':'||(b_note_id is null) from analysis_link where result_id=?", link)).containsExactly("true:true");
        execute("delete from analysis_result where id=?", link);
        assertThat(query("select count(*) from analysis_link where result_id=?", link)).containsExactly("0");
        assertThat(query("select count(*) from recommendation_external_knowledge where result_id=?", link)).containsExactly("0");
        assertThat(query("select count(*) from analysis_result where id in (?,?)", graph, analogy)).containsExactly("2");
    }

    @Test
    void 빈_환경에도_적용된다() throws Exception {
        open("empty");
        migrate(null);
        assertThat(query("select count(*) from analysis_link")).containsExactly("0");
        assertThat(query("select enabled::text from feature_flag where key='link_cards'")).containsExactly("false");
    }

    /** 결과 하나. 종류별 저장 조건 열은 검사를 통과한 카드의 값이다. */
    private UUID result(UUID owner, UUID job, String kind, String key) throws SQLException {
        return insert("""
                insert into analysis_result(id,user_id,job_id,external_ref,identity_sha256,kind,conclusion,conditions,trace,detail,derivation_status,soundness,novelty_note_ids,
                 fingerprint_sha256,recommendation_id,recommendation_revision,content_sha256,claim_sha256,claim_id)
                values (gen_random_uuid(),?,?,?,repeat(?,64),?,'결론','[]','[]','{}','conclusion','sound','[]',repeat(?,64),gen_random_uuid(),1,repeat(?,64),repeat(?,64),gen_random_uuid())
                returning id""", owner, job, kind + ":" + key, hex(key), kind, hex(key), hex(key), hex(key));
    }

    private static String hex(String key) {
        return Integer.toHexString(Math.abs(key.hashCode()) % 16);
    }

    private UUID job(UUID user, UUID note, String createdAt) throws SQLException {
        return insert("insert into analysis_job(note_id, note_version, extractor, user_id, status, lifecycle_state, created_at) values (?, 0, 'test', ?, 'succeeded', 'succeeded', ?::timestamptz) returning id",
                note, user, createdAt);
    }

    /**
     * 운영 앱 계정과 같은 조건의 DB를 연다: 슈퍼유저가 아니고 데이터베이스의 TEMP 권한이 없으며, public 스키마에 표를 만들고 가진다.
     * 마이그레이션과 심기는 모두 이 계정으로 한다. 임시 표처럼 이 계정에 없는 권한이 필요한 문장은 여기서 실패한다.
     */
    private void open(String database) throws SQLException {
        user = database + "_owner";
        try (Connection admin = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            admin.createStatement().execute("create role " + user + " login password '" + user + "' nosuperuser nocreatedb nocreaterole");
            admin.createStatement().execute("create database " + database);
            admin.createStatement().execute("revoke temporary on database " + database + " from public");
        }
        try (Connection admin = DriverManager.getConnection(url(database), postgres.getUsername(), postgres.getPassword())) {
            admin.createStatement().execute("grant all on schema public to " + user);
        }
        db = DriverManager.getConnection(url(database), user, user);
        assertThat(query("select (rolsuper or rolcreatedb)::text from pg_roles where rolname = current_user")).containsExactly("false");
        assertThat(query("select has_database_privilege(current_user, current_database(), 'TEMP')::text")).containsExactly("false");
        rejects("42501", "create temp table temp_privilege_probe(id int)");
    }

    private String url(String database) {
        String url = postgres.getJdbcUrl();
        int slash = url.lastIndexOf('/');
        int query = url.indexOf('?', slash);
        return url.substring(0, slash + 1) + database + (query < 0 ? "" : url.substring(query));
    }

    private void migrate(String target) throws SQLException {
        String database = db.getCatalog();
        var config = Flyway.configure().dataSource(url(database), user, user)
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
