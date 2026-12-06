-- 필기 변환과 쪽 수 한도(#238, docs #73)의 저장 구조. 설계 문서: capstone_docs/diagrams/erd.md "필기 변환과 쪽 수 한도 저장"
-- 표 둘(계정의 달마다 쪽 수, 서버 전체의 달마다 지출), conversion_job의 열, 기능 플래그 행 둘을 더하고 source_file의 CHECK 값 둘을 넓힌다.
-- 새 열은 NULL이거나 상수 기본값이라 표를 다시 쓰지 않고, 기존 행은 기본값(글자 층 작업, 센 쪽 없음)으로 지금과 같이 읽힌다.
-- 넓히는 CHECK는 기존 범위를 포함하므로 기존 행은 모두 새 범위 안이다. 플래그를 꺼도 이 열과 표의 행은 지우지 않는다.
-- conversion_job·source_file은 파일 변환이 운영에서 꺼져 있어 행이 거의 없다. 새 CHECK와 UNIQUE를 확인하는 동안의 잠금이 짧다.
-- 잠금을 기다리며 다른 요청을 막지 않도록 기다리는 시간에 상한을 둔다. SET LOCAL은 이 마이그레이션의 트랜잭션에서만 적용된다.
SET LOCAL lock_timeout = '5s';

-- analogy와 같은 세 단계(꺼짐·개발자 계정만·전체)다. 처음에는 꺼짐이다.
INSERT INTO feature_flag (key, enabled, audience) VALUES
    ('in_note_find', false, 'developers'),
    ('convert_handwriting', false, 'developers');

-- 계정의 달마다 필기 변환 쪽 수. period는 그 달의 1일(Asia/Seoul)이고 작업을 접수한 시각이 속한 달이다.
-- 줄은 그 달의 첫 필기 변환 요청이 만들고 지난달의 줄은 지우지 않는다. 탈퇴하면 함께 지운다.
CREATE TABLE conversion_page_usage (
    user_id        uuid        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    period         date        NOT NULL,
    used_pages     integer     NOT NULL DEFAULT 0,
    reserved_pages integer     NOT NULL DEFAULT 0,
    updated_at     timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT conversion_page_usage_pkey PRIMARY KEY (user_id, period),
    CONSTRAINT conversion_page_usage_used_pages CHECK (used_pages >= 0),
    CONSTRAINT conversion_page_usage_reserved_pages CHECK (reserved_pages >= 0)
);

-- 서버 전체의 달마다 필기 변환 지출. 사용자와 묶이지 않아 탈퇴해도 지우지 않는다. 한 달 예산은 DB가 아니라 BE 설정값이다.
CREATE TABLE conversion_spend (
    period          date        PRIMARY KEY,
    page_calls      bigint      NOT NULL DEFAULT 0,
    cost_microunits bigint      NOT NULL DEFAULT 0,
    updated_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT conversion_spend_page_calls CHECK (page_calls >= 0),
    CONSTRAINT conversion_spend_cost_microunits CHECK (cost_microunits >= 0)
);

-- 필기 변환 작업의 열. 기존 행은 모두 글자 층 작업(handwritten=false)이다.
-- trace_id·usage_period는 필기 변환 작업에만 값이 있다. trace_id는 AI 요청의 context.jobId이며 공개 conversionId(id)와 다르다.
-- reserved_pages가 0이 아니면 아직 정산하지 않은 작업이다. counted_pages는 정산할 때 넣는다.
-- page_engine_revisions는 쪽마다 옮긴 AI의 engineRevision이다. result는 공개 응답으로 그대로 나가므로 거기에 넣지 않는다.
ALTER TABLE conversion_job
    ADD COLUMN handwritten boolean NOT NULL DEFAULT false,
    ADD COLUMN trace_id uuid,
    ADD COLUMN started_at timestamptz,
    ADD COLUMN finished_pages integer NOT NULL DEFAULT 0,
    ADD COLUMN usage_period date,
    ADD COLUMN reserved_pages integer NOT NULL DEFAULT 0,
    ADD COLUMN counted_pages integer,
    ADD COLUMN page_calls integer NOT NULL DEFAULT 0,
    ADD COLUMN input_tokens bigint,
    ADD COLUMN output_tokens bigint,
    ADD COLUMN page_engine_revisions jsonb,
    ADD CONSTRAINT conversion_job_trace_id_unique UNIQUE (trace_id),
    ADD CONSTRAINT conversion_job_trace_id_handwritten CHECK (trace_id IS NULL OR handwritten),
    ADD CONSTRAINT conversion_job_usage_period_handwritten CHECK (usage_period IS NULL OR handwritten),
    ADD CONSTRAINT conversion_job_finished_pages CHECK (finished_pages BETWEEN 0 AND 60),
    ADD CONSTRAINT conversion_job_reserved_pages CHECK (reserved_pages BETWEEN 0 AND 60),
    ADD CONSTRAINT conversion_job_counted_pages CHECK (counted_pages IS NULL OR counted_pages BETWEEN 0 AND 60),
    ADD CONSTRAINT conversion_job_page_calls CHECK (page_calls >= 0);

-- 올리는 파일의 한도를 10MiB·20쪽에서 30MiB(31,457,280바이트)·60쪽으로 넓힌다.
-- V6가 이름 없이 만든 CHECK의 이름은 PostgreSQL이 정한 source_file_byte_size_check, source_file_page_count_check다. 같은 이름으로 다시 만든다.
ALTER TABLE source_file
    DROP CONSTRAINT source_file_byte_size_check,
    DROP CONSTRAINT source_file_page_count_check,
    ADD CONSTRAINT source_file_byte_size_check CHECK (byte_size BETWEEN 1 AND 31457280),
    ADD CONSTRAINT source_file_page_count_check CHECK (page_count BETWEEN 1 AND 60);
