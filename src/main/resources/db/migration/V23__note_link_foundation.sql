-- 연결한 노트(#213, docs #63)의 저장 구조. 설계 문서: capstone_docs/diagrams/erd.md "연결한 노트 저장"
-- 기능 플래그 행 둘, 표 하나, note·topic·analysis_job의 열을 더하기만 한다. 기존 행·제약은 바꾸거나 지우지 않는다.
-- 새 열은 NULL이거나 상수 기본값이라 표를 다시 쓰지 않고, 기존 행은 기본값(직접 쓴 노트, 단건 분석)으로 지금과 같이 읽힌다.
-- 노트를 가리키는 FK의 삭제 규칙은 여기서 바꾸지 않는다. 플래그를 꺼도 이 열과 표의 행은 지우지 않는다.
-- 잠금을 기다리며 다른 요청을 막지 않도록 기다리는 시간에 상한을 둔다. SET LOCAL은 이 마이그레이션의 트랜잭션에서만 적용된다.
SET LOCAL lock_timeout = '5s';

-- analogy·reminder와 같은 세 단계(꺼짐·개발자 계정만·전체)다. 처음에는 꺼짐이다.
INSERT INTO feature_flag (key, enabled, audience) VALUES
    ('connections_home', false, 'developers'),
    ('folder_link', false, 'developers');

-- 연결 하나. 사용자가 고른 바깥 폴더에 대응하지만 폴더의 위치는 저장하지 않는다(서버가 모른다).
-- sync_id는 진행 중인 동기화 하나다. 다시 시작하면 바뀌고 sync_seq가 1 오른다. 끝내면 sync_id를 비우고 last_synced_at을 적는다.
CREATE TABLE note_link (
    id              uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id         uuid        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    kind            text        NOT NULL,
    name            text        NOT NULL,
    sync_id         uuid,
    sync_seq        integer     NOT NULL DEFAULT 0,
    sync_started_at timestamptz,
    last_synced_at  timestamptz,
    created_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT note_link_id_user_unique UNIQUE (id, user_id),   -- note의 복합 FK 대상
    CONSTRAINT note_link_kind CHECK (kind IN ('folder')),
    CONSTRAINT note_link_name_length CHECK (char_length(name) BETWEEN 1 AND 100),
    CONSTRAINT note_link_sync_seq CHECK (sync_seq >= 0),
    CONSTRAINT note_link_sync_together CHECK ((sync_id IS NULL) = (sync_started_at IS NULL))
);
-- 연결 목록은 만든 순서다.
CREATE INDEX note_link_user_created ON note_link (user_id, created_at, id);

-- 노트의 출처와 바깥 파일. source가 folder인 노트만 바깥 경로를 갖고, 연결을 끊은 노트는 link_id만 NULL이 된다.
-- (link_id, external_path) 유일 제약의 색인이 연결을 지울 때 SET NULL의 조회에도 쓰인다.
ALTER TABLE note
    ADD COLUMN source text NOT NULL DEFAULT 'manual',
    ADD COLUMN link_id uuid,
    ADD COLUMN external_path text,
    ADD COLUMN external_sha256 text,
    ADD COLUMN external_modified_at timestamptz,
    ADD COLUMN external_seen_seq integer,
    ADD COLUMN external_missing boolean NOT NULL DEFAULT false,
    ADD COLUMN example_set text,
    ADD CONSTRAINT note_source_values CHECK (source IN ('manual', 'folder')),
    ADD CONSTRAINT note_external_path_folder CHECK ((external_path IS NOT NULL) = (source = 'folder')),
    ADD CONSTRAINT note_link_folder CHECK (link_id IS NULL OR source = 'folder'),
    ADD CONSTRAINT note_external_path_length CHECK (external_path IS NULL OR char_length(external_path) BETWEEN 1 AND 1024),
    ADD CONSTRAINT note_external_sha256_hex CHECK (external_sha256 IS NULL OR external_sha256 ~ '^[0-9a-f]{64}$'),
    ADD CONSTRAINT note_external_seen_seq CHECK (external_seen_seq IS NULL OR external_seen_seq >= 0),
    ADD CONSTRAINT note_example_set_length CHECK (example_set IS NULL OR char_length(example_set) BETWEEN 1 AND 100),
    ADD CONSTRAINT note_link_fk FOREIGN KEY (link_id, user_id)
        REFERENCES note_link (id, user_id) ON DELETE SET NULL (link_id),
    ADD CONSTRAINT note_link_path_unique UNIQUE (link_id, external_path);

-- 예시 노트 넣기가 만든 주제의 표시. API 응답에는 없다.
ALTER TABLE topic
    ADD COLUMN example_set text,
    ADD CONSTRAINT topic_example_set_length CHECK (example_set IS NULL OR char_length(example_set) BETWEEN 1 AND 100);

-- 일괄 분석 접수가 만든 작업의 구분. 기존 행과 노트 하나를 요청한 작업은 모두 single이라 순서와 마감이 그대로다.
ALTER TABLE analysis_job
    ADD COLUMN queue_class text NOT NULL DEFAULT 'single',
    ADD CONSTRAINT analysis_job_queue_class CHECK (queue_class IN ('single', 'batch'));
