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
 * V28(추천 실행의 대기·실행 중 상태, #233). 기존 끝난 행이 새 제약을 모두 통과하고,
 * 대기·실행 중·끝난 상태별 시각·이유·살아 있다는 표시 제약과 인덱스가 계약대로인지 본다.
 */
@Testcontainers
class AnalogyRunQueueSchemaIntegrationTest {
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
    void 끝난_행이_든_V27_DB에_V28을_더해도_기존_행이_그대로고_예전_코드의_쓰기가_된다() throws Exception {
        open("upgrade");
        migrate("27");
        UUID user = insert("insert into app_user(email, display_name) values ('dev@example.com', '사용자') returning id");
        UUID note = insert("insert into note(user_id, title, body) values (?, '이더넷', '본문') returning id", user);
        String[][] oldRows = {{"completed", null}, {"partial", "TIMEOUT"}, {"skipped", "YIELDED"}, {"failed", "INTERNAL"}, {"partial", "SUPERSEDED"}};
        List<UUID> jobs = new ArrayList<>();
        for (String[] row : oldRows) {
            UUID job = job(note, user);
            execute("insert into analysis_analogy_run(job_id,user_id,status,reason,started_at,finished_at) values (?,?,?,?,now() - interval '1 hour',now())",
                    job, user, row[0], row[1]);
            jobs.add(job);
        }
        List<String> before = query("select (to_jsonb(r) - 'queued_at' - 'lease_token' - 'lease_until' - 'requeues')::text from analysis_analogy_run r order by job_id");
        assertThat(before).hasSize(5);

        migrate(null);

        assertThat(query("select max(version::int)::text from flyway_schema_history where success")).containsExactly("28");
        assertThat(query("select (to_jsonb(r) - 'queued_at' - 'lease_token' - 'lease_until' - 'requeues')::text from analysis_analogy_run r order by job_id"))
                .isEqualTo(before);
        assertThat(query("select count(*) from analysis_analogy_run where queued_at = started_at and lease_token is null and lease_until is null and requeues = 0"))
                .containsExactly("5");
        assertThat(query("select count(*) from pg_constraint where conrelid='analysis_analogy_run'::regclass and contype='c' and not convalidated"))
                .containsExactly("0");

        // 예전 코드의 INSERT는 queued_at 없이 끝난 행을 넣는다.
        UUID job = job(note, user);
        String record = """
                insert into analysis_analogy_run(job_id,user_id,status,reason,queries,candidates,attempts,cards,input_tokens,output_tokens,started_at,finished_at)
                values (?,?,'completed',null,1,2,3,1,null,null,now() - interval '1 minute',now())
                on conflict(job_id) do update set status=excluded.status,reason=excluded.reason,queries=excluded.queries,candidates=excluded.candidates,
                 attempts=excluded.attempts,cards=excluded.cards,input_tokens=excluded.input_tokens,output_tokens=excluded.output_tokens,
                 started_at=excluded.started_at,finished_at=excluded.finished_at
                where analysis_analogy_run.user_id=excluded.user_id""";
        execute(record, job, user);
        assertThat(query("select (queued_at is not null)||':'||requeues from analysis_analogy_run where job_id=?", job)).containsExactly("true:0");
        // 같은 작업을 다시 돌았을 때의 UPSERT(DO UPDATE)도 된다.
        execute(record, job, user);
        // 새 코드의 대기·실행 중 행을 예전 코드의 UPSERT가 끝난 행으로 덮어써도 된다(되돌리기).
        UUID running = job(note, user);
        execute("insert into analysis_analogy_run(job_id,user_id,status,started_at,lease_token,lease_until) values (?,?,'running',now(),gen_random_uuid(),now())", running, user);
        execute(record, running, user);
        assertThat(query("select status from analysis_analogy_run where job_id=?", running)).containsExactly("completed");
    }

    @Test
    void 대기_실행_중_끝난_상태의_시각_이유_살아_있다는_표시_제약() throws Exception {
        open("constraints");
        migrate(null);
        UUID user = insert("insert into app_user(email, display_name) values ('dev@example.com', '사용자') returning id");
        UUID note = insert("insert into note(user_id, title, body) values (?, '이더넷', '본문') returning id", user);

        // queued: 시작·종료 시각 없이 만들 수 있고 queued_at은 직접 쓰거나 기본값을 쓴다.
        UUID queued = job(note, user);
        execute("insert into analysis_analogy_run(job_id,user_id,status,queued_at) values (?,?,'queued','2026-12-01T00:00:00Z')", queued, user);
        assertThat(query("select status||':'||coalesce(reason,'-')||':'||(started_at is null)||':'||(finished_at is null)||':'||requeues||':'||attempts||':'||cards from analysis_analogy_run where job_id=?", queued))
                .containsExactly("queued:-:true:true:0:0:0");
        UUID defaulted = job(note, user);
        execute("insert into analysis_analogy_run(job_id,user_id,status) values (?,?,'queued')", defaulted, user);
        assertThat(query("select (queued_at is not null)::text from analysis_analogy_run where job_id=?", defaulted)).containsExactly("true");
        rejects("23502", "insert into analysis_analogy_run(job_id,user_id,status,queued_at) values (?,?,'queued',null)", job(note, user), user);
        rejects("23514", "insert into analysis_analogy_run(job_id,user_id,status,finished_at) values (?,?,'queued',now())", job(note, user), user);
        rejects("23514", "insert into analysis_analogy_run(job_id,user_id,status,reason) values (?,?,'queued','TIMEOUT')", job(note, user), user);
        rejects("23514", "insert into analysis_analogy_run(job_id,user_id,status) values (?,?,'waiting')", job(note, user), user);

        // running: 시작 시각과 살아 있다는 표시가 있고 종료 시각과 이유는 없다.
        String running = "insert into analysis_analogy_run(job_id,user_id,status,reason,started_at,finished_at,lease_token,lease_until) values (?,?,'running',?,?,?,?,?)";
        UUID token = UUID.randomUUID();
        rejects("23514", running, job(note, user), user, null, null, null, token, now());
        rejects("23514", running, job(note, user), user, null, now(), now(), token, now());
        rejects("23514", running, job(note, user), user, "TIMEOUT", now(), null, token, now());
        rejects("23514", running, job(note, user), user, null, now(), null, null, null);
        rejects("23514", running, job(note, user), user, null, now(), null, token, null);
        UUID live = job(note, user);
        execute(running, live, user, null, now(), null, token, now());
        // 대기로 되돌리기: 표시를 지우고 횟수를 올린다.
        execute("update analysis_analogy_run set status='queued', started_at=null, lease_token=null, lease_until=null, requeues=requeues+1 where job_id=?", live);
        assertThat(query("select status||':'||requeues from analysis_analogy_run where job_id=?", live)).containsExactly("queued:1");
        rejects("23514", "update analysis_analogy_run set requeues=-1 where job_id=?", live);

        // 끝난 상태: 시작·종료 시각이 모두 있고 순서가 맞고, completed만 reason이 NULL이다.
        String done = "insert into analysis_analogy_run(job_id,user_id,status,reason,started_at,finished_at) values (?,?,?,?,now(),?)";
        for (String status : new String[] {"completed", "partial", "skipped", "failed"}) {
            String reason = status.equals("completed") ? null : "TIMEOUT";
            rejects("23514", done, job(note, user), user, status, reason, null);
            rejects("23514", "insert into analysis_analogy_run(job_id,user_id,status,reason,finished_at) values (?,?,?,?,now())", job(note, user), user, status, reason);
            rejects("23514", done, job(note, user), user, status, reason, java.sql.Timestamp.valueOf("2000-01-01 00:00:00"));
            execute(done, job(note, user), user, status, reason, later());
        }
        rejects("23514", done, job(note, user), user, "completed", "TIMEOUT", later());
        rejects("23514", done, job(note, user), user, "partial", null, later());
        rejects("23514", done, job(note, user), user, "skipped", "disabled", later());
        // 대기·실행 중 행을 끝난 상태로 닫는 UPDATE는 시각이 채워져야 한다.
        rejects("23514", "update analysis_analogy_run set status='skipped', reason='SUPERSEDED', finished_at=now() where job_id=?", queued);
        execute("update analysis_analogy_run set status='skipped', reason='SUPERSEDED', started_at=now(), finished_at=now() where job_id=?", queued);
        // 작업을 지우면 대기 행도 함께 지운다.
        execute("delete from analysis_job where id=?", defaulted);
        assertThat(query("select count(*) from analysis_analogy_run where job_id=?", defaulted)).containsExactly("0");
    }

    @Test
    void 인덱스는_대기와_실행_중_행만_담고_작업자의_조회가_쓴다() throws Exception {
        open("indexes");
        migrate(null);
        assertThat(query("""
                select indexname||'='||regexp_replace(indexdef, '^.* USING ', '') from pg_indexes
                where tablename='analysis_analogy_run' and indexname <> 'analysis_analogy_run_pkey' order by indexname""")).containsExactly(
                "analysis_analogy_run_lease=btree (lease_until) WHERE (status = 'running'::text)",
                "analysis_analogy_run_queue=btree (queued_at, job_id) WHERE (status = 'queued'::text)");

        UUID user = insert("insert into app_user(email, display_name) values ('dev@example.com', '사용자') returning id");
        UUID note = insert("insert into note(user_id, title, body) values (?, '이더넷', '본문') returning id", user);
        UUID first = job(note, user);
        UUID second = job(note, user);
        UUID third = job(note, user);
        execute("insert into analysis_analogy_run(job_id,user_id,status,queued_at) values (?,?,'queued','2026-12-01T00:02:00Z')", first, user);
        execute("insert into analysis_analogy_run(job_id,user_id,status,queued_at) values (?,?,'queued','2026-12-01T00:01:00Z')", second, user);
        execute("insert into analysis_analogy_run(job_id,user_id,status,started_at,lease_token,lease_until) values (?,?,'running','2026-12-01T00:00:00Z',gen_random_uuid(),'2026-12-01T00:00:30Z')", third, user);
        assertThat(query("select job_id::text from analysis_analogy_run where status='queued' order by queued_at, job_id limit 1 for update skip locked"))
                .containsExactly(second.toString());
        assertThat(query("select job_id::text from analysis_analogy_run where status='running' and lease_until < '2026-12-01T00:01:00Z'"))
                .containsExactly(third.toString());
        // 한 노트의 대기 행은 작업의 note_id로 찾는다(note_id 열을 따로 두지 않는다). 노트를 지워도 작업 행이 남아 찾을 수 있다(V24).
        String sameNote = "select r.job_id::text from analysis_analogy_run r join analysis_job j on j.user_id=r.user_id and j.id=r.job_id where r.status='queued' and j.note_id=? order by r.queued_at";
        assertThat(query(sameNote, note)).containsExactly(second.toString(), first.toString());
        execute("delete from note where id=?", note);
        assertThat(query(sameNote, note)).containsExactly(second.toString(), first.toString());
    }

    private UUID job(UUID note, UUID user) throws SQLException {
        UUID job = insert("insert into analysis_job(note_id, note_version, extractor, user_id) values (?, 0, 'test', ?) returning id", note, user);
        execute("update analysis_job set status='succeeded' where id=?", job);
        return job;
    }

    private static java.sql.Timestamp now() {
        return new java.sql.Timestamp(System.currentTimeMillis());
    }

    /** SQL now()(트랜잭션 시작, 마이크로초)보다 확실히 뒤인 시각. 밀리초로 자른 JVM 시각은 같은 순간의 now()보다 앞설 수 있다. */
    private static java.sql.Timestamp later() {
        return new java.sql.Timestamp(System.currentTimeMillis() + 1_000);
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
