package com.example.capstone.reminder.repository;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 다른 뜻 판정 실행 줄(reminder_sense_run, V30, docs #77). 노트당 한 행이다. 분석 작업이 일반 결과를 게시하는 트랜잭션에서 대기(queued)로 만들고,
 * 판정 전용 worker가 가장 오래된 대기 행을 하나씩 실행 중(running)으로 바꿔 살아 있다는 표시(lease)를 남기며 돌린 뒤 끝난 상태로 닫는다.
 * 모든 쓰기는 그 행의 (user_id, note_id) 범위이고, 실행 중 행은 lease_token이 같을 때만 바꾼다. 문장·키워드는 넣지 않는다.
 * <p>
 * 잠금 순서: 분석 작업의 완료(사용자 행 → 이 행)와 판정 저장(사용자 행 → 이 행 → 판정 행), 노트 삭제(사용자 행 → 노트 → 함께 지움)는 사용자 행을 먼저 잡는다.
 * 선점·살아 있다는 표시·건너뛰기·실패로 닫기는 이 행만 잠그고 다른 행을 기다리지 않는다. 그래서 완료 트랜잭션이 이 표 때문에 교착에 빠지지 않는다.
 * PostgreSQL 전용 SQL이다.
 */
@Repository
public class ReminderSenseRunRepository {
    /** 살아 있다는 표시의 길이(계약 60초). */
    public static final int LEASE_SECONDS = 60;
    /** 표시가 끊긴 실행을 대기로 되돌리는 횟수(계약 2번). 그 뒤에 또 끊기면 failed·LEASE_EXPIRED로 닫는다. */
    public static final int REQUEUE_LIMIT = 2;

    private final EntityManager entityManager;
    private final ObjectMapper mapper;
    private final javax.sql.DataSource dataSource;

    public ReminderSenseRunRepository(EntityManager entityManager, ObjectMapper mapper, javax.sql.DataSource dataSource) {
        this.entityManager = entityManager;
        this.mapper = mapper;
        this.dataSource = dataSource;
    }

    private static final String ENQUEUE = """
            insert into reminder_sense_run(user_id,note_id,job_id,status,queued_at)
            select n.user_id,n.id,?,'queued',clock_timestamp() from note n where n.user_id=? and n.id=?
            on conflict(user_id,note_id) do update set job_id=excluded.job_id,run_id=null,status='queued',reason=null,pairs=0,decided=0,
             input_tokens=null,output_tokens=null,requeues=0,lease_token=null,lease_until=null,queued_at=excluded.queued_at,started_at=null,finished_at=null
            """;

    /**
     * 분석 작업이 일반 결과를 게시하는 트랜잭션에서 그 노트의 행을 대기로 만든다. 행이 이미 있으면(끝났거나 실행 중이어도) 다시 대기로 돌리고 job_id·queued_at을
     * 새로 쓰며 수와 살아 있다는 표시를 비운다(실행 중이던 worker는 표시를 잃어 끝난 기록을 쓰지 못한다).
     * 노트 행에서 골라 넣으므로 노트가 없으면 0행이고 외래 키 오류가 나지 않는다.
     * <p>
     * 이 UPSERT는 지금 트랜잭션의 JDBC 연결에서 savepoint 안에 실행한다(분석 완료 트랜잭션용). 실패하면 savepoint까지만 되돌리고
     * 예외를 던진다. 바깥 트랜잭션은 그대로 커밋할 수 있다: 이 SQL은 JPA(Hibernate)를 거치지 않으므로 실패가 JPA 트랜잭션을 rollback-only로 만들지 않는다.
     * 트랜잭션 매니저(JpaTransactionManager)가 중첩 트랜잭션을 지원하지 않아 JDBC savepoint를 직접 쓴다. 지금 트랜잭션에 묶인 연결이 아니면 아무것도 하지 않고
     * IllegalStateException이다(다른 연결로 쓰면 바깥 트랜잭션이 잠근 사용자 행을 기다리며 교착한다).
     */
    public void enqueueInSavepoint(UUID user, UUID note, UUID job) {
        java.sql.Connection connection = org.springframework.jdbc.datasource.DataSourceUtils.getConnection(dataSource);
        try {
            if (!org.springframework.jdbc.datasource.DataSourceUtils.isConnectionTransactional(connection, dataSource)) {
                throw new IllegalStateException("No transactional connection for reminder sense enqueue");
            }
            java.sql.Savepoint savepoint = connection.setSavepoint();
            try (java.sql.PreparedStatement statement = connection.prepareStatement(ENQUEUE)) {
                statement.setObject(1, job);
                statement.setObject(2, user);
                statement.setObject(3, note);
                statement.executeUpdate();
                connection.releaseSavepoint(savepoint);
            } catch (java.sql.SQLException | RuntimeException failure) {
                connection.rollback(savepoint);
                throw failure instanceof RuntimeException runtime ? runtime : new IllegalStateException("Reminder sense enqueue failed", failure);
            }
        } catch (java.sql.SQLException failure) {
            throw new IllegalStateException("Reminder sense enqueue savepoint failed", failure);
        } finally {
            org.springframework.jdbc.datasource.DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    /**
     * 살아 있다는 표시가 끊긴 실행 중 행을 되살린다. 이미 {@link #REQUEUE_LIMIT}번 되돌린 행은 failed·LEASE_EXPIRED로 닫고, 나머지는 대기로 되돌리며
     * requeues를 올린다. 다른 트랜잭션이 잠근 행(완료가 다시 대기로 돌리는 중, 노트 삭제 중)은 건너뛴다. 바꾼 행 수.
     */
    public int recover() {
        int failed = write("""
                with picked as (select user_id,note_id from reminder_sense_run
                 where status='running' and lease_until<clock_timestamp() and requeues>=:limit for update skip locked)
                update reminder_sense_run r set status='failed',reason='LEASE_EXPIRED',finished_at=greatest(clock_timestamp(),r.started_at),lease_token=null,lease_until=null
                from picked p where r.user_id=p.user_id and r.note_id=p.note_id
                """, Map.of("limit", REQUEUE_LIMIT));
        int requeued = write("""
                with picked as (select user_id,note_id from reminder_sense_run
                 where status='running' and lease_until<clock_timestamp() for update skip locked)
                update reminder_sense_run r set status='queued',requeues=r.requeues+1,run_id=null,lease_token=null,lease_until=null
                from picked p where r.user_id=p.user_id and r.note_id=p.note_id
                """, Map.of());
        return failed + requeued;
    }

    /**
     * 가장 오래된 대기 행 하나를 실행 중으로 바꾼다(FOR UPDATE SKIP LOCKED). run은 이번 실행의 추적 id(AI 요청의 context.runId)다.
     * 선점할 행이 없으면 null이고, 있으면 {userId, noteId, jobId}다.
     */
    public JsonNode claim(UUID token, UUID run) {
        return one("""
                with candidate as (select user_id,note_id from reminder_sense_run where status='queued' order by queued_at,note_id for update skip locked limit 1),
                claimed as (update reminder_sense_run r set status='running',run_id=:run,lease_token=:token,lease_until=clock_timestamp()+make_interval(secs=>:lease),
                  started_at=clock_timestamp(),finished_at=null,pairs=0,decided=0,input_tokens=null,output_tokens=null
                 from candidate c where r.user_id=c.user_id and r.note_id=c.note_id returning r.user_id,r.note_id,r.job_id)
                select jsonb_build_object('userId',user_id,'noteId',note_id,'jobId',job_id)::text from claimed
                """, Map.of("token", token, "run", run, "lease", LEASE_SECONDS));
    }

    /** 살아 있다는 표시를 늘린다. 이미 끊겼거나 다시 대기로 돌았거나 노트가 지워졌으면 false다. */
    public boolean heartbeat(UUID user, UUID note, UUID token) {
        return write("""
                update reminder_sense_run set lease_until=clock_timestamp()+make_interval(secs=>:lease)
                where user_id=:user and note_id=:note and status='running' and lease_token=:token and lease_until>clock_timestamp()
                """, Map.of("user", user, "note", note, "token", token, "lease", LEASE_SECONDS)) == 1;
    }

    /** 이 실행자의 표시가 살아 있으면 그 행을 잠그고 true다(트랜잭션 끝까지 다시 대기로 돌리기·노트 삭제가 이 행을 바꾸지 못한다). */
    public boolean lockLive(UUID user, UUID note, UUID token) {
        return one("""
                select to_jsonb(note_id)::text from reminder_sense_run
                where user_id=:user and note_id=:note and status='running' and lease_token=:token and lease_until>clock_timestamp() for update
                """, Map.of("user", user, "note", note, "token", token)) != null;
    }

    /**
     * 끝난 모양을 적는다(completed·partial·skipped·failed). 이 실행자의 표시가 살아 있을 때만 바꾸고, 바꿨으면 true다. 토큰 합은 모르면 null이다.
     */
    public boolean close(UUID user, UUID note, UUID token, String status, String reason, int pairs, int decided, Long inputTokens, Long outputTokens) {
        Map<String, Object> p = new HashMap<>();
        p.put("user", user);
        p.put("note", note);
        p.put("token", token);
        p.put("status", status);
        p.put("reason", reason);
        p.put("pairs", pairs);
        p.put("decided", decided);
        p.put("input", inputTokens);
        p.put("output", outputTokens);
        return write("""
                update reminder_sense_run set status=:status,reason=cast(:reason as text),pairs=:pairs,decided=:decided,
                 input_tokens=cast(:input as bigint),output_tokens=cast(:output as bigint),finished_at=greatest(clock_timestamp(),started_at),lease_token=null,lease_until=null
                where user_id=:user and note_id=:note and status='running' and lease_token=:token and lease_until>clock_timestamp()
                """, p) == 1;
    }

    /**
     * 판정을 저장한 트랜잭션에서 닫는다. 그 트랜잭션이 {@link #lockLive}로 이 행을 살아 있는 표시와 함께 잠갔으므로 임대 시각을 다시 보지 않고 토큰만 본다
     * (잠근 뒤 임대가 막 지나도 그사이 다른 실행자가 이 행을 바꿀 수 없다). 바꿨으면 true다.
     */
    public boolean closeLocked(UUID user, UUID note, UUID token, String status, String reason, int pairs, int decided, Long inputTokens, Long outputTokens) {
        Map<String, Object> p = new HashMap<>();
        p.put("user", user);
        p.put("note", note);
        p.put("token", token);
        p.put("status", status);
        p.put("reason", reason);
        p.put("pairs", pairs);
        p.put("decided", decided);
        p.put("input", inputTokens);
        p.put("output", outputTokens);
        return write("""
                update reminder_sense_run set status=:status,reason=cast(:reason as text),pairs=:pairs,decided=:decided,
                 input_tokens=cast(:input as bigint),output_tokens=cast(:output as bigint),finished_at=greatest(clock_timestamp(),started_at),lease_token=null,lease_until=null
                where user_id=:user and note_id=:note and status='running' and lease_token=:token
                """, p) == 1;
    }

    /** 서버가 내려갈 때 놓은 실행을 바로 대기로 되돌린다(되돌린 횟수는 올리지 않는다). 그 사이 표시를 잃었으면 바꾸지 않는다. */
    public boolean release(UUID user, UUID note, UUID token) {
        return write("""
                update reminder_sense_run set status='queued',run_id=null,lease_token=null,lease_until=null
                where user_id=:user and note_id=:note and status='running' and lease_token=:token
                """, Map.of("user", user, "note", note, "token", token)) == 1;
    }

    private int write(String sql, Map<String, ?> parameters) {
        return query(sql, parameters).executeUpdate();
    }

    private JsonNode one(String sql, Map<String, ?> parameters) {
        List<?> rows = query(sql, parameters).getResultList();
        return rows.isEmpty() ? null : mapper.readTree(rows.getFirst().toString());
    }

    private Query query(String sql, Map<String, ?> parameters) {
        Query query = entityManager.createNativeQuery(sql);
        parameters.forEach(query::setParameter);
        return query;
    }
}
