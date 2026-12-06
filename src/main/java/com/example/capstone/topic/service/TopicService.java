package com.example.capstone.topic.service;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.example.capstone.global.exception.ApiException;
import com.example.capstone.global.exception.ErrorCode;
import com.example.capstone.global.validation.TextValidation;
import com.example.capstone.topic.domain.Topic;
import com.example.capstone.topic.dto.request.TermChange;
import com.example.capstone.topic.dto.response.TopicListResponse;
import com.example.capstone.topic.dto.response.TopicResponse;
import com.example.capstone.topic.repository.TopicRepository;
import com.example.capstone.note.repository.NoteRepository;
import com.example.capstone.user.repository.AppUserRepository;

/**
 * 주제(폴더). 주제는 깊이 제한 없이 하위 주제를 가질 수 있다(#141).
 * 모든 변경은 사용자 행을 잠근 뒤 수행하므로 같은 사용자의 이동·삭제·정렬이 서로 섞이지 않는다.
 */
@Service
public class TopicService {
    /** 앱 팔레트의 주제 색 칸 수 (--color-topic-1 ~ 24) */
    public static final int COLOR_SLOTS=24;
    /** 수강 학기의 연도 범위와 학기 값 (DB CHECK: V22의 topic_term_year_range, topic_term_values) */
    public static final int TERM_YEAR_MIN=2000;
    public static final int TERM_YEAR_MAX=2100;
    private static final Set<String> TERMS=Set.of("first","summer","second","winter");
    private final TopicRepository topics;
    private final NoteRepository notes;
    private final AppUserRepository users;
    private final Clock clock;
    public TopicService(TopicRepository topics,NoteRepository notes,AppUserRepository users,Clock clock) {
        this.topics=topics; this.notes=notes; this.users=users; this.clock=clock;
    }
    @Transactional(readOnly=true)
    public TopicListResponse list(UUID userId) {
        return new TopicListResponse(topics.list(userId),notes.countByUserIdAndTopicId(userId,null));
    }
    @Transactional
    public TopicResponse create(UUID userId,String rawName) { return create(userId,rawName,null); }
    @Transactional
    public TopicResponse create(UUID userId,String rawName,UUID parentId) { return create(userId,rawName,parentId,() -> TermChange.NONE); }
    /**
     * 수강 학기는 최상위 주제에만 적을 수 있다. 연도와 학기를 모두 null로 보내면 학기가 없는 주제다.
     * term은 이름을 검사한 뒤에 읽는다(학기 값을 읽다 나는 형식 오류도 이름 오류 뒤다).
     */
    @Transactional
    public TopicResponse create(UUID userId,String rawName,UUID parentId,Supplier<TermChange> term) {
        String name=TextValidation.title(rawName,"name","주제 이름",50);
        TermChange change=term.get();
        checkTerm(change);
        lock(userId);
        // 학기 오류의 순서는 형식 → 범위 → 부모 주제 소유(404) → 최상위 여부다
        if(parentId!=null) owned(userId,parentId);
        if(change.sent() && parentId!=null) throw termNotRoot();
        Topic topic=new Topic(userId,parentId,name,topics.maxOrder(userId,parentId)+1,clock.instant());
        checkName(userId,parentId,name,topic.getId());
        // 최상위 주제는 빈 칸 가운데 가장 작은 번호를 받는다 (MCP로 만든 주제도 이 경로를 탄다)
        if(parentId==null) topic.paint(freeSlots(userId,null).poll());
        if(change.sent()) topic.takeTerm(change.year(),change.term());
        save(topic);
        return response(topic,0);
    }
    /**
     * 예시 노트 넣기가 쓸 최상위 주제. 같은 이름의 최상위 주제가 있으면 그것을 그대로 쓰고(사용자의 주제라 표시하지 않는다),
     * 없으면 새로 만들어 예시 표시를 붙인다.
     */
    @Transactional
    public Topic rootForExample(UUID userId,String name,String exampleSet) {
        lock(userId);
        for(Topic root:topics.children(userId,null)) if(root.getName().equals(name)) return root;
        Topic created=owned(userId,create(userId,name).id());
        created.markExample(exampleSet);
        topics.saveAndFlush(created);
        return created;
    }
    /**
     * 폴더 동기화(#216)가 쓸 주제. 같은 부모 아래에서 이름이 같은(NFC, 앞뒤 공백 제거, 대소문자 구별) 주제를 찾고, create가 false면 없을 때 null이다.
     * create가 true면 없을 때 보통 주제로 만든다(최상위면 빈 색 칸을 받는다). 사용자가 만든 같은 이름의 주제가 있으면 그것을 쓴다.
     * name은 호출자가 주제 이름 규칙(1~50자, '/' 없음)에 맞는지 이미 확인한 값이다.
     */
    @Transactional
    public UUID childForSync(UUID userId,UUID parentId,String name,boolean create) {
        lock(userId);
        for(Topic child:topics.children(userId,parentId)) if(child.getName().equals(name)) return child.getId();
        return create?create(userId,name,parentId).id():null;
    }
    /** 계정의 주제 수(모든 깊이). 폴더 동기화가 새 주제를 만들기 전에 계정 한도를 본다. */
    @Transactional(readOnly=true)
    public long count(UUID userId) { return topics.countByUserId(userId); }
    /** 예시 노트를 지운 뒤 넣기가 만든 주제 가운데 노트와 하위 주제가 모두 없는 것만 지운다. 사용자가 다른 노트를 넣어 둔 주제는 남긴다. */
    @Transactional
    public void removeEmptyExampleTopics(UUID userId) {
        lock(userId);
        var parents=new java.util.LinkedHashSet<UUID>();
        for(Topic topic:topics.findByUserIdAndExampleSetIsNotNull(userId)) {
            UUID id=topic.getId(),parent=topic.getParentId();
            if(notes.countByUserIdAndTopicId(userId,id)>0 || !topics.children(userId,id).isEmpty()) continue;
            if(topics.remove(userId,id)!=1) throw new IllegalStateException("Example topic removal changed unexpectedly");
            parents.add(parent);
        }
        for(UUID parent:parents) renumber(userId,parent);
    }
    @Transactional
    public TopicResponse rename(UUID userId,UUID id,String rawName) { return update(userId,id,rawName,null,TermChange.NONE); }
    /**
     * 이름, 색 칸, 수강 학기를 바꾼다. null인 이름·색 칸과 보내지 않은 학기는 바꾸지 않으며 아무것도 없으면 입력 오류다.
     * 학기는 연도와 학기를 함께 보내야 하고 둘 다 null이면 비운다. 하위 주제에는 비우는 것(바꾸는 것이 없다)만 받는다.
     */
    @Transactional
    public TopicResponse update(UUID userId,UUID id,String rawName,Integer colorSlot,TermChange term) {
        if(rawName==null && colorSlot==null && !term.sent()) throw TextValidation.invalid("body","empty","바꿀 내용을 보내세요.");
        String name=rawName==null?null:TextValidation.title(rawName,"name","주제 이름",50);
        if(colorSlot!=null && (colorSlot<1 || colorSlot>COLOR_SLOTS)) {
            throw TextValidation.invalid("colorSlot","out_of_range","색은 1번부터 24번 사이에서 고르세요.");
        }
        checkTerm(term);
        lock(userId);
        Topic topic=owned(userId,id);
        if(colorSlot!=null && topic.getParentId()!=null) {
            throw TextValidation.invalid("colorSlot","not_root","색은 최상위 주제만 바꿀 수 있습니다.");
        }
        if(term.year()!=null && topic.getParentId()!=null) throw termNotRoot();
        if(name!=null) { checkName(userId,topic.getParentId(),name,id); topic.rename(name); }
        // 다른 주제가 쓰는 칸도 고를 수 있다. 그 주제의 색은 바꾸지 않는다
        if(colorSlot!=null) topic.paint(colorSlot);
        if(term.sent()) {
            if(term.year()==null) topic.clearTerm(); else topic.takeTerm(term.year(),term.term());
        }
        save(topic);
        return response(topic,notes.countByUserIdAndTopicId(userId,id));
    }
    /** 부모를 바꾼다. 새 부모의 마지막 순서로 들어가고, 원래 부모의 형제 순서는 0부터 다시 매긴다. */
    @Transactional
    public TopicResponse move(UUID userId,UUID id,UUID parentId) {
        lock(userId);
        Topic topic=owned(userId,id);
        if(parentId!=null) {
            owned(userId,parentId);
            if(isSelfOrDescendant(userId,id,parentId)) {
                throw TextValidation.invalid("parentId","cycle","자기 자신이나 하위 주제 아래로 옮길 수 없습니다.");
            }
        }
        UUID previous=topic.getParentId();
        if(!Objects.equals(previous,parentId)) {
            checkName(userId,parentId,topic.getName(),id);
            // 하위 주제는 색을 갖지 않고, 최상위로 올라오면 그때 빈 칸을 받는다.
            // 조회가 변경을 먼저 반영(flush)하므로 칸과 순서를 다 구한 뒤 한꺼번에 바꾼다 (DB CHECK: 칸은 최상위만)
            Integer slot=parentId==null?freeSlots(userId,id).poll():null;
            int order=topics.maxOrder(userId,parentId)+1;
            topic.moveTo(parentId,order);
            topic.paint(slot);
            // 수강 학기도 최상위 주제만 갖는다. 다시 최상위가 되어도 서버가 채우지 않는다
            if(parentId!=null) topic.clearTerm();
            save(topic);
            renumber(userId,previous);
        }
        return response(topic,notes.countByUserIdAndTopicId(userId,id));
    }
    @Transactional
    public TopicListResponse reorder(UUID userId,List<UUID> ids) { return reorder(userId,null,ids); }
    /** 한 부모의 바로 아래 주제 순서를 저장한다. parentId가 null이면 최상위 주제다. */
    @Transactional
    public TopicListResponse reorder(UUID userId,UUID parentId,List<UUID> ids) {
        if(ids==null || ids.contains(null) || new HashSet<>(ids).size()!=ids.size()) {
            throw TextValidation.invalid("topicIds","invalid","주제 순서가 올바르지 않습니다.");
        }
        lock(userId);
        if(parentId!=null && topics.findByIdAndUserId(parentId,userId).isEmpty()) throw orderConflict(userId);
        var current=topics.children(userId,parentId).stream().collect(Collectors.toMap(Topic::getId,Function.identity()));
        if(!current.keySet().equals(new HashSet<>(ids))) throw orderConflict(userId);
        for(int order=0;order<ids.size();order++) { current.get(ids.get(order)).reorder(order); }
        topics.flush();
        return list(userId);
    }
    /**
     * 주제만 지운다. 바로 아래 하위 주제와 노트는 지운 주제의 부모로 한 단계 올라간다.
     * 최상위 주제를 지우면 하위 주제는 최상위가 되고 노트는 미분류가 된다(기존 동작과 같음).
     * 올라갈 곳에 같은 제목의 노트나 같은 이름의 주제가 있으면 아무것도 바꾸지 않고 409를 낸다.
     */
    @Transactional
    public void delete(UUID userId,UUID id) {
        lock(userId);
        Topic topic=owned(userId,id);
        UUID target=topic.getParentId();
        List<String> conflicts=notes.titleConflicts(userId,id,target);
        if(!conflicts.isEmpty()) {
            String place=target==null?"미분류":"상위 주제";
            throw new ApiException(ErrorCode.NOTE_TITLE_TAKEN,place+"에 같은 제목의 노트가 있어 주제를 삭제할 수 없습니다.",Map.of("titles",conflicts));
        }
        List<Topic> children=topics.children(userId,id);
        var siblingNames=new HashSet<String>();
        for(Topic sibling:topics.children(userId,target)) if(!sibling.getId().equals(id)) siblingNames.add(sibling.getName());
        List<String> taken=children.stream().map(Topic::getName).filter(siblingNames::contains).sorted().toList();
        if(!taken.isEmpty()) {
            throw new ApiException(ErrorCode.TOPIC_NAME_TAKEN,"상위에 같은 이름의 주제가 있어 주제를 삭제할 수 없습니다.",Map.of("names",taken));
        }
        // 하위 주제가 지울 주제와 같은 이름이면 주제를 지우기 전까지 잠시 이름이 겹친다.
        topics.deferNameCheck();
        int next=topics.maxOrder(userId,target)+1;
        // 최상위 주제를 지우면 하위 주제가 최상위가 되어 차례로 빈 칸을 받는다 (지우는 주제의 칸도 빈 칸으로 본다)
        var free=target==null?freeSlots(userId,id):new ArrayDeque<Integer>();
        for(Topic child:children) {
            child.moveTo(target,next++);
            if(target==null) child.paint(free.poll());
        }
        topics.flush();
        long count=notes.countByUserIdAndTopicId(userId,id);
        int moved=notes.reassignTopic(userId,id,target,clock.instant());
        if(moved!=count || topics.remove(userId,id)!=1) { throw new IllegalStateException("Topic deletion changed unexpectedly"); }
        renumber(userId,target);
    }
    @Transactional(readOnly=true)
    public Topic owned(UUID userId,UUID id) {
        return topics.findByIdAndUserId(id,userId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND,"삭제된 주제입니다."));
    }
    /** 최상위부터 id까지의 주제 경로(자기 자신 포함). */
    @Transactional(readOnly=true)
    public List<Topic> path(UUID userId,UUID id) {
        Map<UUID,Topic> all=topics.findByUserId(userId).stream().collect(Collectors.toMap(Topic::getId,Function.identity()));
        var path=new ArrayList<Topic>();
        for(Topic at=all.get(id);at!=null && path.size()<=all.size();at=at.getParentId()==null?null:all.get(at.getParentId())) path.addFirst(at);
        return path;
    }
    private boolean isSelfOrDescendant(UUID userId,UUID id,UUID candidate) {
        return path(userId,candidate).stream().anyMatch(topic -> topic.getId().equals(id));
    }
    /** 최상위 주제가 쓰지 않는 색 칸을 작은 번호부터. except는 지우거나 옮기는 주제라 그 주제의 칸은 빈 칸으로 센다 */
    private ArrayDeque<Integer> freeSlots(UUID userId,UUID except) {
        var used=new HashMap<Integer,Integer>();
        for(Short slot:topics.rootColorSlots(userId)) used.merge(slot.intValue(),1,Integer::sum);
        if(except!=null) {
            // 같은 칸을 다른 최상위 주제도 쓰면 그 칸은 여전히 쓰는 중이다
            topics.findByIdAndUserId(except,userId).filter(t -> t.getParentId()==null).map(Topic::getColorSlot)
                    .ifPresent(own -> used.computeIfPresent(own,(slot,count) -> count>1?count-1:null));
        }
        var free=new ArrayDeque<Integer>();
        for(int slot=1;slot<=COLOR_SLOTS;slot++) if(!used.containsKey(slot)) free.add(slot);
        return free;
    }
    /** 수강 학기 입력 검사. 형식(invalid)을 모두 본 뒤 범위(out_of_range)를 보며, 최상위인지는 호출한 쪽이 본다. 보내지 않았으면 통과한다. */
    private static void checkTerm(TermChange change) {
        if(!change.sent()) return;
        String incomplete="수강 학기는 연도와 학기를 함께 보내세요.";
        if(!change.yearSent()) throw TextValidation.invalid("termYear","invalid",incomplete);
        if(!change.termSent()) throw TextValidation.invalid("term","invalid",incomplete);
        if(change.year()==null && change.term()==null) return;
        if(change.year()==null) throw TextValidation.invalid("termYear","invalid",incomplete);
        if(change.term()==null) throw TextValidation.invalid("term","invalid",incomplete);
        if(!TERMS.contains(change.term())) {
            throw TextValidation.invalid("term","invalid","학기는 1학기, 여름, 2학기, 겨울 가운데 고르세요.");
        }
        if(change.year()<TERM_YEAR_MIN || change.year()>TERM_YEAR_MAX) {
            throw TextValidation.invalid("termYear","out_of_range","연도는 2000년부터 2100년 사이로 입력하세요.");
        }
    }
    private static ApiException termNotRoot() { return TextValidation.invalid("termYear","not_root","수강 학기는 최상위 주제에만 적을 수 있습니다."); }
    private void renumber(UUID userId,UUID parentId) {
        int order=0;
        for(Topic topic:topics.children(userId,parentId)) topic.reorder(order++);
        topics.flush();
    }
    private ApiException orderConflict(UUID userId) {
        return new ApiException(ErrorCode.TOPIC_ORDER_CONFLICT,"다른 곳에서 주제 목록이 바뀌었습니다. 목록을 새로 불러왔으니 다시 시도하세요.",Map.of("current",list(userId)));
    }
    private void lock(UUID userId) {
        users.lockById(userId).orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED,"로그인이 필요합니다."));
    }
    private void checkName(UUID userId,UUID parentId,String name,UUID except) {
        if(topics.nameExists(userId,parentId,name,except)) { throw duplicate(); }
    }
    private void save(Topic topic) {
        try { topics.saveAndFlush(topic); }
        catch(DataIntegrityViolationException exception) {
            for(Throwable cause=exception;cause!=null;cause=cause.getCause()) {
                if(cause instanceof ConstraintViolationException constraint && "topic_user_parent_name_unique".equals(constraint.getConstraintName())) { throw duplicate(); }
            }
            throw exception;
        }
    }
    private ApiException duplicate() { return new ApiException(ErrorCode.TOPIC_NAME_TAKEN,"같은 이름의 주제가 이미 있습니다."); }
    private TopicResponse response(Topic topic,long count) {
        return new TopicResponse(topic.getId(),topic.getParentId(),topic.getName(),topic.getSortOrder(),count,topic.getColorSlot(),topic.getTermYear(),topic.getTerm(),topic.getCreatedAt());
    }
}
