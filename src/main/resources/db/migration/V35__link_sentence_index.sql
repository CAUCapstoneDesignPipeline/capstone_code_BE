-- 연결형 카드의 문장 색인(docs #92, api/rules.md "연결형 카드" 2·3단계).
-- 노트마다 extractLinkSentences가 고른 개념 문장과 그 text의 임베딩(createEmbeddings, bge-m3 1,024차원 float32 little-endian)을 둔다.
-- 색인은 노트의 지금 본문에 묶인다. 본문 해시와 두 profile이 같으면 다시 만들지 않고, 글이 같은 문장의 임베딩은 다시 쓴다.
-- 두 표 모두 노트를 지우면 함께 지워진다(사용자 범위는 note의 (user_id, id) FK로 지킨다). 새 표를 더하기만 하고 기존 행은 바꾸지 않는다.
SET LOCAL lock_timeout = '5s';

CREATE TABLE note_link_sentence_index (
    note_id            uuid        PRIMARY KEY,
    user_id            uuid        NOT NULL,
    note_version       integer     NOT NULL,
    body_sha256        text        NOT NULL,
    sentence_profile   text        NOT NULL,
    embedding_profile  text        NOT NULL,
    status             text        NOT NULL DEFAULT 'pending',
    attempts           integer     NOT NULL DEFAULT 0,
    indexed_at         timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT note_link_sentence_index_note_fk FOREIGN KEY (user_id, note_id) REFERENCES note (user_id, id) ON DELETE CASCADE,
    CONSTRAINT note_link_sentence_index_version CHECK (note_version >= 0),
    CONSTRAINT note_link_sentence_index_body_hex CHECK (body_sha256 ~ '^[0-9a-f]{64}$'),
    CONSTRAINT note_link_sentence_index_profiles CHECK (char_length(sentence_profile) BETWEEN 1 AND 100
        AND char_length(embedding_profile) BETWEEN 1 AND 100),
    CONSTRAINT note_link_sentence_index_status CHECK (status IN ('pending', 'ready', 'failed')),
    CONSTRAINT note_link_sentence_index_attempts CHECK (attempts >= 0)
);
-- 후보 찾기가 그 사용자의 다 된 색인을 고른다.
CREATE INDEX note_link_sentence_index_user ON note_link_sentence_index (user_id, status);

-- 문장 하나. id는 sentenceId이고 같은 노트·같은 키워드·같은 text면 같은 값이다(BE가 만든다. 쌍 지문이 이 값으로 정해진다).
CREATE TABLE note_link_sentence (
    id            uuid    PRIMARY KEY,
    user_id       uuid    NOT NULL,
    note_id       uuid    NOT NULL,
    ordinal       integer NOT NULL,
    keyword       text    NOT NULL,
    aliases       jsonb   NOT NULL,
    text          text    NOT NULL,
    start_offset  integer NOT NULL,
    end_offset    integer NOT NULL,
    quote         text    NOT NULL,
    terms         jsonb   NOT NULL,
    text_sha256   text    NOT NULL,
    embedding     bytea,
    CONSTRAINT note_link_sentence_note_fk FOREIGN KEY (user_id, note_id) REFERENCES note (user_id, id) ON DELETE CASCADE,
    CONSTRAINT note_link_sentence_note_ordinal UNIQUE (user_id, note_id, ordinal),
    CONSTRAINT note_link_sentence_ordinal CHECK (ordinal BETWEEN 0 AND 399),
    CONSTRAINT note_link_sentence_keyword CHECK (char_length(keyword) BETWEEN 1 AND 100),
    CONSTRAINT note_link_sentence_aliases CHECK (jsonb_typeof(aliases) = 'array'),
    CONSTRAINT note_link_sentence_text CHECK (char_length(text) BETWEEN 1 AND 600),
    CONSTRAINT note_link_sentence_offsets CHECK (start_offset >= 0 AND end_offset > start_offset),
    CONSTRAINT note_link_sentence_quote CHECK (char_length(quote) BETWEEN 1 AND 2000),
    CONSTRAINT note_link_sentence_terms CHECK (jsonb_typeof(terms) = 'array'),
    CONSTRAINT note_link_sentence_text_hex CHECK (text_sha256 ~ '^[0-9a-f]{64}$'),
    CONSTRAINT note_link_sentence_embedding_size CHECK (embedding IS NULL OR octet_length(embedding) = 4096)
);
