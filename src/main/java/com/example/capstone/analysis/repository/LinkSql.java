package com.example.capstone.analysis.repository;

/**
 * 연결형 카드(kind=link)를 읽는 SQL 조각. 근거 문장 두 개는 analysis_result_evidence가 아니라 analysis_link에 있어
 * 기존 추천의 조각(RecommendationRepository)과 따로 둔다. 카드는 주장(claim_id) 하나이고 내용은 주장의 가장 새 결과다.
 * 모든 조각은 :user를 받고, 조인은 같은 user_id로 묶는다.
 */
final class LinkSql {
    private LinkSql() { }

    /** 두 근거 문장이 지금 두 노트 본문에 글자 그대로 있다. 한쪽 노트가 지워졌으면(노트 id가 NULL) 아니다. l은 analysis_link 행이다. */
    static final String INTACT="""
        exists(select 1 from note na join note nb on nb.user_id=l.user_id and nb.id=l.b_note_id
          where na.user_id=l.user_id and na.id=l.a_note_id and strpos(na.body,l.a_quote)>0 and strpos(nb.body,l.b_quote)>0)
        """;
    /**
     * 주장마다 가장 새 결과(구성원). 근거가 살아 있는지(intact)도 그 결과 기준이다.
     * 물린 작업이나 물린 카드 실행(#269)의 결과는 고르기 전에 빼서 같은 주장의 더 오래된 살아 있는 결과가 구성원이 된다. 답한 주장은 빼지 않는다.
     */
    static final String MEMBERS="l_members as(select distinct on(r.claim_id) r.id,r.user_id,r.claim_id,r.recommendation_revision,r.conclusion,r.created_at,"
            +"l.a_note_id,l.b_note_id,l.a_note_version,l.b_note_version,l.a_start_offset,l.a_end_offset,l.a_quote,l.b_start_offset,l.b_end_offset,l.b_quote,"
            +"l.reach,l.warnings,l.pair_fingerprint,"+INTACT+" intact"
            +" from analysis_result r join analysis_link l on l.result_id=r.id and l.user_id=r.user_id"
            +" where r.user_id=:user and r.kind='link' and r.derivation_status='conclusion' and r.soundness='sound' and r.review_status<>'rejected'"
            +" and (("+LiveJob.resultJobLive("r")+" and "+LiveJob.linkRunLive("r")+") or exists(select 1 from analysis_result x join recommendation_feedback f on f.result_id=x.id and f.user_id=x.user_id"
            +" where x.user_id=r.user_id and x.claim_id=r.claim_id and x.kind='link'))"
            +" order by r.claim_id,r.created_at desc,r.id desc)";
    /**
     * 주장마다 상태를 정한 답. 기존 추천과 같은 규칙이다: 최종 답(이해함·알고 있던 내용)이 있으면 그 가운데 처음 것, 없으면 가장 최근 답.
     * 같은 주장의 어느 결과에 남긴 답이든 주장의 답이다.
     */
    static final String ANSWERED="""
        l_answered as(select distinct on(m.claim_id) m.claim_id,f.action,f.created_at answered_at
          from l_members m join analysis_result x on x.user_id=m.user_id and x.claim_id=m.claim_id and x.kind='link'
           join recommendation_feedback f on f.result_id=x.id and f.user_id=x.user_id
         order by m.claim_id,(f.action in ('understood','known')) desc,
          case when f.action in ('understood','known') then f.created_at end,case when f.action in ('understood','known') then f.id end,
          f.created_at desc,f.id desc)
        """;
    /** l_members r에 두 노트를 붙인다. 지워진 노트는 조인되지 않아 na·nb가 NULL이다. */
    static final String NOTE_JOINS="""
         left join note na on na.user_id=r.user_id and na.id=r.a_note_id
         left join note nb on nb.user_id=r.user_id and nb.id=r.b_note_id
        """;
    /** jsonb_build_object의 뒷부분: 근거 a·b, 노트의 지금 주제, 첫 웹 출처, 확인 결과. 앞에서 id·status 등을 채운다. */
    static final String CARD="""
        'a',case when na.id is not null then jsonb_build_object('noteId',r.a_note_id,'noteTitle',na.title,'noteVersion',r.a_note_version,
              'startOffset',r.a_start_offset,'endOffset',r.a_end_offset,'quote',r.a_quote) end,
        'aTopicId',na.topic_id,
        'b',case when nb.id is not null then jsonb_build_object('noteId',r.b_note_id,'noteTitle',nb.title,'noteVersion',r.b_note_version,
              'startOffset',r.b_start_offset,'endOffset',r.b_end_offset,'quote',r.b_quote) end,
        'bTopicId',nb.topic_id,
        'externalKnowledge',(select jsonb_build_object('summary',k.summary,'sourceUrl',k.source_url) from recommendation_external_knowledge k
          where k.user_id=r.user_id and k.result_id=r.id and k.status='found'),
        'link',jsonb_build_object('reach',r.reach,'warnings',r.warnings)
        """;
    /** 답할 수 있는 카드: 최종 답이 없고(답하지 않았거나 이해가 안 됨만 남김) 근거가 살아 있다. a는 l_answered다. */
    static final String OPEN="(a.action is null or a.action='confused') and r.intact";
}
