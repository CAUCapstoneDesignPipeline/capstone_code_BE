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
 * V31(추천 실행의 시간 초과 재시도 횟수와 닫힌 실행 보정, #255). 새 열과 제약이 계약대로인지,
 * V30까지 적용한 DB에 심은 행 가운데 보정 조건에 맞는 실행만 대기로 되돌아가는지 본다. 모두 슈퍼유저가 아니고 TEMP 권한이 없는 계정으로 적용한다(운영과 같은 조건).
 */
@Testcontainers
class AnalogyTimeoutRetrySchemaIntegrationTest {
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
    void 새_열은_기본값_0이고_음수를_받지_않으며_예전_코드의_쓰기가_된다() throws Exception {
        open("retry_column");
        migrate("30");
        UUID user = insert("insert into app_user(email, display_name) values ('dev@example.com', '사용자') returning id");
        UUID note = insert("insert into note(user_id, title, body) values (?, '이더넷', '본문') returning id", user);
        UUID old = job(user, note, "2026-12-07T01:00:00Z");
        execute("insert into analysis_analogy_run(job_id,user_id,status,reason,started_at,finished_at) values (?,?,'partial','TIMEOUT','2026-12-07T01:00:00Z','2026-12-07T01:05:00Z')", old, user);

        migrate(null);

        assertThat(query("select max(version::int)::text from flyway_schema_history where success")).containsExactly("36");
        assertThat(query("select data_type||':'||is_nullable||':'||column_default from information_schema.columns where table_name='analysis_analogy_run' and column_name='timeout_retries'"))
                .containsExactly("integer:NO:0");
        assertThat(query("select pg_get_constraintdef(oid) from pg_constraint where conrelid='analysis_analogy_run'::regclass and conname='analysis_analogy_run_timeout_retries'"))
                .containsExactly("CHECK ((timeout_retries >= 0))");
        assertThat(query("select timeout_retries::text from analysis_analogy_run where job_id=?", old)).containsExactly("0");
        assertThat(query("select count(*) from pg_constraint where conrelid='analysis_analogy_run'::regclass and contype='c' and not convalidated"))
                .containsExactly("0");

        // 예전 코드의 INSERT·UPSERT는 새 열을 쓰지 않는다.
        UUID job = job(user, note, "2026-12-08T01:00:00Z");
        String record = """
                insert into analysis_analogy_run(job_id,user_id,status,reason,queries,candidates,attempts,cards,input_tokens,output_tokens,started_at,finished_at)
                values (?,?,'completed',null,1,2,3,1,null,null,now() - interval '1 minute',now())
                on conflict(job_id) do update set status=excluded.status,reason=excluded.reason,started_at=excluded.started_at,finished_at=excluded.finished_at
                where analysis_analogy_run.user_id=excluded.user_id""";
        execute(record, job, user);
        execute(record, job, user);
        assertThat(query("select timeout_retries::text from analysis_analogy_run where job_id=?", job)).containsExactly("0");
        execute("update analysis_analogy_run set timeout_retries=1 where job_id=?", job);
        rejects("23514", "update analysis_analogy_run set timeout_retries=-1 where job_id=?", job);
    }

    @Test
    void V32는_운영_권한으로_적용되고_summary_행만_더_받으며_다른_제약은_그대로다() throws Exception {
        open("summary_stage");
        migrate("31");
        UUID user = insert("insert into app_user(email, display_name) values ('dev@example.com', '사용자') returning id");
        UUID note = insert("insert into note(user_id, title, body) values (?, '이더넷', '본문') returning id", user);
        String memo = "insert into analogy_memo(user_id,note_id,other_note_id,stage,input_sha256,value,vectors) values (?,?,?,?,?,'{\"summary\":\"요약\"}'::jsonb,%s)";
        String none = String.format(memo, "null");
        execute(none, user, note, null, "ranking", "a".repeat(64));
        rejects("23514", none, user, note, null, "summary", "b".repeat(64));

        migrate(null);

        assertThat(query("select max(version::int)::text from flyway_schema_history where success")).containsExactly("36");
        assertThat(query("select pg_get_constraintdef(oid) from pg_constraint where conrelid='analogy_memo'::regclass and conname='analogy_memo_stage'"))
                .singleElement().asString().contains("'hypothesis'", "'ranking'", "'mapping'", "'summary'");
        assertThat(query("select count(*) from pg_constraint where conrelid='analogy_memo'::regclass and contype='c' and not convalidated")).containsExactly("0");
        assertThat(query("select count(*) from analogy_memo where stage='ranking'")).containsExactly("1");

        // 앱 계정과 같은 역할로 summary 행을 넣을 수 있다. 값에는 요약 글만 담고 other_note_id와 vectors는 null이다.
        execute(none, user, note, null, "summary", "c".repeat(64));
        assertThat(query("select stage||':'||(other_note_id is null)||':'||(vectors is null)||':'||(value->>'summary') from analogy_memo where input_sha256=?", "c".repeat(64)))
                .containsExactly("summary:true:true:요약");

        // 기존 제약: summary 행에 other_note_id나 vectors를 넣을 수 없고, 알 수 없는 단계 값도 받지 않는다.
        rejects("23514", none, user, note, note, "summary", "d".repeat(64));
        rejects("23514", String.format(memo, "decode(repeat('00', 4096), 'hex')"), user, note, null, "summary", "e".repeat(64));
        rejects("23514", none, user, note, null, "bogus", "f".repeat(64));
        rejects("23514", none, user, note, null, "Summary", "1".repeat(64));
        assertThat(query("select count(*) from analogy_memo")).containsExactly("2");
    }

    @Test
    void 대상이_없는_새_환경에서는_아무_행도_바꾸지_않는다() throws Exception {
        open("empty");
        migrate(null);
        assertThat(query("select count(*) from analysis_analogy_run")).containsExactly("0");
        assertThat(query("select count(*) from analysis_stage")).containsExactly("0");
    }

    @Test
    void 보정은_조건에_맞는_닫힌_실행만_대기로_되돌리고_분석_단계_기록만_지운다() throws Exception {
        open("backfill");
        migrate("30");
        UUID user = insert("insert into app_user(email, display_name) values ('dev@example.com', '사용자') returning id");

        // 대상. 대기 순서(옛 queued_at)는 b, a, c이고 job_id와 무관하다.
        UUID a = scenario(user, "a", "2026-12-08T02:00:00Z", "partial", "TIMEOUT", 0);
        UUID b = scenario(user, "b", "2026-12-08T01:00:00Z", "completed", null, 0);
        UUID c = scenario(user, "c", "2026-12-09T03:00:00Z", "failed", "INTERNAL", 0);
        UUID boundary = scenario(user, "경계", "2026-12-08T00:00:00Z", "partial", "TIMEOUT", 0);
        List<UUID> targets = List.of(a, b, c, boundary);

        // 대상이 아닌 실행.
        List<UUID> others = new ArrayList<>();
        others.add(scenario(user, "카드 있음", "2026-12-08T02:00:00Z", "completed", null, 1));
        others.add(scenario(user, "건너뜀", "2026-12-08T02:00:00Z", "skipped", "AI_UNAVAILABLE", 0));
        others.add(scenario(user, "밀려남", "2026-12-08T02:00:00Z", "partial", "SUPERSEDED", 0));
        others.add(scenario(user, "하루 전", "2026-12-07T23:59:59Z", "partial", "TIMEOUT", 0));
        UUID olderJob = scenario(user, "더 새 작업", "2026-12-08T02:00:00Z", "partial", "TIMEOUT", 0);
        others.add(olderJob);
        UUID newerNote = insert("select note_id from analysis_job where id=?", olderJob);
        job(user, newerNote, "2026-12-08T05:00:00Z");
        UUID edited = scenario(user, "고쳐진 노트", "2026-12-08T02:00:00Z", "partial", "TIMEOUT", 0);
        others.add(edited);
        execute("update note set body='분석 뒤에 고친 본문' where id=(select note_id from analysis_job where id=?)", edited);
        UUID deleted = scenario(user, "지워진 노트", "2026-12-08T02:00:00Z", "partial", "TIMEOUT", 0);
        others.add(deleted);
        execute("delete from note where id=(select note_id from analysis_job where id=?)", deleted);
        UUID failedJob = scenario(user, "실패한 작업", "2026-12-08T02:00:00Z", "partial", "TIMEOUT", 0);
        others.add(failedJob);
        execute("update analysis_job set lifecycle_state='failed', status='failed' where id=?", failedJob);

        String snapshot = "select (to_jsonb(r) - 'timeout_retries')::text from analysis_analogy_run r where job_id = any(?) order by job_id";
        java.sql.Array otherIds = db.createArrayOf("uuid", others.toArray());
        List<String> othersBefore = query(snapshot, otherIds);
        List<String> stagesBefore = query("select job_id||'/'||stage_key from analysis_stage where job_id = any(?) order by 1", otherIds);
        assertThat(othersBefore).hasSize(others.size());
        assertThat(stagesBefore).hasSize(others.size() * 2);
        String before = query("select clock_timestamp()::text").getFirst();

        migrate("31");

        // 대상: 대기로 돌아가 값이 처음 상태다.
        for (UUID target : targets) {
            assertThat(query("""
                    select status||'|'||coalesce(reason,'-')||'|'||(started_at is null)||'|'||(finished_at is null)||'|'||(lease_token is null)||'|'||(lease_until is null)
                     ||'|'||queries||'|'||candidates||'|'||attempts||'|'||cards||'|'||(input_tokens is null)||'|'||(output_tokens is null)||'|'||requeues||'|'||timeout_retries
                    from analysis_analogy_run where job_id=?""", target))
                    .containsExactly("queued|-|true|true|true|true|0|0|0|0|true|true|0|0");
            assertThat(query("select (queued_at >= ?::timestamptz)::text from analysis_analogy_run where job_id=?", before, target)).containsExactly("true");
            assertThat(query("select count(*) from analysis_stage where job_id=? and stage_key like 'analogy:%'", target)).containsExactly("0");
            assertThat(query("select stage_key from analysis_stage where job_id=?", target)).containsExactly("extract:note");
        }
        // 원래의 대기 순서(옛 queued_at)가 새 queued_at에서도 같다. 경계의 시각(2026-12-08 00:00:00+00)도 대상이다.
        assertThat(query("select job_id::text from analysis_analogy_run where status='queued' order by queued_at, job_id"))
                .containsExactly(boundary.toString(), b.toString(), a.toString(), c.toString());
        assertThat(query("select count(*) from (select queued_at, lag(queued_at) over (order by queued_at) as previous from analysis_analogy_run where status='queued') q where queued_at <= previous"))
                .containsExactly("0");

        // 그 밖의 실행과 단계 기록은 하나도 바뀌지 않는다.
        assertThat(query(snapshot, otherIds)).isEqualTo(othersBefore);
        assertThat(query("select count(*) from analysis_analogy_run where timeout_retries <> 0")).containsExactly("0");
        assertThat(query("select job_id||'/'||stage_key from analysis_stage where job_id = any(?) order by 1", otherIds)).isEqualTo(stagesBefore);
    }

    /** 노트·성공한 작업·스냅숏(본문 그대로)·닫힌 실행·단계 기록 둘(analogy 하나, 다른 단계 하나)을 만든다. 실행은 수와 토큰, 되돌린 횟수와 표시가 남은 모양이다. */
    private UUID scenario(UUID user, String title, String queuedAt, String status, String reason, int cards) throws SQLException {
        UUID note = insert("insert into note(user_id, title, body) values (?, ?, '본문') returning id", user, title);
        UUID job = job(user, note, "2026-12-07T00:00:00Z");
        execute("""
                insert into analysis_snapshot(id,user_id,job_id,note_id,original_note_id,note_version,input_revision,title,body,body_sha256)
                values (gen_random_uuid(),?,?,?,?,0,0,?,'본문',repeat('a',64))""", user, job, note, note, title);
        execute("""
                insert into analysis_analogy_run(job_id,user_id,status,reason,queries,candidates,attempts,cards,input_tokens,output_tokens,
                 started_at,finished_at,queued_at,lease_token,lease_until,requeues)
                values (?,?,?,?,3,5,4,?,100,50,?::timestamptz + interval '1 minute',?::timestamptz + interval '6 minutes',?::timestamptz,gen_random_uuid(),?::timestamptz,2)""",
                job, user, status, reason, cards, queuedAt, queuedAt, queuedAt, queuedAt);
        stage(user, job, "analogy:hypothesis");
        stage(user, job, "extract:note");
        return job;
    }

    private void stage(UUID user, UUID job, String key) throws SQLException {
        execute("insert into analysis_stage(id,user_id,job_id,stage_key,operation,request_sha256,response,attempts,duration_ms) values (gen_random_uuid(),?,?,?,'test',repeat('b',64),'{}'::jsonb,3,10)",
                user, job, key);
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
