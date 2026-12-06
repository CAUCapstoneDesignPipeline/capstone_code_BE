-- 근거로 쓰인 노트의 삭제(#217, docs #63). 설계 문서: capstone_docs/diagrams/erd.md "삭제 규칙은 이렇게 바뀐다"
-- 노트를 지워도 analysis_job 행이 남아야 그 작업이 낸 새 결론 추천의 결과·답·검토 이력(추가 전용)이 남고, 답한 추천을 근거 소실로 셀 수 있다.
-- 그래서 analysis_job이 note를 가리키는 FK 둘(V1의 note_id 참조, V3의 analysis_job_note_owner)을 지운다. 둘 다 ON DELETE CASCADE였다.
-- note_id는 비우지 않고 원래 노트 id를 남긴다(analysis_snapshot.original_note_id와 같다). 추천 조회가 요청 노트로 근거 a·b를 정하므로
-- 값이 바뀌면 남은 추천의 모양이 달라진다. 노트가 없는 작업은 note와 묶어 읽는 조회(개발자 API, 추천 작업 조회)에서 빠진다.
-- FK가 하던 "만들 때 노트가 있어야 한다"는 트리거가 FK와 같은 잠금(FOR KEY SHARE)으로 계속 확인한다. 기존 행은 바꾸지 않는다.
-- 잠금을 기다리며 다른 요청을 막지 않도록 기다리는 시간에 상한을 둔다. SET LOCAL은 이 마이그레이션의 트랜잭션에서만 적용된다.
SET LOCAL lock_timeout = '5s';

-- V1의 FK는 PostgreSQL이 이름을 지었으므로 이름 대신 analysis_job에서 note를 가리키는 FK를 찾아 지운다(V20의 CHECK 교체와 같은 방식).
DO $$
DECLARE
    found name;
BEGIN
    FOR found IN
        SELECT c.conname FROM pg_constraint c
        WHERE c.conrelid = 'analysis_job'::regclass AND c.contype = 'f' AND c.confrelid = 'note'::regclass
    LOOP
        EXECUTE format('ALTER TABLE analysis_job DROP CONSTRAINT %I', found);
    END LOOP;
END $$;

-- 새 작업과 note_id·user_id를 바꾸는 작업은 같은 사용자의 노트를 가리켜야 한다. user_id가 없는 예전 작업(V3 이전)은 노트만 본다.
CREATE FUNCTION require_analysis_job_note() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM note n WHERE n.id = NEW.note_id AND (NEW.user_id IS NULL OR n.user_id = NEW.user_id) FOR KEY SHARE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'analysis_job note % does not exist', NEW.note_id USING ERRCODE = 'foreign_key_violation';
    END IF;
    RETURN NEW;
END; $$;
CREATE TRIGGER analysis_job_note_exists BEFORE INSERT OR UPDATE OF note_id, user_id ON analysis_job
    FOR EACH ROW EXECUTE FUNCTION require_analysis_job_note();
