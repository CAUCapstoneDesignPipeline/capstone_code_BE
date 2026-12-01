-- 기능 플래그(전체 그래프 v2). 모든 사용자에게 한꺼번에 적용하고, 요청마다 이 표를 읽는다.
-- updated_by는 마지막으로 바꾼 개발자 계정이다. 계정이 지워지면 NULL로 남긴다.
create table feature_flag (
 key text primary key check (key ~ '^[a-z][a-z0-9_]{0,63}$'),
 enabled boolean not null default false,
 updated_by uuid references app_user(id) on delete set null,
 updated_at timestamptz not null default now()
);
insert into feature_flag(key, enabled) values ('graph_v2', false);
