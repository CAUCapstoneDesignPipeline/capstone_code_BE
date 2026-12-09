-- 연결형 카드 실행 줄(docs #92, api/rules.md "연결형 카드" 1단계). 비슷한 개념의 analysis_analogy_run(V20·V28)과 같은 모양이고 따로 둔다.
-- 분석 작업이 일반 결과를 게시할 때 노트 소유자에게 link_cards가 켜져 있으면 대기(queued) 행을 만들고, 연결형 카드 worker가 하나씩 실행(running)한 뒤 끝난 상태로 닫는다.
-- 카드 만들기 호출은 부르기 직전에 실행 행의 attempts를 올리고 analysis_link_call에 부른 시각을 남긴다. 사용자당 하루 한도는 이 시각으로 센다
-- (하루는 한국 시간 자정에 바뀐다. 자정을 넘겨 도는 실행의 호출도 부른 날에 센다).
-- 보류(held)·이미 아는 내용(known)은 추천 결과로 저장하지 않고 수와 이유 코드별 수(held_reasons)만 남긴다. 새 표를 더하기만 한다.
SET LOCAL lock_timeout = '5s';

CREATE TABLE analysis_link_run (
    job_id        uuid        PRIMARY KEY,
    user_id       uuid        NOT NULL,
    status        text        NOT NULL,
    reason        text,
    queued_at     timestamptz NOT NULL DEFAULT now(),
    started_at    timestamptz,
    finished_at   timestamptz,
    lease_token   uuid,
    lease_until   timestamptz,
    requeues      integer     NOT NULL DEFAULT 0,
    sentences     integer     NOT NULL DEFAULT 0,
    candidates    integer     NOT NULL DEFAULT 0,
    useful        integer     NOT NULL DEFAULT 0,
    attempts      integer     NOT NULL DEFAULT 0,
    cards         integer     NOT NULL DEFAULT 0,
    held          integer     NOT NULL DEFAULT 0,
    known         integer     NOT NULL DEFAULT 0,
    held_reasons  jsonb       NOT NULL DEFAULT '{}'::jsonb,
    input_tokens  bigint,
    output_tokens bigint,
    CONSTRAINT analysis_link_run_job_fk FOREIGN KEY (user_id, job_id) REFERENCES analysis_job (user_id, id) ON DELETE CASCADE,
    CONSTRAINT analysis_link_run_status CHECK (status IN ('queued', 'running', 'completed', 'partial', 'skipped', 'failed')),
    -- reason은 queued·running·completed면 NULL이고 그 밖에는 이유 코드다.
    CONSTRAINT analysis_link_run_reason CHECK ((status IN ('queued', 'running', 'completed')) = (reason IS NULL)
        AND (reason IS NULL OR reason ~ '^[A-Z][A-Z_]{0,63}$')),
    CONSTRAINT analysis_link_run_time CHECK (CASE WHEN status = 'queued' THEN finished_at IS NULL
        WHEN status = 'running' THEN started_at IS NOT NULL AND finished_at IS NULL
        ELSE started_at IS NOT NULL AND finished_at IS NOT NULL AND finished_at >= started_at END),
    CONSTRAINT analysis_link_run_lease CHECK ((lease_token IS NULL) = (lease_until IS NULL) AND (status <> 'running' OR lease_until IS NOT NULL)),
    CONSTRAINT analysis_link_run_counts CHECK (requeues >= 0 AND sentences >= 0 AND candidates >= 0 AND useful >= 0
        AND attempts >= 0 AND cards BETWEEN 0 AND 3 AND held >= 0 AND known >= 0),
    CONSTRAINT analysis_link_run_held_reasons CHECK (jsonb_typeof(held_reasons) = 'object'),
    CONSTRAINT analysis_link_run_tokens CHECK ((input_tokens IS NULL OR input_tokens >= 0) AND (output_tokens IS NULL OR output_tokens >= 0))
);
-- 가장 오래된 대기 행 하나를 집는다(FOR UPDATE SKIP LOCKED). job_id는 같은 시각일 때의 순서를 고정한다.
CREATE INDEX analysis_link_run_queue ON analysis_link_run (queued_at, job_id) WHERE status = 'queued';
-- 살아 있다는 표시가 끊긴 실행 중 행 찾기.
CREATE INDEX analysis_link_run_lease ON analysis_link_run (lease_until) WHERE status = 'running';

-- 카드 만들기 호출 하나. 실행 행을 지우면(작업 삭제·탈퇴) 함께 지워진다.
CREATE TABLE analysis_link_call (
    id        uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id   uuid        NOT NULL,
    job_id    uuid        NOT NULL,
    called_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT analysis_link_call_run_fk FOREIGN KEY (job_id) REFERENCES analysis_link_run (job_id) ON DELETE CASCADE
);
-- 사용자당 하루 카드 만들기 호출 수.
CREATE INDEX analysis_link_call_user ON analysis_link_call (user_id, called_at);
