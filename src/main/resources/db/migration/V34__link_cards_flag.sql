-- 연결형 카드(docs #92)의 기능 플래그. 기존 표·행·제약은 바꾸거나 지우지 않는다.
-- 잠금을 기다리며 다른 요청을 막지 않도록 기다리는 시간에 상한을 둔다. SET LOCAL은 이 마이그레이션의 트랜잭션에서만 적용된다.
SET LOCAL lock_timeout = '5s';

-- analogy와 같은 세 단계(꺼짐·개발자 계정만·전체)다. 처음에는 꺼짐이다.
INSERT INTO feature_flag (key, enabled, audience) VALUES ('link_cards', false, 'developers');
