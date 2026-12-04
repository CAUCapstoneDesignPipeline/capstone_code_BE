-- 추천의 화면·답 단위인 "주장"(BE #200). 같은 사용자, 같은 전제 근거 노트들, 같은 결론 문장(정규화)의 결과는 지문이 달라도 한 주장이다.
-- 지문(recommendation_id)은 그대로 두고 그 위에서 묶기만 한다. 답은 옮기지 않고 조회에서 주장 단위로 읽는다.
-- 키 계산은 AnalysisResultRepository.claim(Java)과 같아야 한다. 대소문자와 공백은 DB 로캘에 기대지 않게 ASCII만 다룬다.
create function recommendation_claim_sha256(result_id uuid) returns text language sql stable as $$
  select encode(sha256(convert_to(
    'recommendation-claim-v1'||chr(30)||r.user_id::text||chr(30)
    ||coalesce((select string_agg(distinct s.original_note_id::text collate "C",',' order by s.original_note_id::text collate "C")
        from analysis_result_evidence e join analysis_snapshot s on s.id=e.snapshot_id and s.user_id=e.user_id
       where e.result_id=r.id and e.user_id=r.user_id and (r.kind<>'derivation' or e.claim_ref='premise')),'')
    ||chr(30)
    ||translate(regexp_replace(regexp_replace(normalize(r.conclusion,NFC),'[ \t\n\r\f\v]+',' ','g'),'^ | $','','g'),
        'ABCDEFGHIJKLMNOPQRSTUVWXYZ','abcdefghijklmnopqrstuvwxyz'),
    'UTF8')),'hex')
  from analysis_result r where r.id=result_id
$$;
alter table analysis_result add column claim_sha256 text;
alter table analysis_result add column claim_id uuid;
update analysis_result set claim_sha256=recommendation_claim_sha256(id);
update analysis_result set claim_id=substr(claim_sha256,1,32)::uuid;
alter table analysis_result alter column claim_sha256 set not null;
alter table analysis_result alter column claim_id set not null;
alter table analysis_result add constraint analysis_result_claim_hex check(claim_sha256 ~ '^[0-9a-f]{64}$');
create index analysis_result_claim_id on analysis_result(user_id,claim_id,created_at desc,id desc);
