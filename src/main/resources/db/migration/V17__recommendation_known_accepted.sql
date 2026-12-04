-- "알고 있던 내용"은 거절이 아니라 이미 알던 지식으로 받아들인 답이다(BE #194).
-- 지금까지는 그 결과를 거절(review_status=rejected)로 남겨 추천 자격 조건에서 빠졌고, 그래프에 그릴 수 없었다.
-- 추천 피드백이 남긴 known 거절 이벤트(멱등 키 recommendation-feedback:{추천 id}:known)의 결과만 받아들임으로 옮긴다.
-- 검토 이벤트는 기록이라 그대로 둔다. 다른 경로(개발자 검토 등)로 거절한 결과는 건드리지 않는다.
update analysis_result r set review_status='accepted'
 where r.review_status='rejected'
   and exists(select 1 from analysis_review_event e
     where e.user_id=r.user_id and e.result_id=r.id and e.action='reject' and e.reason='already_known'
       and e.idempotency_key like 'recommendation-feedback:%:known')
   and not exists(select 1 from analysis_review_event later
     where later.user_id=r.user_id and later.result_id=r.id and later.revision>(
       select max(e.revision) from analysis_review_event e where e.user_id=r.user_id and e.result_id=r.id
        and e.action='reject' and e.idempotency_key like 'recommendation-feedback:%:known'));
