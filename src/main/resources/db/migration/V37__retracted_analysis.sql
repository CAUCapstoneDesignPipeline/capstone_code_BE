-- 노트를 지워도 다른 노트의 분석은 남긴다(#269). 지운 노트가 요청한 작업만 "물린 작업"으로 표시하고, 그 작업이 낸 추천 가운데 답하지 않은 것은 조회에서 뺀다.
-- 같은 작업에 함께 든 다른 노트의 그래프 항목은 계속 쓴다(노트마다 따로 추출하므로 지운 노트에 기대지 않는다). 열과 색인을 더하기만 한다.
SET LOCAL lock_timeout = '5s';

-- 물린 때. NULL이면 살아 있는 작업이다. status·lifecycle_state는 실행 기록이라 그대로 둔다.
ALTER TABLE analysis_job ADD COLUMN retracted_at timestamptz;

CREATE INDEX analysis_job_retracted ON analysis_job (user_id) WHERE retracted_at IS NOT NULL;

-- 소급: 요청 노트가 이미 지워진 성공 작업(V24부터 노트를 지워도 작업 행은 남고 note_id는 원래 노트 id다).
UPDATE analysis_job j SET retracted_at = statement_timestamp()
 WHERE j.status = 'succeeded' AND j.retracted_at IS NULL AND j.user_id IS NOT NULL
   AND NOT EXISTS (SELECT 1 FROM note n WHERE n.id = j.note_id AND n.user_id = j.user_id);
