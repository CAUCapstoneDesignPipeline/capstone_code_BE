-- 알림의 다른 뜻 판정(#243, docs #77)의 저장 구조. 설계 문서: capstone_docs/diagrams/erd.md "다른 뜻 판정 저장"
-- 표 둘만 더한다. 기존 표·행·제약과 feature_flag는 바꾸거나 지우지 않는다.
-- 판정 사용 설정(reminder/criteria.json의 sense.decision.enabled)이 꺼져 있으면 이 표들에 행이 생기지 않는다.
-- 노트를 지우면 그 노트의 행은 FK로 함께 지우고, 설정이나 reminder 플래그를 꺼도 행은 지우지 않는다.
-- 계정의 분석 결과 초기화(개발자 API)도 이 표들을 지우지 않는다. 그래서 run.job_id는 FK가 아니다.
-- 새 표만 만들지만 app_user와 note를 가리키는 FK를 걸 때 그 표들에 잠깐 잠금이 걸리므로, 기다리는 시간에 상한을 둔다.
-- SET LOCAL은 이 마이그레이션의 트랜잭션에서만 적용된다.
SET LOCAL lock_timeout = '5s';

-- 후보 쌍(지금 노트, 키워드, 예전 노트)마다 AI가 낸 두 확률. 문장·주제 이름·제목·통과 여부는 저장하지 않는다(문턱은 기준 설정에 있다).
-- 문장이 바뀌어 다시 물은 결과는 같은 행을 덮어쓰므로(UPSERT) 낡은 행이 쌓이지 않는다.
-- keyword_key는 reminder_dismissal.keyword_key와 같은 규칙으로 정규화한 키다.
-- sentence_sha256은 맞춘 지금 문장, LF, 맞춘 예전 문장을 이은 글의 SHA-256(소문자 16진수 64자)이고, 조회가 지금 계산한 값과 견줘 쓸 수 있는 판정인지 가린다.
-- 두 확률은 둘 다 있을 때만 저장한다. model은 기록일 뿐 조회가 가리는 데 쓰지 않는다.
CREATE TABLE reminder_sense_decision (
    user_id         uuid             NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    note_id         uuid             NOT NULL,
    keyword_key     text             NOT NULL,
    source_note_id  uuid             NOT NULL,
    sentence_sha256 text             NOT NULL,
    prompt_version  text             NOT NULL,
    model           text             NOT NULL,
    sense           double precision NOT NULL,
    explains        double precision NOT NULL,
    decided_at      timestamptz      NOT NULL DEFAULT now(),
    CONSTRAINT reminder_sense_decision_pkey PRIMARY KEY (user_id, note_id, keyword_key, source_note_id),
    CONSTRAINT reminder_sense_decision_note_fk FOREIGN KEY (user_id, note_id) REFERENCES note (user_id, id) ON DELETE CASCADE,
    CONSTRAINT reminder_sense_decision_source_note_fk FOREIGN KEY (user_id, source_note_id) REFERENCES note (user_id, id) ON DELETE CASCADE,
    CONSTRAINT reminder_sense_decision_key_length CHECK (char_length(keyword_key) BETWEEN 1 AND 400),
    CONSTRAINT reminder_sense_decision_sha_hex CHECK (sentence_sha256 ~ '^[0-9a-f]{64}$'),
    CONSTRAINT reminder_sense_decision_prompt_length CHECK (char_length(prompt_version) BETWEEN 1 AND 80),
    CONSTRAINT reminder_sense_decision_model_length CHECK (char_length(model) BETWEEN 1 AND 120),
    CONSTRAINT reminder_sense_decision_probabilities CHECK (sense >= 0 AND sense <= 1 AND explains >= 0 AND explains <= 1)
);
-- 조회는 (user_id, note_id)로 그 노트의 행을 한 번에 읽는다. 기본 키의 앞 두 열이 그 색인이다.
-- 예전 노트를 지울 때 CASCADE가 쓰는 색인.
CREATE INDEX reminder_sense_decision_source_note ON reminder_sense_decision (user_id, source_note_id);

-- 노트당 한 행인 판정 실행의 대기·실행 중·끝난 상태. 분석 작업이 일반 결과를 게시할 때 대기(queued)로 만들고,
-- 판정 전용 worker가 하나씩 집어 실행(running)한 뒤 끝난 상태로 닫는다(analysis_analogy_run의 모양을 따랐지만 그 표를 고치지 않는다).
-- job_id는 대기로 만든 분석 작업을 추적하는 값이고 FK가 아니다. 분석 초기화가 analysis_job 행을 지워도 이 표가 걸리지 않게 한다.
-- run_id는 worker가 꺼낼 때마다 새로 발급하는 추적 id이고(AI 요청의 context.runId), 다시 대기로 돌리면 비운다.
-- reason은 queued·running·completed면 NULL이고 그 밖에는 이유 코드다. 토큰 합은 AI가 알려 주지 않았으면 NULL이다. 문장과 키워드는 넣지 않는다.
CREATE TABLE reminder_sense_run (
    user_id       uuid        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    note_id       uuid        NOT NULL,
    job_id        uuid        NOT NULL,
    run_id        uuid,
    status        text        NOT NULL,
    reason        text,
    pairs         integer     NOT NULL DEFAULT 0,
    decided       integer     NOT NULL DEFAULT 0,
    input_tokens  bigint,
    output_tokens bigint,
    requeues      integer     NOT NULL DEFAULT 0,
    lease_token   uuid,
    lease_until   timestamptz,
    queued_at     timestamptz NOT NULL DEFAULT now(),
    started_at    timestamptz,
    finished_at   timestamptz,
    CONSTRAINT reminder_sense_run_pkey PRIMARY KEY (user_id, note_id),
    CONSTRAINT reminder_sense_run_note_fk FOREIGN KEY (user_id, note_id) REFERENCES note (user_id, id) ON DELETE CASCADE,
    CONSTRAINT reminder_sense_run_status CHECK (status IN ('queued', 'running', 'completed', 'partial', 'skipped', 'failed')),
    CONSTRAINT reminder_sense_run_reason CHECK ((status IN ('queued', 'running', 'completed')) = (reason IS NULL)
        AND (reason IS NULL OR reason ~ '^[A-Z][A-Z_]{0,63}$')),
    CONSTRAINT reminder_sense_run_counts CHECK (pairs >= 0 AND decided >= 0 AND decided <= pairs AND requeues >= 0),
    CONSTRAINT reminder_sense_run_tokens CHECK ((input_tokens IS NULL OR input_tokens >= 0)
        AND (output_tokens IS NULL OR output_tokens >= 0)),
    -- queued: 종료 시각 없음(시작 시각은 NULL이거나 되돌리기 전 값). running: 시작 시각만 있음. 끝난 상태: 둘 다 있고 순서가 맞음.
    CONSTRAINT reminder_sense_run_time CHECK (CASE WHEN status = 'queued' THEN finished_at IS NULL
                                                   WHEN status = 'running' THEN started_at IS NOT NULL AND finished_at IS NULL
                                                   ELSE started_at IS NOT NULL AND finished_at IS NOT NULL AND finished_at >= started_at END),
    -- 살아 있다는 표시는 둘이 함께 있거나 함께 없다. 실행 중이면 반드시 있다.
    CONSTRAINT reminder_sense_run_lease CHECK ((lease_token IS NULL) = (lease_until IS NULL) AND (status <> 'running' OR lease_until IS NOT NULL))
);
-- 가장 오래된 대기 행 하나를 집는다(FOR UPDATE SKIP LOCKED). note_id는 같은 시각일 때의 순서를 고정한다.
CREATE INDEX reminder_sense_run_queue ON reminder_sense_run (queued_at, note_id) WHERE status = 'queued';
-- 살아 있다는 표시가 끊긴 실행 중 행 찾기.
CREATE INDEX reminder_sense_run_lease ON reminder_sense_run (lease_until) WHERE status = 'running';
