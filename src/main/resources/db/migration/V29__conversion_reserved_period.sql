-- 필기 변환(#238, docs #73): 쪽을 잡아 둔 작업에는 그 쪽을 세는 달이 있어야 한다.
-- 정산(작업을 끝내는 문장)은 usage_period로 사용량 줄을 찾는다. 달이 비어 있으면 잡아 둔 쪽을 영영 돌려주지 못하므로 DB가 막는다.
-- 지금까지 만든 필기 작업은 없고(필기 변환이 운영에서 꺼져 있다) 글자 층 작업은 reserved_pages가 0이라 기존 행은 모두 이 조건 안이다.
SET LOCAL lock_timeout = '5s';

ALTER TABLE conversion_job
    ADD CONSTRAINT conversion_job_reserved_pages_period CHECK (reserved_pages = 0 OR usage_period IS NOT NULL);
