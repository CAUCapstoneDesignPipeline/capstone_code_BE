package com.example.capstone.user.repository;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Repository;

/**
 * 탈퇴(POST /account/delete)에서 분석 쪽을 뺀 나머지 행을 지운다. 분석 쪽은 계정의 분석 결과 초기화와 같은 순서
 * (DeveloperAnalysisResetRepository.reset)를 먼저 따른다. 모든 문장은 대상 사용자의 행만 고른다.
 * <p>
 * 사용자를 가리키는 표(V1~V27, user_id 열 또는 app_user FK)와 지우는 자리:
 * <ul>
 *   <li>분석(reset이 지움): analysis_review_event, recommendation_feedback, recommendation_external_knowledge, analysis_result_evidence,
 *       analysis_dependency, analysis_result(analysis_analogy·analysis_analogy_item·analysis_link 함께), analysis_graph_item, analysis_fact, analogy_memo,
 *       analysis_stage, analysis_snapshot, analysis_job(analysis_analogy_run 함께)</li>
 *   <li>가져오기: conversion_submission, conversion_confirmation, conversion_job, source_file(저장소의 파일은 커밋 뒤 서비스가 지운다),
 *       conversion_page_usage(V27). 서버 전체의 conversion_spend는 사용자와 묶이지 않아 남긴다</li>
 *   <li>노트에 딸린 것: note_paragraph, note_paragraph_index, reminder_event, reminder_dismissal,
 *       reminder_sense_decision, reminder_sense_run(V30)</li>
 *   <li>초기 그래프 표: candidate(candidate_step·candidate_claim·verification_result·review 함께), 이 사용자 개념의 relation(relation_evidence 함께)·
 *       concept_mention·concept_merge, evidence_span, concept</li>
 *   <li>노트·연결·주제: note, note_link, topic. 주제를 먼저 지우면 노트의 topic_id가 비며 미분류 제목이 겹칠 수 있어 노트를 먼저 지운다</li>
 *   <li>로그인과 MCP: mcp_refresh_token, mcp_oauth_grant, refresh_token, user_identity</li>
 *   <li>feature_flag.updated_by는 FK의 ON DELETE SET NULL로 비고, 마지막에 app_user를 지운다</li>
 * </ul>
 * 새 표가 사용자를 가리키게 되면 여기와 탈퇴 통합 시험의 표 목록 검사가 함께 바뀌어야 한다(시험은 정보 스키마에서 표를 찾는다).
 */
@Repository
public class AccountDeletionRepository {
    private final EntityManager entityManager;

    public AccountDeletionRepository(EntityManager entityManager) { this.entityManager = entityManager; }

    /** 지울 원본 파일의 저장소 키. 행을 지우기 전에 읽는다. */
    @SuppressWarnings("unchecked")
    public List<UUID> sourceObjectKeys(UUID user) {
        return entityManager.createNativeQuery("select f.object_key from source_file f where f.user_id = :user order by f.id")
                .setParameter("user", user).getResultList();
    }

    public void deleteRemaining(UUID user) {
        // 분석 쪽에서 user_id가 없는 예전 작업(V3 이전)은 노트로 찾는다.
        write("delete from analysis_job j where j.user_id is null and j.note_id in (select n.id from note n where n.user_id = :user)", user);
        write("delete from conversion_submission where user_id = :user", user);
        write("delete from conversion_confirmation where user_id = :user", user);
        write("delete from conversion_job where user_id = :user", user);
        write("delete from source_file where user_id = :user", user);
        write("delete from conversion_page_usage where user_id = :user", user);
        write("delete from note_paragraph where user_id = :user", user);
        write("delete from note_paragraph_index where user_id = :user", user);
        write("delete from reminder_event where user_id = :user", user);
        write("delete from reminder_dismissal where user_id = :user", user);
        write("delete from reminder_sense_decision where user_id = :user", user);
        write("delete from reminder_sense_run where user_id = :user", user);
        write("delete from candidate where user_id = :user", user);
        write("delete from relation r where r.source_concept_id in (select c.id from concept c where c.user_id = :user)"
                + " or r.target_concept_id in (select c.id from concept c where c.user_id = :user)", user);
        write("delete from concept_mention m where m.concept_id in (select c.id from concept c where c.user_id = :user)"
                + " or m.note_id in (select n.id from note n where n.user_id = :user)", user);
        write("delete from concept_merge m where m.into_concept_id in (select c.id from concept c where c.user_id = :user)", user);
        write("delete from evidence_span where user_id = :user", user);
        write("delete from concept where user_id = :user", user);
        write("delete from note where user_id = :user", user);
        write("delete from note_link where user_id = :user", user);
        write("delete from topic where user_id = :user", user);
        write("delete from mcp_refresh_token where user_id = :user", user);
        write("delete from mcp_oauth_grant where user_id = :user", user);
        write("delete from refresh_token where user_id = :user", user);
        write("delete from user_identity where user_id = :user", user);
        write("delete from app_user where id = :user", user);
    }

    private int write(String sql, UUID user) {
        var query = entityManager.createNativeQuery(sql);
        Map.of("user", user).forEach(query::setParameter);
        return query.executeUpdate();
    }
}
