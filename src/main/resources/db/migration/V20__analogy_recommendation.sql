-- 비슷한 개념 추천(#207, docs #55)의 저장 구조. 설계 문서: capstone_docs/diagrams/erd.md "비슷한 개념 추천 저장"
-- 표와 열을 더하기만 한다. 기존 행은 바꾸거나 지우지 않고, 기존 제약은 analysis_result.kind의 값 목록을 넓히는 것만 바꾼다.
-- 플래그를 꺼도 이 표들의 행은 지우지 않는다. 확장을 쓰지 않는다(임베딩은 bytea).

-- 기능 플래그의 적용 범위. 기존 플래그는 기본값 all이라 지금처럼 모든 사용자에게 같다.
-- 범위를 쓰는 플래그는 analogy뿐이다. 끌 때는 서비스가 developers로 되돌려 저장한다.
ALTER TABLE feature_flag ADD COLUMN audience text NOT NULL DEFAULT 'all'
    CONSTRAINT feature_flag_audience CHECK (audience IN ('all', 'developers'));
INSERT INTO feature_flag (key, enabled, audience) VALUES ('analogy', false, 'developers');

-- 노트별 문단 색인 상태. 노트당 한 행이고 문단이 0개인 노트도 행이 있다.
-- note_version·body_sha256이 지금 노트와 다르면 다시 색인할 노트다. 한가할 때 채우기가 이 표를 대기열로 쓴다.
-- indexed_at은 마지막으로 색인을 시도하거나 끝낸 시각이다.
CREATE TABLE note_paragraph_index (
    note_id           uuid        PRIMARY KEY,
    user_id           uuid        NOT NULL,
    note_version      integer     NOT NULL,
    body_sha256       text        NOT NULL,
    segment_profile   text        NOT NULL,
    embedding_profile text        NOT NULL,
    status            text        NOT NULL DEFAULT 'pending',
    attempts          integer     NOT NULL DEFAULT 0,
    indexed_at        timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT note_paragraph_index_note_fk FOREIGN KEY (user_id, note_id) REFERENCES note (user_id, id) ON DELETE CASCADE,
    CONSTRAINT note_paragraph_index_version CHECK (note_version >= 0),
    CONSTRAINT note_paragraph_index_body_hex CHECK (body_sha256 ~ '^[0-9a-f]{64}$'),
    CONSTRAINT note_paragraph_index_profiles CHECK (char_length(segment_profile) BETWEEN 1 AND 100
        AND char_length(embedding_profile) BETWEEN 1 AND 100),
    CONSTRAINT note_paragraph_index_status CHECK (status IN ('pending', 'ready', 'failed')),
    CONSTRAINT note_paragraph_index_attempts CHECK (attempts >= 0)
);
CREATE INDEX note_paragraph_index_queue ON note_paragraph_index (user_id, indexed_at) WHERE status <> 'ready';

-- 문단 하나. 색인한 본문 기준이며 노트를 다시 색인하면 그 노트의 행을 모두 바꾼다.
-- 위치는 UTF-16 글자 범위(끝 제외)와 1부터 센 줄 범위(끝 포함). position_key는 제목 경로·구역 순번·조각 번호다.
-- body는 정리된 본문(공백을 뺀 80자 이상만 저장), text_sha256은 임베딩에 넣은 글의 해시다.
-- embedding은 float32 little-endian 1,024개(L2 정규화)이고 NULL이면 아직 없다.
CREATE TABLE note_paragraph (
    id            uuid    PRIMARY KEY,
    user_id       uuid    NOT NULL,
    note_id       uuid    NOT NULL,
    ordinal       integer NOT NULL,
    heading_path  jsonb   NOT NULL,
    position_key  text    NOT NULL,
    start_offset  integer NOT NULL,
    end_offset    integer NOT NULL,
    start_line    integer NOT NULL,
    end_line      integer NOT NULL,
    body          text    NOT NULL,
    text_sha256   text    NOT NULL,
    embedding     bytea,
    CONSTRAINT note_paragraph_note_fk FOREIGN KEY (user_id, note_id) REFERENCES note (user_id, id) ON DELETE CASCADE,
    -- 사용자별·노트별 문단 조회도 이 색인을 쓴다.
    CONSTRAINT note_paragraph_note_ordinal UNIQUE (user_id, note_id, ordinal),
    CONSTRAINT note_paragraph_ordinal CHECK (ordinal >= 0),
    CONSTRAINT note_paragraph_heading_path CHECK (
        CASE WHEN jsonb_typeof(heading_path) = 'array' THEN jsonb_array_length(heading_path) <= 6 ELSE false END),
    CONSTRAINT note_paragraph_position_key CHECK (char_length(position_key) BETWEEN 1 AND 2000),
    CONSTRAINT note_paragraph_offsets CHECK (start_offset >= 0 AND end_offset > start_offset),
    CONSTRAINT note_paragraph_lines CHECK (start_line >= 1 AND end_line >= start_line),
    CONSTRAINT note_paragraph_body_length CHECK (char_length(body) BETWEEN 1 AND 2000),
    CONSTRAINT note_paragraph_text_hex CHECK (text_sha256 ~ '^[0-9a-f]{64}$'),
    CONSTRAINT note_paragraph_embedding_size CHECK (embedding IS NULL OR octet_length(embedding) = 4096)
);

-- 내용이 같으면 AI를 다시 부르지 않기 위한 단계 결과. 작업과 무관하게 남고, 걸린 노트를 지우면 함께 지운다.
-- hypothesis(가상 대응 글과 그 임베딩 vectors), ranking(고른 순서), mapping(대응 작성과 검사의 카드 또는 탈락).
-- other_note_id는 mapping의 상대 노트다. used_at으로 오래 쓰지 않은 행을 정리한다.
CREATE TABLE analogy_memo (
    user_id       uuid        NOT NULL,
    note_id       uuid        NOT NULL,
    other_note_id uuid,
    stage         text        NOT NULL,
    input_sha256  text        NOT NULL,
    value         jsonb       NOT NULL,
    vectors       bytea,
    used_at       timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT analogy_memo_pkey PRIMARY KEY (user_id, stage, input_sha256),
    CONSTRAINT analogy_memo_note_fk FOREIGN KEY (user_id, note_id) REFERENCES note (user_id, id) ON DELETE CASCADE,
    CONSTRAINT analogy_memo_other_note_fk FOREIGN KEY (user_id, other_note_id) REFERENCES note (user_id, id) ON DELETE CASCADE,
    CONSTRAINT analogy_memo_stage CHECK (stage IN ('hypothesis', 'ranking', 'mapping')),
    CONSTRAINT analogy_memo_input_hex CHECK (input_sha256 ~ '^[0-9a-f]{64}$'),
    CONSTRAINT analogy_memo_other_note CHECK ((stage = 'mapping') = (other_note_id IS NOT NULL)),
    CONSTRAINT analogy_memo_vectors CHECK (vectors IS NULL
        OR (stage = 'hypothesis' AND octet_length(vectors) > 0 AND octet_length(vectors) % 4096 = 0))
);
CREATE INDEX analogy_memo_note ON analogy_memo (user_id, note_id);
CREATE INDEX analogy_memo_other_note ON analogy_memo (user_id, other_note_id) WHERE other_note_id IS NOT NULL;
CREATE INDEX analogy_memo_used ON analogy_memo (used_at);

-- 비슷한 개념 카드의 본체. kind = analogy인 analysis_result와 1:1이고 결과를 지우면 함께 지운다.
-- 공통 발상은 analysis_result.conclusion에 둔다. A는 결과를 낸 작업의 요청 노트, B는 다른 주제의 노트다.
-- 노트를 지우면 그 쪽 노트 id만 NULL이 되고 행은 남아 근거 소실로 읽힌다.
CREATE TABLE analysis_analogy (
    result_id      uuid    PRIMARY KEY,
    user_id        uuid    NOT NULL,
    job_id         uuid    NOT NULL,
    a_note_id      uuid,
    b_note_id      uuid,
    a_note_version integer NOT NULL,
    b_note_version integer NOT NULL,
    a_heading_path jsonb   NOT NULL,
    b_heading_path jsonb   NOT NULL,
    a_position_key text    NOT NULL,
    b_position_key text    NOT NULL,
    a_text_sha256  text    NOT NULL,
    b_text_sha256  text    NOT NULL,
    difference     text    NOT NULL,
    similarity     real    NOT NULL,
    CONSTRAINT analysis_analogy_result_fk FOREIGN KEY (user_id, job_id, result_id)
        REFERENCES analysis_result (user_id, job_id, id) ON DELETE CASCADE,
    CONSTRAINT analysis_analogy_a_note_fk FOREIGN KEY (user_id, a_note_id)
        REFERENCES note (user_id, id) ON DELETE SET NULL (a_note_id),
    CONSTRAINT analysis_analogy_b_note_fk FOREIGN KEY (user_id, b_note_id)
        REFERENCES note (user_id, id) ON DELETE SET NULL (b_note_id),
    CONSTRAINT analysis_analogy_two_notes CHECK (a_note_id IS NULL OR b_note_id IS NULL OR a_note_id <> b_note_id),
    CONSTRAINT analysis_analogy_versions CHECK (a_note_version >= 0 AND b_note_version >= 0),
    CONSTRAINT analysis_analogy_heading_paths CHECK (
        CASE WHEN jsonb_typeof(a_heading_path) = 'array' AND jsonb_typeof(b_heading_path) = 'array'
            THEN jsonb_array_length(a_heading_path) <= 6 AND jsonb_array_length(b_heading_path) <= 6 ELSE false END),
    CONSTRAINT analysis_analogy_position_keys CHECK (char_length(a_position_key) BETWEEN 1 AND 2000
        AND char_length(b_position_key) BETWEEN 1 AND 2000),
    CONSTRAINT analysis_analogy_text_hex CHECK (a_text_sha256 ~ '^[0-9a-f]{64}$' AND b_text_sha256 ~ '^[0-9a-f]{64}$'),
    CONSTRAINT analysis_analogy_difference_length CHECK (char_length(difference) BETWEEN 1 AND 500)
);
-- 한 노트가 근거(A·B 어느 쪽이든)인 카드 찾기와 노트 삭제 시 SET NULL에 쓴다.
CREATE INDEX analysis_analogy_a_note ON analysis_analogy (user_id, a_note_id);
CREATE INDEX analysis_analogy_b_note ON analysis_analogy (user_id, b_note_id);

-- 카드의 대응 항목(카드마다 2~3행, ordinal 0부터). 근거는 저장할 때 그 노트 본문의 구간과 글자 그대로 같다.
-- 구간은 UTF-16 글자 범위(끝 제외)다. analysis_result_evidence와 analysis_snapshot은 쓰지 않는다.
CREATE TABLE analysis_analogy_item (
    result_id      uuid     NOT NULL,
    ordinal        smallint NOT NULL,
    a_item         text     NOT NULL,
    b_item         text     NOT NULL,
    a_start_offset integer  NOT NULL,
    a_end_offset   integer  NOT NULL,
    a_quote        text     NOT NULL,
    b_start_offset integer  NOT NULL,
    b_end_offset   integer  NOT NULL,
    b_quote        text     NOT NULL,
    CONSTRAINT analysis_analogy_item_pkey PRIMARY KEY (result_id, ordinal),
    CONSTRAINT analysis_analogy_item_card_fk FOREIGN KEY (result_id) REFERENCES analysis_analogy (result_id) ON DELETE CASCADE,
    CONSTRAINT analysis_analogy_item_ordinal CHECK (ordinal BETWEEN 0 AND 2),
    CONSTRAINT analysis_analogy_item_names CHECK (char_length(a_item) BETWEEN 1 AND 80 AND char_length(b_item) BETWEEN 1 AND 80),
    CONSTRAINT analysis_analogy_item_a_span CHECK (a_start_offset >= 0 AND a_end_offset > a_start_offset AND char_length(a_quote) >= 1),
    CONSTRAINT analysis_analogy_item_b_span CHECK (b_start_offset >= 0 AND b_end_offset > b_start_offset AND char_length(b_quote) >= 1)
);

-- 분석 작업 하나에서 비슷한 개념 추천 흐름이 어떻게 끝났는지(개발자 대시보드). 흐름을 따져 본 작업에만 있다.
-- 작업 결과의 게시와 따로 커밋하고 작업을 지우면 함께 지운다. 문단·근거 내용은 넣지 않는다.
-- reason은 completed면 NULL이고 그 밖에는 이유 코드다. 토큰 합은 AI가 알려 주지 않았으면 NULL이다.
CREATE TABLE analysis_analogy_run (
    job_id        uuid        PRIMARY KEY,
    user_id       uuid        NOT NULL,
    status        text        NOT NULL,
    reason        text,
    queries       integer     NOT NULL DEFAULT 0,
    candidates    integer     NOT NULL DEFAULT 0,
    attempts      integer     NOT NULL DEFAULT 0,
    cards         integer     NOT NULL DEFAULT 0,
    input_tokens  bigint,
    output_tokens bigint,
    started_at    timestamptz NOT NULL,
    finished_at   timestamptz NOT NULL,
    CONSTRAINT analysis_analogy_run_job_fk FOREIGN KEY (user_id, job_id) REFERENCES analysis_job (user_id, id) ON DELETE CASCADE,
    CONSTRAINT analysis_analogy_run_status CHECK (status IN ('completed', 'partial', 'skipped', 'failed')),
    CONSTRAINT analysis_analogy_run_reason CHECK ((status = 'completed') = (reason IS NULL)
        AND (reason IS NULL OR reason ~ '^[A-Z][A-Z_]{0,63}$')),
    CONSTRAINT analysis_analogy_run_counts CHECK (queries >= 0 AND candidates >= 0
        AND attempts BETWEEN 0 AND 6 AND cards BETWEEN 0 AND 3),
    CONSTRAINT analysis_analogy_run_tokens CHECK ((input_tokens IS NULL OR input_tokens >= 0)
        AND (output_tokens IS NULL OR output_tokens >= 0)),
    CONSTRAINT analysis_analogy_run_time CHECK (finished_at >= started_at)
);

-- analysis_result.kind에 analogy를 더한다. V3이 열에 붙인 CHECK는 PostgreSQL이 이름을 지었으므로
-- 이름 대신 kind 열 하나만 검사하는 CHECK를 찾아 지우고 이름을 붙여 다시 만든다.
-- 값 목록을 넓히기만 해 기존 행은 모두 통과한다. 표가 작아 전체 검사가 짧으므로 NOT VALID로 나누지 않는다.
DO $$
DECLARE
    found name;
BEGIN
    FOR found IN
        SELECT c.conname FROM pg_constraint c
        JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attname = 'kind'
        WHERE c.conrelid = 'analysis_result'::regclass AND c.contype = 'c' AND c.conkey = ARRAY[a.attnum]
    LOOP
        EXECUTE format('ALTER TABLE analysis_result DROP CONSTRAINT %I', found);
    END LOOP;
END $$;
ALTER TABLE analysis_result ADD CONSTRAINT analysis_result_kind CHECK (kind IN ('graph', 'derivation', 'analogy'));
