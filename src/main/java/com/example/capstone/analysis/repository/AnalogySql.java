package com.example.capstone.analysis.repository;

/**
 * 비슷한 개념 카드(kind=analogy)를 읽는 SQL 조각. 근거는 analysis_result_evidence가 아니라 analysis_analogy_item에 있어
 * 기존 추천의 조각(RecommendationRepository)과 따로 둔다. 카드 하나는 지문 하나이고 지문 하나가 주장 하나다(claim_id).
 * 모든 조각은 :user를 받고, 조인은 같은 user_id로 묶는다.
 */
final class AnalogySql {
    private AnalogySql() { }

    /**
     * 카드의 근거가 살아 있는지: 대응 항목이 있고, 모든 항목의 양쪽 근거 문장이 지금 두 노트 본문에 글자 그대로 있다.
     * 한쪽 노트가 지워졌으면(노트 id가 NULL) 아니다. g는 analysis_analogy 행이다.
     */
    static final String INTACT="""
        (exists(select 1 from analysis_analogy_item i where i.result_id=g.result_id)
         and not exists(select 1 from analysis_analogy_item i
           left join note na on na.user_id=g.user_id and na.id=g.a_note_id
           left join note nb on nb.user_id=g.user_id and nb.id=g.b_note_id
          where i.result_id=g.result_id and (na.id is null or nb.id is null or strpos(na.body,i.a_quote)=0 or strpos(nb.body,i.b_quote)=0)))
        """;
    /**
     * 주장마다 가장 새 결과(구성원). 비슷한 개념 카드는 지문 하나가 주장 하나라 같은 문단 쌍의 결과는 작업마다 쌓이고 가장 새 것이 카드다.
     * 근거가 살아 있는지(intact)도 그 결과 기준이다.
     */
    static final String MEMBERS="a_members as(select distinct on(r.claim_id) r.id,r.user_id,r.claim_id,r.recommendation_revision,r.revision,r.conclusion,r.created_at,"
            +"g.a_note_id,g.b_note_id,g.a_note_version,g.b_note_version,g.a_heading_path,g.b_heading_path,g.a_text_sha256,g.b_text_sha256,g.difference,g.similarity,"+INTACT+" intact"
            +" from analysis_result r join analysis_analogy g on g.result_id=r.id and g.user_id=r.user_id"
            +" where r.user_id=:user and r.kind='analogy' and r.derivation_status='conclusion' and r.soundness='sound' and r.review_status<>'rejected'"
            +" order by r.claim_id,r.created_at desc,r.id desc)";
    /**
     * 주장마다 상태를 정한 답. 기존 추천과 같은 규칙이다: 최종 답(이해함·알고 있던 내용)이 있으면 그 가운데 처음 것, 없으면 가장 최근 답.
     * 같은 주장의 어느 결과에 남긴 답이든 주장의 답이다.
     */
    static final String ANSWERED="""
        a_answered as(select distinct on(m.claim_id) m.claim_id,f.action,f.created_at answered_at
          from a_members m join analysis_result x on x.user_id=m.user_id and x.claim_id=m.claim_id and x.kind='analogy'
           join recommendation_feedback f on f.result_id=x.id and f.user_id=x.user_id
         order by m.claim_id,(f.action in ('understood','known')) desc,
          case when f.action in ('understood','known') then f.created_at end,case when f.action in ('understood','known') then f.id end,
          f.created_at desc,f.id desc)
        """;
    /** a_members r에 두 노트를 붙인다. 지워진 노트는 조인되지 않아 na·nb가 NULL이다. */
    static final String NOTE_JOINS="""
         left join note na on na.user_id=r.user_id and na.id=r.a_note_id
         left join note nb on nb.user_id=r.user_id and nb.id=r.b_note_id
        """;
    /** jsonb_build_object의 뒷부분: 근거 a·b(첫 대응 항목), 노트의 지금 주제, 카드 내용. 앞에서 id·status 등을 채운다. */
    static final String CARD="""
        'a',(select jsonb_build_object('noteId',r.a_note_id,'noteTitle',na.title,'noteVersion',r.a_note_version,
              'startOffset',i.a_start_offset,'endOffset',i.a_end_offset,'quote',i.a_quote)
             from analysis_analogy_item i where i.result_id=r.id and na.id is not null order by i.ordinal limit 1),
        'aTopicId',na.topic_id,
        'b',(select jsonb_build_object('noteId',r.b_note_id,'noteTitle',nb.title,'noteVersion',r.b_note_version,
              'startOffset',i.b_start_offset,'endOffset',i.b_end_offset,'quote',i.b_quote)
             from analysis_analogy_item i where i.result_id=r.id and nb.id is not null order by i.ordinal limit 1),
        'bTopicId',nb.topic_id,
        'analogy',jsonb_build_object('idea',r.conclusion,'difference',r.difference,'headingPathA',r.a_heading_path,'headingPathB',r.b_heading_path,
          'mappings',coalesce((select jsonb_agg(jsonb_build_object('itemA',i.a_item,'itemB',i.b_item,
              'evidenceA',jsonb_build_object('noteId',r.a_note_id,'noteTitle',coalesce(na.title,''),'noteVersion',r.a_note_version,
                'startOffset',i.a_start_offset,'endOffset',i.a_end_offset,'quote',i.a_quote),
              'evidenceB',jsonb_build_object('noteId',r.b_note_id,'noteTitle',coalesce(nb.title,''),'noteVersion',r.b_note_version,
                'startOffset',i.b_start_offset,'endOffset',i.b_end_offset,'quote',i.b_quote)) order by i.ordinal)
             from analysis_analogy_item i where i.result_id=r.id),'[]'::jsonb))
        """;
    /** 답할 수 있는 카드: 최종 답이 없고(답하지 않았거나 이해가 안 됨만 남김) 근거가 살아 있다. a는 a_answered다. */
    static final String OPEN="(a.action is null or a.action='confused') and r.intact";

    /**
     * 노트 쌍 대표에서 같은 노트를 하나 이상 쓰는 비슷한 발상을 거른 뒤 상대 노트 상한을 적용한다.
     * 같은 우선순위를 쓰되, 숨긴 카드는 뒤 카드를 숨기지 않는다. 임베딩을 아직 못 받은 카드는 쌍 대표로 남는다.
     */
    static final String OPEN_GROUPS=MEMBERS+","+ANSWERED+"""
        ,a_pairs as (
          select r.*,a.action,row_number() over (
            partition by least(r.a_note_id,r.b_note_id),greatest(r.a_note_id,r.b_note_id)
            order by r.similarity desc,r.claim_id) pair_rank
          from a_members r left join a_answered a on a.claim_id=r.claim_id
          where """+OPEN+"""
        ),a_pair_winners as (
          select * from a_pairs where pair_rank=1
        ),a_ideas as (
          select p.claim_id,p.a_note_id,p.b_note_id,e.profile,e.dimensions,e.embedding,
                 row_number() over (order by p.similarity desc,p.claim_id) priority
          from a_pair_winners p join analysis_analogy_idea_embedding e on e.result_id=p.id
          where e.profile='%s' and e.dimensions=%d and e.embedding is not null
        ),a_duplicate_links as (
          select lower.priority, array_agg(higher.claim_id) higher_claims
          from a_ideas lower join a_ideas higher on higher.priority<lower.priority
           and higher.profile=lower.profile and higher.dimensions=lower.dimensions
           and (higher.a_note_id in (lower.a_note_id,lower.b_note_id)
             or higher.b_note_id in (lower.a_note_id,lower.b_note_id))
          where analogy_idea_cosine(higher.embedding,lower.embedding)>=0.788
          group by lower.priority
        ),a_idea_order as (
          select i.priority,i.claim_id,d.higher_claims
          from a_ideas i left join a_duplicate_links d on d.priority=i.priority
        ),a_idea_walk(priority,kept,hidden) as (
          select 0::bigint,array[]::uuid[],null::uuid
          union all
          select i.priority,case when w.kept && i.higher_claims then w.kept else w.kept || i.claim_id end,
                 case when w.kept && i.higher_claims then i.claim_id end
          from a_idea_walk w join a_idea_order i on i.priority=w.priority+1
        ),a_open as (
          select * from (
            select p.*,row_number() over (partition by p.b_note_id order by p.similarity desc,p.claim_id) counterpart_rank
            from a_pair_winners p
            where not exists(select 1 from a_idea_walk w where w.hidden=p.claim_id)
          ) ranked where counterpart_rank<=:counterpartLimit
        )
        """.formatted(AnalogyIdeaEmbeddingRepository.PROFILE,AnalogyIdeaEmbeddingRepository.DIMENSIONS);
}
