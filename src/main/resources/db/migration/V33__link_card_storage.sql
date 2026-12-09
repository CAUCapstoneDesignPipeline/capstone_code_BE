-- 연결형 카드(docs #92)의 저장 구조. 표 하나를 더하고 analysis_result.kind의 값 목록에 link를 더한다.
-- 기존 행은 바꾸거나 지우지 않고, 기존 제약은 kind 값 목록을 넓히는 것만 바꾼다. 플래그를 꺼도 이 표의 행은 지우지 않는다.
-- 잠금을 기다리며 다른 요청을 막지 않도록 기다리는 시간에 상한을 둔다. SET LOCAL은 이 마이그레이션의 트랜잭션에서만 적용된다.
SET LOCAL lock_timeout = '5s';

-- 연결형 카드의 본체. kind = link인 analysis_result와 1:1이고 결과를 지우면 함께 지운다. 결론은 analysis_result.conclusion에 둔다.
-- a는 결과를 낸 작업의 요청 노트, b는 다른 노트다. 근거 문장 두 개는 이 행에 둔다(analysis_result_evidence와 analysis_snapshot은 쓰지 않는다).
-- 스냅숏은 작업이 분석한 노트의 입력이라, b 노트의 스냅숏을 작업에 더하면 b를 고칠 때 a 작업의 그래프가 낡은 것으로 바뀌기 때문이다.
-- 위치는 UTF-16 글자 범위(끝 제외)이고 quote는 저장할 때 그 구간의 원문 그대로다.
-- 노트를 지우면 그 쪽 노트 id만 NULL이 되고 행은 남아 근거 소실로 읽힌다.
-- reach와 warnings는 확인 모델의 판단이며 카드를 막지 않는다. reach는 값이 없을 수 있다.
-- pair_fingerprint는 AI가 두 문장 id로 계산한 쌍 지문이며 이미 답한 쌍을 다시 만들지 않는 데 쓴다.
-- 첫 웹 출처는 recommendation_external_knowledge(status = found)에 둔다.
CREATE TABLE analysis_link (
    result_id        uuid    PRIMARY KEY,
    user_id          uuid    NOT NULL,
    a_note_id        uuid,
    b_note_id        uuid,
    a_note_version   integer NOT NULL,
    b_note_version   integer NOT NULL,
    a_start_offset   integer NOT NULL,
    a_end_offset     integer NOT NULL,
    a_quote          text    NOT NULL,
    b_start_offset   integer NOT NULL,
    b_end_offset     integer NOT NULL,
    b_quote          text    NOT NULL,
    reach            text,
    warnings         jsonb   NOT NULL DEFAULT '[]'::jsonb,
    pair_fingerprint text    NOT NULL,
    CONSTRAINT analysis_link_result_fk FOREIGN KEY (user_id, result_id)
        REFERENCES analysis_result (user_id, id) ON DELETE CASCADE,
    CONSTRAINT analysis_link_a_note_fk FOREIGN KEY (user_id, a_note_id)
        REFERENCES note (user_id, id) ON DELETE SET NULL (a_note_id),
    CONSTRAINT analysis_link_b_note_fk FOREIGN KEY (user_id, b_note_id)
        REFERENCES note (user_id, id) ON DELETE SET NULL (b_note_id),
    CONSTRAINT analysis_link_two_notes CHECK (a_note_id IS NULL OR b_note_id IS NULL OR a_note_id <> b_note_id),
    CONSTRAINT analysis_link_versions CHECK (a_note_version >= 0 AND b_note_version >= 0),
    CONSTRAINT analysis_link_a_span CHECK (a_start_offset >= 0 AND a_end_offset > a_start_offset AND char_length(a_quote) >= 1),
    CONSTRAINT analysis_link_b_span CHECK (b_start_offset >= 0 AND b_end_offset > b_start_offset AND char_length(b_quote) >= 1),
    CONSTRAINT analysis_link_reach CHECK (reach IS NULL OR reach IN ('derived', 'extended', 'hop')),
    CONSTRAINT analysis_link_warnings CHECK (
        CASE WHEN jsonb_typeof(warnings) = 'array'
            THEN jsonb_array_length(warnings) <= 2
                AND warnings <@ '["conclusion_may_be_wrong", "note_may_be_wrong"]'::jsonb
                AND (jsonb_array_length(warnings) < 2 OR warnings->>0 <> warnings->>1)
            ELSE false END),
    CONSTRAINT analysis_link_pair_hex CHECK (pair_fingerprint ~ '^[0-9a-f]{64}$')
);
-- 한 노트가 근거(A·B 어느 쪽이든)인 카드 찾기와 노트 삭제 시 SET NULL에 쓴다.
CREATE INDEX analysis_link_a_note ON analysis_link (user_id, a_note_id);
CREATE INDEX analysis_link_b_note ON analysis_link (user_id, b_note_id);
-- 이미 답한 쌍 지문 찾기에 쓴다.
CREATE INDEX analysis_link_pair ON analysis_link (user_id, pair_fingerprint);

-- analysis_result.kind에 link를 더한다. V20이 이름을 붙인 CHECK를 값 목록만 넓혀 다시 만든다.
-- 값 목록을 넓히기만 해 기존 행은 모두 통과한다. 표가 작아 전체 검사가 짧으므로 NOT VALID로 나누지 않는다.
ALTER TABLE analysis_result DROP CONSTRAINT analysis_result_kind;
ALTER TABLE analysis_result ADD CONSTRAINT analysis_result_kind CHECK (kind IN ('graph', 'derivation', 'analogy', 'link'));
