-- 주제의 수강 학기(#210, docs #61). 사용자가 그 과목을 들은 학기를 적는 값이고 전에 배운 내용 알림의 시점 규칙만 쓴다.
-- term_year는 2000~2100, term은 first(1학기), summer(여름), second(2학기), winter(겨울)다. 둘 다 선택 값이다.
-- 둘은 함께 있거나 함께 없고, 최상위 주제만 값을 가진다(색 칸 V19와 같다). 하위 주제의 노트는 최상위 주제의 학기를 따른다.
-- 기존 행은 두 열 모두 NULL로 남아 바뀌지 않는다. 앞선 마이그레이션은 고치지 않는다.
-- 표를 오래 잡지 않게 한 ALTER TABLE 문으로 열과 제약을 함께 더하고(기본값이 없는 열이라 표를 다시 쓰지 않는다),
-- 잠금을 기다리며 다른 요청을 막지 않도록 기다리는 시간에 상한을 둔다. SET LOCAL은 이 마이그레이션의 트랜잭션에서만 적용된다.
SET LOCAL lock_timeout = '5s';
ALTER TABLE topic
    ADD COLUMN term_year smallint,
    ADD COLUMN term text,
    ADD CONSTRAINT topic_term_year_range CHECK (term_year IS NULL OR term_year BETWEEN 2000 AND 2100),
    ADD CONSTRAINT topic_term_values CHECK (term IS NULL OR term IN ('first', 'summer', 'second', 'winter')),
    ADD CONSTRAINT topic_term_together CHECK ((term_year IS NULL) = (term IS NULL)),
    ADD CONSTRAINT topic_term_root CHECK (term_year IS NULL OR parent_id IS NULL);
