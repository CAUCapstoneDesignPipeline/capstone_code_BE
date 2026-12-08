-- 일괄 분석 작업을 계정마다 돌려 선점하기 위한 색인(#216, docs #63). 선점할 때마다 대기 중인 batch가 있는 계정의 마지막 batch 시작 시각을 본다.
-- 색인 하나를 더하기만 한다. 기존 행과 제약은 바꾸지 않는다.
-- 잠금을 기다리며 다른 요청을 막지 않도록 기다리는 시간에 상한을 둔다. SET LOCAL은 이 마이그레이션의 트랜잭션에서만 적용된다.
SET LOCAL lock_timeout = '5s';

CREATE INDEX analysis_job_batch_started ON analysis_job (user_id, started_at DESC)
    WHERE queue_class = 'batch' AND started_at IS NOT NULL;
