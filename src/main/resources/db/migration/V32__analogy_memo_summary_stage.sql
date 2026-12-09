-- 비슷한 개념 추천의 문단 구조 요약 단계 추가(#260, docs #90).
-- analogy_memo의 단계 값에 summary를 더한다. summary 행은 문단의 구조 요약을 노트와 문단 글의 해시를 입력 키로 보관한다.
-- 다른 제약은 그대로라 summary 행은 other_note_id와 vectors가 NULL이다. 예전 코드는 summary 행을 쓰지 않으므로 이 마이그레이션 위에서도 그대로 동작한다.
SET LOCAL lock_timeout = '5s';

ALTER TABLE analogy_memo
    DROP CONSTRAINT analogy_memo_stage,
    ADD CONSTRAINT analogy_memo_stage CHECK (stage IN ('hypothesis', 'ranking', 'mapping', 'summary'));
