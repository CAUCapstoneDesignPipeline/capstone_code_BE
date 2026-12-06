-- 추천 실행의 대기·실행 중 상태(#233, docs #69). 설계 문서: capstone_docs/diagrams/erd.md "analysis_analogy_run"
-- 분석 작업이 일반 결과를 게시할 때 대기(queued) 행을 만들고, 추천 전용 worker가 하나씩 집어 실행(running)한 뒤 끝난 상태로 닫는다.
-- 열과 인덱스를 더하고 status·시각·reason의 CHECK를 새 상태에 맞게 다시 만든다. 기존 행은 모두 끝난 상태라 값을 바꾸지 않는다(queued_at만 채운다).
-- 이 마이그레이션만 적용되고 예전 코드가 도는 때(끝난 행만 INSERT·UPSERT)도 그대로 동작하도록
-- 새 열은 모두 NULL이거나 기본값이 있고, 예전 코드가 쓰는 끝난 행의 제약은 그대로다.
-- 잠금을 기다리며 다른 요청을 막지 않도록 기다리는 시간에 상한을 둔다. SET LOCAL은 이 마이그레이션의 트랜잭션에서만 적용된다.
SET LOCAL lock_timeout = '5s';

-- 대기를 시작한 시각. 기존 행은 흐름을 시작한 시각으로 채운다(그때는 대기 없이 바로 돌았다).
-- 기본값은 예전 코드가 queued_at 없이 끝난 행을 넣을 때를 위한 것이다. 새 코드는 대기 행을 만들 때 값을 직접 쓴다.
ALTER TABLE analysis_analogy_run ADD COLUMN queued_at timestamptz;
UPDATE analysis_analogy_run SET queued_at = started_at;
ALTER TABLE analysis_analogy_run ALTER COLUMN queued_at SET NOT NULL;
ALTER TABLE analysis_analogy_run ALTER COLUMN queued_at SET DEFAULT now();

-- 대기 중에는 시작·종료 시각이 아직 없고, 실행 중에는 종료 시각이 없다.
ALTER TABLE analysis_analogy_run ALTER COLUMN started_at DROP NOT NULL;
ALTER TABLE analysis_analogy_run ALTER COLUMN finished_at DROP NOT NULL;

-- 실행 중인 행의 살아 있다는 표시(분석 작업의 lease_token·lease_until과 같은 방식)와 대기로 되돌린 횟수.
ALTER TABLE analysis_analogy_run ADD COLUMN lease_token uuid;
ALTER TABLE analysis_analogy_run ADD COLUMN lease_until timestamptz;
ALTER TABLE analysis_analogy_run ADD COLUMN requeues integer NOT NULL DEFAULT 0;

-- V20의 제약은 이름이 정해져 있다. 새 상태에 맞게 지우고 같은 이름으로 다시 만든다.
-- 기존 행은 모두 completed·partial·skipped·failed이고 started_at·finished_at이 있으며 finished_at >= started_at이었으므로 모두 통과한다.
-- 표가 작아 전체 검사가 짧으므로 NOT VALID로 나누지 않는다.
ALTER TABLE analysis_analogy_run DROP CONSTRAINT analysis_analogy_run_status;
ALTER TABLE analysis_analogy_run DROP CONSTRAINT analysis_analogy_run_reason;
ALTER TABLE analysis_analogy_run DROP CONSTRAINT analysis_analogy_run_time;

ALTER TABLE analysis_analogy_run ADD CONSTRAINT analysis_analogy_run_status
    CHECK (status IN ('queued', 'running', 'completed', 'partial', 'skipped', 'failed'));
-- reason은 queued·running·completed면 NULL이고 그 밖에는 이유 코드다.
ALTER TABLE analysis_analogy_run ADD CONSTRAINT analysis_analogy_run_reason
    CHECK ((status IN ('queued', 'running', 'completed')) = (reason IS NULL)
        AND (reason IS NULL OR reason ~ '^[A-Z][A-Z_]{0,63}$'));
-- queued: 종료 시각 없음(시작 시각은 NULL이거나 되돌리기 전 값). running: 시작 시각만 있음. 끝난 상태: 둘 다 있고 순서가 맞음.
ALTER TABLE analysis_analogy_run ADD CONSTRAINT analysis_analogy_run_time
    CHECK (CASE WHEN status = 'queued' THEN finished_at IS NULL
                WHEN status = 'running' THEN started_at IS NOT NULL AND finished_at IS NULL
                ELSE started_at IS NOT NULL AND finished_at IS NOT NULL AND finished_at >= started_at END);
-- 살아 있다는 표시는 둘이 함께 있거나 함께 없다. 실행 중이면 반드시 있다. 끝난 행에 남아 있어도 된다(예전 코드의 UPSERT는 지우지 않는다).
ALTER TABLE analysis_analogy_run ADD CONSTRAINT analysis_analogy_run_lease
    CHECK ((lease_token IS NULL) = (lease_until IS NULL) AND (status <> 'running' OR lease_until IS NOT NULL));
ALTER TABLE analysis_analogy_run ADD CONSTRAINT analysis_analogy_run_requeues CHECK (requeues >= 0);

-- 가장 오래된 대기 행 하나를 집는다(FOR UPDATE SKIP LOCKED). job_id는 같은 시각일 때의 순서를 고정한다.
CREATE INDEX analysis_analogy_run_queue ON analysis_analogy_run (queued_at, job_id) WHERE status = 'queued';
-- 살아 있다는 표시가 끊긴 실행 중 행 찾기.
CREATE INDEX analysis_analogy_run_lease ON analysis_analogy_run (lease_until) WHERE status = 'running';
