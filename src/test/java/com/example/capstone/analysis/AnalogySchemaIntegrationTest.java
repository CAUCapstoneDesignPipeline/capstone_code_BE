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
 * V20(비슷한 개념 추천 저장, #207). 자료가 든 V19 DB에 더해도 기존 행과 플래그가 그대로이고,
 * analysis_result.kind의 CHECK는 이름과 상관없이 바뀌며, 새 표의 제약과 삭제 동작이 ERD대로인지 본다.
 */
@Testcontainers
class AnalogySchemaIntegrationTest {
    private static final String HEX = "a".repeat(64);
    private static final String HEX2 = "b".repeat(64);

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
    void 자료가_든_V19_DB에_V20을_더해도_기존_행과_플래그가_그대로다() throws Exception {
        open("upgrade");
        migrate("19");
        Seed seed = seedV19();
        execute("update feature_flag set enabled=true, updated_by=?, updated_at='2026-12-01T00:00:00Z' where key='graph_v2_sand'", seed.user());
        List<String> resultsBefore = query("select to_jsonb(r)::text from analysis_result r order by id");
        List<String> flagsBefore = query("select to_jsonb(f)::text from feature_flag f order by key");
        assertThat(resultsBefore).hasSize(2);
        assertThat(flagsBefore).hasSize(3);

        migrate("20");

        assertThat(query("select max(version::int)::text from flyway_schema_history where success")).containsExactly("20");
        assertThat(query("select to_jsonb(r)::text from analysis_result r order by id")).isEqualTo(resultsBefore);
        assertThat(query("select (to_jsonb(f) - 'audience')::text from feature_flag f where key<>'analogy' order by key"))
                .isEqualTo(flagsBefore);
        assertThat(query("select key||':'||enabled||':'||audience from feature_flag order by key")).containsExactly(
                "analogy:false:developers", "graph_v2:false:all", "graph_v2_sand:true:all", "graph_v2_starfield:false:all");
        assertThat(query("select count(*) from feature_flag where key='analogy' and updated_by is null")).containsExactly("1");
        assertKindCheck();

        UUID analogy = result(seed, "analogy");
        assertThat(query("select kind from analysis_result where id=?", analogy)).containsExactly("analogy");
        rejects("23514", "update analysis_result set kind='unknown' where id=?", seed.graph());
        rejects("23514", "insert into feature_flag(key, enabled, audience) values ('other_flag', false, 'some')");
        execute("insert into feature_flag(key, enabled) values ('other_flag', false)");
        assertThat(query("select audience from feature_flag where key='other_flag'")).containsExactly("all");
    }

    @Test
    void kind의_CHECK는_이름이_달라도_찾아서_바꾼다() throws Exception {
        open("renamed");
        migrate("19");
        assertThat(query("""
                select conname from pg_constraint where conrelid='analysis_result'::regclass and contype='c'
                and pg_get_constraintdef(oid) like '%kind%'""")).containsExactly("analysis_result_kind_check");
        execute("alter table analysis_result rename constraint analysis_result_kind_check to legacy_kind_name");
        Seed seed = seedV19();

        migrate("32");

        assertKindCheck();
        result(seed, "analogy");
        rejects("23514", "update analysis_result set kind='other' where id=?", seed.derivation());
    }

    @Test
    void 새_표의_값과_중복과_외래_키_제약() throws Exception {
        open("constraints");
        migrate(null);
        Seed seed = seedV19();
        UUID other = insert("insert into app_user(display_name) values ('다른 사용자') returning id");
        UUID otherNote = insert("insert into note(user_id, title) values (?, '남의 노트') returning id", other);

        // note_paragraph_index
        execute("insert into note_paragraph_index(note_id,user_id,note_version,body_sha256,segment_profile,embedding_profile) values (?,?,0,?,'analogy-segment-1','embeddings-bge-m3-1')",
                seed.noteA(), seed.user(), HEX);
        assertThat(query("select status||':'||attempts from note_paragraph_index where note_id=?", seed.noteA())).containsExactly("pending:0");
        rejects("23505", "insert into note_paragraph_index(note_id,user_id,note_version,body_sha256,segment_profile,embedding_profile) values (?,?,1,?,'s','e')",
                seed.noteA(), seed.user(), HEX);
        rejects("23503", "insert into note_paragraph_index(note_id,user_id,note_version,body_sha256,segment_profile,embedding_profile) values (?,?,0,?,'s','e')",
                otherNote, seed.user(), HEX);
        for (String bad : new String[] {"status='done'", "body_sha256='ABC'", "attempts=-1", "note_version=-1", "segment_profile=''"}) {
            rejects("23514", "update note_paragraph_index set " + bad + " where note_id=?", seed.noteA());
        }
        execute("update note_paragraph_index set status='ready', attempts=1 where note_id=?", seed.noteA());

        // note_paragraph
        UUID paragraph = paragraph(seed.user(), seed.noteA(), 0, "[\"제목\"]", 4096);
        paragraph(seed.user(), seed.noteA(), 1, "[]", 0);
        paragraph(seed.user(), seed.noteB(), 0, "[\"a\",\"b\",\"c\",\"d\",\"e\",\"f\"]", 4096);
        rejects("23505", paragraphSql(), UUID.randomUUID(), seed.user(), seed.noteA(), 0, "[]", null);
        rejects("23503", paragraphSql(), UUID.randomUUID(), seed.user(), otherNote, 0, "[]", null);
        rejects("23514", paragraphSql(), UUID.randomUUID(), seed.user(), seed.noteA(), 2, "[\"1\",\"2\",\"3\",\"4\",\"5\",\"6\",\"7\"]", null);
        rejects("23514", paragraphSql(), UUID.randomUUID(), seed.user(), seed.noteA(), 2, "{\"a\":1}", null);
        rejects("23514", paragraphSql(), UUID.randomUUID(), seed.user(), seed.noteA(), 2, "[]", new byte[4095]);
        for (String bad : new String[] {"ordinal=-1", "end_offset=start_offset", "start_offset=-1", "start_line=0", "end_line=start_line-1",
                "body=''", "body=repeat('가',2001)", "text_sha256='x'", "position_key=''"}) {
            rejects("23514", "update note_paragraph set " + bad + " where id=?", paragraph);
        }
        execute("update note_paragraph set body=repeat('가',2000), embedding=null where id=?", paragraph);

        // analogy_memo
        String memo = "insert into analogy_memo(user_id,note_id,other_note_id,stage,input_sha256,value,vectors) values (?,?,?,?,?,'{}'::jsonb,?)";
        execute(memo, seed.user(), seed.noteA(), null, "hypothesis", HEX, new byte[8192]);
        execute(memo, seed.user(), seed.noteA(), null, "ranking", HEX, null);
        execute(memo, seed.user(), seed.noteA(), seed.noteB(), "mapping", HEX, null);
        execute(memo, seed.user(), seed.noteB(), seed.noteA(), "mapping", HEX2, null);
        rejects("23505", memo, seed.user(), seed.noteB(), null, "ranking", HEX, null);
        rejects("23514", memo, seed.user(), seed.noteA(), null, "mapping", HEX2, null);
        rejects("23514", memo, seed.user(), seed.noteA(), seed.noteB(), "ranking", HEX2, null);
        rejects("23514", memo, seed.user(), seed.noteA(), null, "verify", HEX2, null);
        rejects("23514", memo, seed.user(), seed.noteA(), null, "ranking", HEX2, new byte[4096]);
        rejects("23514", memo, seed.user(), seed.noteA(), null, "hypothesis", HEX2, new byte[100]);
        rejects("23514", memo, seed.user(), seed.noteA(), null, "hypothesis", "zz", null);
        rejects("23503", memo, seed.user(), otherNote, null, "ranking", "c".repeat(64), null);
        rejects("23503", memo, seed.user(), seed.noteA(), otherNote, "mapping", "c".repeat(64), null);

        // analysis_analogy, analysis_analogy_item
        UUID card = result(seed, "analogy");
        String analogy = """
                insert into analysis_analogy(result_id,user_id,job_id,a_note_id,b_note_id,a_note_version,b_note_version,a_heading_path,b_heading_path,
                 a_position_key,b_position_key,a_text_sha256,b_text_sha256,difference,similarity)
                values (?,?,?,?,?,0,0,cast(? as jsonb),'[]'::jsonb,'a|0|0','b|0|0',?,?,?,0.82)""";
        rejects("23514", analogy, card, seed.user(), seed.job(), seed.noteA(), seed.noteA(), "[]", HEX, HEX2, "다른 점");
        rejects("23514", analogy, card, seed.user(), seed.job(), seed.noteA(), seed.noteB(), "[]", HEX, HEX2, "가".repeat(501));
        rejects("23514", analogy, card, seed.user(), seed.job(), seed.noteA(), seed.noteB(), "\"제목\"", HEX, HEX2, "다른 점");
        rejects("23514", analogy, card, seed.user(), seed.job(), seed.noteA(), seed.noteB(), "[]", "x", HEX2, "다른 점");
        rejects("23503", analogy, UUID.randomUUID(), seed.user(), seed.job(), seed.noteA(), seed.noteB(), "[]", HEX, HEX2, "다른 점");
        rejects("23503", analogy, card, seed.user(), seed.job(), seed.noteA(), otherNote, "[]", HEX, HEX2, "다른 점");
        execute(analogy, card, seed.user(), seed.job(), seed.noteA(), seed.noteB(), "[\"제목\"]", HEX, HEX2, "다른 점");
        rejects("23505", analogy, card, seed.user(), seed.job(), seed.noteA(), seed.noteB(), "[]", HEX, HEX2, "다른 점");

        String item = """
                insert into analysis_analogy_item(result_id,ordinal,a_item,b_item,a_start_offset,a_end_offset,a_quote,b_start_offset,b_end_offset,b_quote)
                values (?,?,?,'CPU',0,?,'버스','3',5,'FCFS')""";
        for (int ordinal = 0; ordinal < 3; ordinal++) {
            execute(item, card, ordinal, "버스", 2);
        }
        rejects("23505", item, card, 0, "버스", 2);
        rejects("23514", item, card, 3, "버스", 2);
        rejects("23514", item, card, -1, "버스", 2);
        rejects("23514", item, UUID.randomUUID(), 0, "", 2);
        rejects("23514", item, card, 0, "가".repeat(81), 2);
        execute("delete from analysis_analogy_item where result_id=? and ordinal=2", card);
        rejects("23514", item, card, 2, "버스", 0);
        rejects("23503", item, UUID.randomUUID(), 0, "버스", 2);

        // analysis_analogy_run
        String run = "insert into analysis_analogy_run(job_id,user_id,status,reason,attempts,cards,started_at,finished_at) values (?,?,?,?,?,?,now(),now()+cast(? as interval))";
        rejects("23514", run, seed.job(), seed.user(), "completed", "TIMEOUT", 0, 0, "0 seconds");
        rejects("23514", run, seed.job(), seed.user(), "partial", null, 0, 0, "0 seconds");
        rejects("23514", run, seed.job(), seed.user(), "skipped", "yielded", 0, 0, "0 seconds");
        rejects("23514", run, seed.job(), seed.user(), "running", null, 0, 0, "0 seconds");
        rejects("23514", run, seed.job(), seed.user(), "partial", "TIMEOUT", 7, 0, "0 seconds");
        rejects("23514", run, seed.job(), seed.user(), "partial", "TIMEOUT", 6, 4, "0 seconds");
        rejects("23514", run, seed.job(), seed.user(), "completed", null, 0, 0, "-1 seconds");
        rejects("23503", run, UUID.randomUUID(), seed.user(), "completed", null, 0, 0, "0 seconds");
        execute(run, seed.job(), seed.user(), "partial", "YIELDED", 6, 3, "300 seconds");
        rejects("23505", run, seed.job(), seed.user(), "completed", null, 0, 0, "0 seconds");
        rejects("23514", "update analysis_analogy_run set input_tokens=-1 where job_id=?", seed.job());
        execute("update analysis_analogy_run set input_tokens=212000, output_tokens=9800 where job_id=?", seed.job());
        execute(run, seed.derivationJob(), seed.user(), "completed", null, 0, 0, "0 seconds");
    }

    @Test
    void 노트_결과_작업을_지우면_ERD대로_지우거나_비운다() throws Exception {
        open("deletes");
        migrate(null);
        Seed seed = seedV19();
        UUID card = card(seed);
        execute("insert into note_paragraph_index(note_id,user_id,note_version,body_sha256,segment_profile,embedding_profile,status) values (?,?,0,?,'s','e','ready')",
                seed.noteB(), seed.user(), HEX);
        paragraph(seed.user(), seed.noteB(), 0, "[]", 4096);
        paragraph(seed.user(), seed.noteA(), 0, "[]", 4096);
        String memo = "insert into analogy_memo(user_id,note_id,other_note_id,stage,input_sha256,value) values (?,?,?,?,?,'{}'::jsonb)";
        execute(memo, seed.user(), seed.noteA(), seed.noteB(), "mapping", HEX);
        execute(memo, seed.user(), seed.noteA(), null, "ranking", HEX);
        execute(memo, seed.user(), seed.noteB(), null, "ranking", HEX2);

        // 결과를 지우면 카드와 대응 항목을 지운다
        UUID second = result(seed, "analogy");
        execute("""
                insert into analysis_analogy(result_id,user_id,job_id,a_note_id,b_note_id,a_note_version,b_note_version,a_heading_path,b_heading_path,
                 a_position_key,b_position_key,a_text_sha256,b_text_sha256,difference,similarity)
                values (?,?,?,?,null,0,0,'[]','[]','a','b',?,?,'다른 점',0.5)""", second, seed.user(), seed.job(), seed.noteA(), HEX, HEX2);
        execute("insert into analysis_analogy_item(result_id,ordinal,a_item,b_item,a_start_offset,a_end_offset,a_quote,b_start_offset,b_end_offset,b_quote) values (?,0,'a','b',0,1,'a',0,1,'b')", second);
        execute("delete from analysis_result where id=?", second);
        assertThat(query("select count(*) from analysis_analogy where result_id=?", second)).containsExactly("0");
        assertThat(query("select count(*) from analysis_analogy_item where result_id=?", second)).containsExactly("0");

        // 작업을 지우면 실행 기록도 지운다
        execute("insert into analysis_analogy_run(job_id,user_id,status,reason,started_at,finished_at) values (?,?,'skipped','YIELDED',now(),now())",
                seed.derivationJob(), seed.user());
        execute("delete from analysis_job where id=?", seed.derivationJob());
        assertThat(query("select count(*) from analysis_analogy_run")).containsExactly("0");

        // 다른 쪽 노트(B)를 지우면 카드는 남고 b_note_id만 비며, B에 걸린 색인·문단·보관은 지운다
        execute("delete from note where id=?", seed.noteB());
        assertThat(query("select coalesce(a_note_id::text,'-')||':'||coalesce(b_note_id::text,'-') from analysis_analogy where result_id=?", card))
                .containsExactly(seed.noteA() + ":-");
        assertThat(query("select count(*) from analysis_analogy_item where result_id=?", card)).containsExactly("2");
        assertThat(query("select count(*) from note_paragraph_index")).containsExactly("0");
        assertThat(query("select note_id::text from note_paragraph")).containsExactly(seed.noteA().toString());
        assertThat(query("select stage from analogy_memo")).containsExactly("ranking");
        assertThat(query("select note_id::text from analogy_memo")).containsExactly(seed.noteA().toString());

        // 지금 노트(A)를 지우면 V24부터 작업 행은 남아 카드도 DB에서는 남고 a_note_id만 빈다.
        // 그 노트가 요청한 작업의 카드는 노트 삭제 서비스가 함께 지운다(#217, DeleteAndLeaveIntegrationTest).
        execute("insert into analysis_analogy_run(job_id,user_id,status,started_at,finished_at) values (?,?,'completed',now(),now())", seed.job(), seed.user());
        execute("delete from note where id=?", seed.noteA());
        assertThat(query("select (a_note_id is null)||':'||(b_note_id is null) from analysis_analogy where result_id=?", card)).containsExactly("true:true");
        assertThat(query("select count(*) from analysis_analogy_run")).containsExactly("1");
        for (String table : new String[] {"note_paragraph", "analogy_memo"}) {
            assertThat(query("select count(*) from " + table)).as(table).containsExactly("0");
        }
    }

    private record Seed(UUID user, UUID noteA, UUID noteB, UUID job, UUID derivationJob, UUID graph, UUID derivation) {
    }

    /** V19까지의 스키마로 사용자·노트 둘·작업 둘과 graph·derivation 결과를 넣는다. */
    private Seed seedV19() throws SQLException {
        UUID user = insert("insert into app_user(email, display_name) values ('dev@example.com', '사용자') returning id");
        UUID topicA = insert("insert into topic(user_id, name) values (?, '네트워크') returning id", user);
        UUID topicB = insert("insert into topic(user_id, name) values (?, '운영체제') returning id", user);
        UUID noteA = insert("insert into note(user_id, topic_id, title, body) values (?, ?, '이더넷', '여러 노드가 버스 하나를 함께 쓴다.') returning id", user, topicA);
        UUID noteB = insert("insert into note(user_id, topic_id, title, body) values (?, ?, 'CPU 스케줄링', 'FCFS에서는 먼저 온 프로세스가 CPU를 쓴다.') returning id", user, topicB);
        UUID job = insert("insert into analysis_job(note_id, note_version, extractor, user_id) values (?, 0, 'test', ?) returning id", noteA, user);
        execute("update analysis_job set status='succeeded' where id=?", job);
        UUID derivationJob = insert("insert into analysis_job(note_id, note_version, extractor, user_id) values (?, 0, 'test', ?) returning id", noteB, user);
        Seed seed = new Seed(user, noteA, noteB, job, derivationJob, null, null);
        return new Seed(user, noteA, noteB, job, derivationJob, result(seed, "graph"), resultIn(seed, derivationJob, "derivation"));
    }

    private UUID result(Seed seed, String kind) throws SQLException {
        return resultIn(seed, seed.job(), kind);
    }

    private UUID resultIn(Seed seed, UUID job, String kind) throws SQLException {
        UUID id = UUID.randomUUID();
        String hex = java.util.HexFormat.of().formatHex(id.toString().getBytes()).substring(0, 64);
        execute("""
                insert into analysis_result(id,user_id,job_id,external_ref,identity_sha256,kind,conclusion,conditions,trace,detail,derivation_status,soundness,
                 novelty_note_ids,fingerprint_sha256,recommendation_id,recommendation_revision,content_sha256,claim_sha256,claim_id)
                values (?,?,?,?,?,?,'결론','[]','[]','{}','conclusion','sound','[]',?,?,1,?,?,?)""",
                id, seed.user(), job, kind + ":" + id, hex, kind, hex, id, hex, hex, id);
        return id;
    }

    private UUID card(Seed seed) throws SQLException {
        UUID card = result(seed, "analogy");
        execute("""
                insert into analysis_analogy(result_id,user_id,job_id,a_note_id,b_note_id,a_note_version,b_note_version,a_heading_path,b_heading_path,
                 a_position_key,b_position_key,a_text_sha256,b_text_sha256,difference,similarity)
                values (?,?,?,?,?,0,0,'[]','[]','a','b',?,?,'다른 점',0.5)""", card, seed.user(), seed.job(), seed.noteA(), seed.noteB(), HEX, HEX2);
        for (int ordinal = 0; ordinal < 2; ordinal++) {
            execute("insert into analysis_analogy_item(result_id,ordinal,a_item,b_item,a_start_offset,a_end_offset,a_quote,b_start_offset,b_end_offset,b_quote) values (?,?,'버스','CPU',0,2,'여러',0,4,'FCFS')",
                    card, ordinal);
        }
        return card;
    }

    private static String paragraphSql() {
        return "insert into note_paragraph(id,user_id,note_id,ordinal,heading_path,position_key,start_offset,end_offset,start_line,end_line,body,text_sha256,embedding)"
                + " values (?,?,?,?,cast(? as jsonb),'제목|0|0',0,10,1,2,'문단 본문','" + HEX + "',?)";
    }

    private UUID paragraph(UUID user, UUID note, int ordinal, String headingPath, int embeddingBytes) throws SQLException {
        UUID id = UUID.randomUUID();
        execute(paragraphSql(), id, user, note, ordinal, headingPath, embeddingBytes == 0 ? null : new byte[embeddingBytes]);
        return id;
    }

    private void assertKindCheck() throws SQLException {
        assertThat(query("""
                select c.conname||'='||pg_get_constraintdef(c.oid) from pg_constraint c
                join pg_attribute a on a.attrelid=c.conrelid and a.attname='kind'
                where c.conrelid='analysis_result'::regclass and c.contype='c' and a.attnum = any(c.conkey)"""))
                .containsExactly("analysis_result_kind=CHECK ((kind = ANY (ARRAY['graph'::text, 'derivation'::text, 'analogy'::text])))");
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
        String database = db.getCatalog();
        var config = Flyway.configure().dataSource(url(database), postgres.getUsername(), postgres.getPassword())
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
