-- 전에 배운 내용 알림(docs #59)의 저장 구조. 설계 문서: capstone_docs/diagrams/erd.md "전에 배운 내용 알림 저장"
-- 표 둘과 기능 플래그 행 하나를 더하기만 한다. 기존 표·행·제약은 바꾸거나 지우지 않는다.
-- 표시는 저장하지 않고 조회할 때마다 분석 결과와 노트 본문에서 계산한다. 플래그를 꺼도 이 표들의 행은 지우지 않는다.

-- analogy와 같은 세 단계(꺼짐·개발자 계정만·전체)다. feature_flag의 열은 더하지 않고 V20이 만든 audience를 쓴다.
INSERT INTO feature_flag (key, enabled, audience) VALUES ('reminder', false, 'developers');

-- 사용자가 그만 보기로 한 키워드. 사용자 단위이고 노트와 무관해 노트를 지워도 남는다.
-- keyword_key는 정규화한 키(NFC, 양끝 공백 제거, 연속 공백 한 칸, 소문자)이고 서버가 받은 값을 다시 정규화해 넣는다.
-- 같은 키워드를 다시 보내도 한 행이다. 길이는 API의 200자에 소문자 변환으로 늘 수 있는 여유를 둔다.
CREATE TABLE reminder_dismissal (
    user_id     uuid        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    keyword_key text        NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT reminder_dismissal_pkey PRIMARY KEY (user_id, keyword_key),
    CONSTRAINT reminder_dismissal_key_length CHECK (char_length(keyword_key) BETWEEN 1 AND 400)
);

-- 표시를 눌러 작은 창을 연 것(opened)과 "노트 열기"로 예전 노트로 간 것(navigated)의 기록. 사용 여부를 보는 용도라 읽는 응답은 없다.
-- 같은 열람을 여러 번 보내면 보낸 만큼 행이 생긴다. note_id는 표시가 있던 노트, source_note_id는 예전 노트이고 둘 다 user_id의 노트다.
-- 어느 쪽 노트가 지워져도 그 기록을 지운다. 노트 삭제를 막지 않는다.
CREATE TABLE reminder_event (
    id             uuid        PRIMARY KEY,
    user_id        uuid        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    note_id        uuid        NOT NULL,
    source_note_id uuid        NOT NULL,
    keyword_key    text        NOT NULL,
    type           text        NOT NULL,
    created_at     timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT reminder_event_note_fk FOREIGN KEY (user_id, note_id) REFERENCES note (user_id, id) ON DELETE CASCADE,
    CONSTRAINT reminder_event_source_note_fk FOREIGN KEY (user_id, source_note_id) REFERENCES note (user_id, id) ON DELETE CASCADE,
    CONSTRAINT reminder_event_key_length CHECK (char_length(keyword_key) BETWEEN 1 AND 400),
    CONSTRAINT reminder_event_type CHECK (type IN ('opened', 'navigated'))
);
-- 노트 삭제 시 CASCADE가 두 쪽 모두 이 색인을 쓴다.
CREATE INDEX reminder_event_note ON reminder_event (user_id, note_id);
CREATE INDEX reminder_event_source_note ON reminder_event (user_id, source_note_id);
