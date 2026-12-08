-- 추천 실행의 시간 초과 재시도(#255, docs #85). 설계 문서: capstone_docs/diagrams/erd.md "analysis_analogy_run"
-- 시간 초과로 카드 없이 끝난 실행을 한 번 대기로 되돌린 횟수를 세는 열을 더하고, 이미 닫힌 실행 가운데 좁은 범위를 한 번만 대기로 되돌린다.
-- 뒤쪽 보정은 일회성이고 조건이 좁다. 2026-12-08 이후 대기에 들어갔다가 카드 없이 닫힌 실행만 건드리며, 새 환경처럼 대상이 없으면 아무 행도 바꾸지 않는다.
-- 이 마이그레이션만 적용되고 예전 코드가 도는 때도 그대로 동작하도록 새 열은 기본값이 있고, 예전 코드의 INSERT·UPSERT는 이 열을 쓰지 않는다.
-- 잠금을 기다리며 다른 요청을 막지 않도록 기다리는 시간에 상한을 둔다. SET LOCAL은 이 마이그레이션의 트랜잭션에서만 적용된다.
SET LOCAL lock_timeout = '5s';

-- 시간 초과로 카드 없이 끝나 대기로 되돌린 횟수. 기존 행은 모두 0이다.
ALTER TABLE analysis_analogy_run ADD COLUMN timeout_retries integer NOT NULL DEFAULT 0;
ALTER TABLE analysis_analogy_run ADD CONSTRAINT analysis_analogy_run_timeout_retries CHECK (timeout_retries >= 0);

-- 일회성 보정. 2026-12-08 이후 대기에 들어갔다가 카드 없이 닫힌 실행은 문단 색인이 덜 된 채 돌아 후보가 옛 노트뿐이었거나
-- 문단 임베딩에 시간을 다 써 시간 초과로 끝났다. 그 가운데 아직 낡지 않은 실행(그 노트의 가장 새 성공 작업이고 요청 노트가 분석 뒤 고쳐지지 않음)만 대기로 되돌려 다시 돌린다.
-- "가장 새 성공 작업"과 "고쳐지지 않음"은 AnalogyRunRepository의 낡은 실행 판정(NEWER·STALE)과 같은 식이다. 노트가 지워진 실행은 대상이 아니다.
-- 삭제와 갱신이 같은 집합을 보도록 대상을 CTE 하나에 담고, 단계 기록 삭제와 실행 행 갱신을 한 문장으로 쓴다.
-- 임시 표처럼 데이터베이스에 따로 권한이 필요한 객체는 쓰지 않는다. 운영 계정에는 TEMP 권한이 없다.
-- PostgreSQL에서 데이터를 바꾸는 CTE(gone)는 본문이 참조하지 않아도 끝까지 실행되고, 문장의 모든 부분이 같은 스냅숏을 본다.
-- seq는 원래의 대기 순서(옛 queued_at, job_id)의 순번이고, 되돌린 뒤에도 그 순서가 유지되도록 queued_at에 더한다.
-- 기준 시각은 문장 안에서 한 번만 잡히는 statement_timestamp()다.
-- gone: 그 작업들의 새 흐름 단계 기록을 지운다. 단계 기록은 작업과 단계 이름으로 남아, 후보나 주제 목록이 달라진 같은 단계의 요청과 부딪히고
-- 시간 초과로 끊긴 단계에는 재전송 횟수가 쌓여 있다. 내용이 같은 단계의 결과는 analogy_memo에 따로 남아 있다.
-- 갱신: 실행 행을 대기로 되돌린다. 기록의 수·토큰·되돌린 횟수는 처음으로 돌리고 timeout_retries는 0 그대로 둔다.
WITH target AS (
  SELECT r.job_id, r.user_id, row_number() OVER (ORDER BY r.queued_at, r.job_id) AS seq
  FROM analysis_analogy_run r
  JOIN analysis_job j ON j.id = r.job_id AND j.user_id = r.user_id
  WHERE r.queued_at >= timestamptz '2026-12-08 00:00:00+00'
    AND r.status IN ('completed', 'partial', 'failed')
    AND r.cards = 0
    AND r.reason IS DISTINCT FROM 'SUPERSEDED'
    AND j.lifecycle_state = 'succeeded'
    AND NOT EXISTS (SELECT 1 FROM analysis_job newer
                    WHERE newer.user_id = j.user_id AND newer.note_id = j.note_id AND newer.lifecycle_state = 'succeeded'
                      AND (newer.created_at, newer.id) > (j.created_at, j.id))
    AND EXISTS (SELECT 1 FROM note n
                JOIN analysis_snapshot s ON s.job_id = j.id AND s.user_id = j.user_id AND s.original_note_id = j.note_id
                WHERE n.id = j.note_id AND n.user_id = j.user_id AND n.body = s.body)
), gone AS (
  DELETE FROM analysis_stage s
  USING target t
  WHERE s.job_id = t.job_id AND s.user_id = t.user_id AND s.stage_key LIKE 'analogy:%'
  RETURNING 1
)
UPDATE analysis_analogy_run r
SET status = 'queued', reason = NULL, started_at = NULL, finished_at = NULL, lease_token = NULL, lease_until = NULL,
    queries = 0, candidates = 0, attempts = 0, cards = 0, input_tokens = NULL, output_tokens = NULL, requeues = 0,
    queued_at = statement_timestamp() + t.seq * interval '1 microsecond'
FROM target t
WHERE r.job_id = t.job_id AND r.user_id = t.user_id;
