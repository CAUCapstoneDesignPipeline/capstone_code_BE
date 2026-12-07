-- 카드에서 다시 만들 수 있는 임베딩. 기존 추천과 답은 이 표와 독립적으로 보존한다.
CREATE TABLE analysis_analogy_idea_embedding (
    result_id   uuid NOT NULL REFERENCES analysis_analogy (result_id) ON DELETE CASCADE,
    profile     text NOT NULL CHECK (char_length(profile) BETWEEN 1 AND 100),
    dimensions  integer NOT NULL CHECK (dimensions > 0),
    embedding   real[],
    retry_at    timestamptz NOT NULL,
    PRIMARY KEY (result_id, profile, dimensions),
    CHECK (embedding IS NULL OR
        (array_ndims(embedding) = 1 AND cardinality(embedding) = dimensions AND array_position(embedding, NULL) IS NULL))
);

-- float32로 저장하되 코사인의 내적과 두 노름은 double precision으로 계산한다.
CREATE FUNCTION analogy_idea_cosine(a real[], b real[]) RETURNS double precision
    LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE
    RETURN (
        SELECT sum(x::double precision * y::double precision)
            / nullif(sqrt(sum(x::double precision * x::double precision)
                        * sum(y::double precision * y::double precision)), 0)
        FROM unnest(a, b) AS vector(x, y)
    );
