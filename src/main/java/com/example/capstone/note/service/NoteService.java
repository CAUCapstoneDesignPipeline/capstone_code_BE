package com.example.capstone.note.service;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.example.capstone.global.exception.ApiException;
import com.example.capstone.global.exception.ErrorCode;
import com.example.capstone.global.validation.TextValidation;
import com.example.capstone.note.domain.Note;
import com.example.capstone.note.dto.request.NoteCreateRequest;
import com.example.capstone.note.dto.request.NoteUpdateRequest;
import com.example.capstone.note.dto.response.NoteListResponse;
import com.example.capstone.note.dto.response.NoteResponse;
import com.example.capstone.note.dto.response.NoteSummaryResponse;
import com.example.capstone.note.repository.NoteRepository;
import com.example.capstone.topic.service.TopicService;
import com.example.capstone.user.repository.AppUserRepository;

@Service
public class NoteService {
    public static final String READ_ONLY_MESSAGE="연결한 폴더에서 온 노트는 여기서 고치거나 옮길 수 없습니다. 원래 쓰던 앱에서 고친 뒤 다시 연결하세요.";
    private final NoteRepository notes;
    private final AppUserRepository users;
    private final TopicService topics;
    private final Clock clock;
    private final com.example.capstone.analysis.service.AnalysisInvalidationService invalidation;
    private final com.example.capstone.analysis.service.AnalogyIndexService analogyIndex;
    public NoteService(NoteRepository notes,AppUserRepository users,TopicService topics,Clock clock,com.example.capstone.analysis.service.AnalysisInvalidationService invalidation,
            com.example.capstone.analysis.service.AnalogyIndexService analogyIndex) {
        this.notes=notes; this.users=users; this.topics=topics; this.clock=clock;this.invalidation=invalidation;this.analogyIndex=analogyIndex;
    }
    @Transactional
    public NoteResponse create(UUID userId,NoteCreateRequest request) {
        String title=TextValidation.title(request.title(),"title","제목",200);
        String body=TextValidation.body(request.body()==null?"":request.body());
        lock(userId);
        if(request.topicId()!=null) { topics.owned(userId,request.topicId()); }
        var note=new Note(userId,request.topicId(),title,body,clock.instant());
        checkTitle(userId,note.getTopicId(),title,note.getId());
        note=save(note);
        // 비슷한 개념 추천의 한가할 때 채우기가 쉬고 있으면 깨운다(꺼져 있으면 아무 일도 하지 않는다).
        analogyIndex.wake();
        return NoteResponse.from(note);
    }
    @Transactional
    public NoteResponse update(UUID userId,UUID id,NoteUpdateRequest request) {
        String title=TextValidation.title(request.title(),"title","제목",200);
        String body=TextValidation.body(request.body());
        lock(userId);
        Note note=owned(userId,id,true);
        requireWritable(note);
        if(note.getVersion()!=request.version()) {
            throw new ApiException(ErrorCode.NOTE_CONFLICT,"다른 곳에서 이 노트가 먼저 수정되었습니다.",Map.of("current",NoteResponse.from(note)));
        }
        checkTitle(userId,note.getTopicId(),title,id);
        boolean bodyChanged=!note.getBody().equals(body);
        note.edit(title,body,clock.instant());
        Note saved=save(note);
        invalidation.noteChanged(userId,id,bodyChanged);
        analogyIndex.wake();
        return NoteResponse.from(saved);
    }
    @Transactional
    public NoteResponse move(UUID userId,UUID id,UUID destination) {
        lock(userId);
        Note note=owned(userId,id,false);
        requireWritable(note);
        if(destination!=null) { topics.owned(userId,destination); }
        if(notes.titleExists(userId,destination,note.getTitle(),id)) { throw moveDuplicate(note.getTitle()); }
        try {
            if(notes.move(userId,id,destination,clock.instant())!=1) {
                throw new ApiException(ErrorCode.NOT_FOUND,"삭제된 노트입니다");
            }
        } catch(DataIntegrityViolationException exception) {
            for(Throwable cause=exception;cause!=null;cause=cause.getCause()) {
                if(cause instanceof ConstraintViolationException constraint && "note_topic_title_unique".equals(constraint.getConstraintName())) {
                    throw moveDuplicate(note.getTitle());
                }
            }
            throw exception;
        }
        // 주제 이동은 분석 입력을 바꾸지 않는다. 실행 중 작업·근거·결과를 그대로 둔다.
        return NoteResponse.from(owned(userId,id,false));
    }
    private ApiException moveDuplicate(String title) {
        return new ApiException(ErrorCode.NOTE_TITLE_TAKEN,"옮길 주제에 같은 제목의 노트가 있어 옮기지 못했습니다.",Map.of("titles",List.of(title)));
    }
    /**
     * 추천의 근거로 쓰인 노트도 지운다(#217, rules.md "삭제와 탈퇴"). NOTE_DELETE_BLOCKED는 더 이상 내지 않는다.
     * 그 노트를 인용한 결과는 근거 소실이 되고 결과·답·검토 이력은 남는다. 노트가 입력에 든 대기·진행 작업은 함께 끝난다.
     */
    @Transactional
    public void delete(UUID userId,UUID id) {
        lock(userId);
        Note note=notes.lockForDelete(userId,id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND,"삭제된 노트입니다"));
        invalidation.noteDeleted(userId,id);
        notes.delete(note); notes.flush();
    }
    /**
     * 연결 하나에서 온 노트를 모두 지운다(연결 끊기의 notes=delete). 노트마다 {@link #delete}와 같은 규칙이다.
     * 호출하는 쪽이 사용자 행과 연결 행을 잠그고 연결이 이 사용자의 것임을 확인한 뒤에 부른다. 지운 노트 수를 준다.
     */
    @Transactional
    public int deleteLinked(UUID userId,UUID linkId) {
        lock(userId);
        List<UUID> ids=notes.lockLinked(userId,linkId);
        if(ids.isEmpty()) return 0;
        invalidation.notesDeleted(userId,ids);
        int deleted=0;
        for(int from=0;from<ids.size();from+=500) {
            deleted+=notes.deleteOwned(userId,ids.subList(from,Math.min(ids.size(),from+500)));
        }
        return deleted;
    }
    @Transactional(readOnly=true)
    public NoteResponse get(UUID userId,UUID id) { return NoteResponse.from(owned(userId,id,false)); }
    @Transactional(readOnly=true)
    public NoteListResponse list(UUID userId,String filter,String sort,String q) {
        String query=q==null?"":q.trim();
        if(query.codePointCount(0,query.length())>100) {
            throw TextValidation.invalid("q","too_long","검색어는 100자 이하로 입력하세요.");
        }
        boolean all=filter==null,unassigned="none".equals(filter);
        UUID topicId=null;
        if(!all && !unassigned) {
            try {
                topicId=UUID.fromString(filter);
                if(!topicId.toString().equalsIgnoreCase(filter)) { throw new IllegalArgumentException(); }
            } catch(IllegalArgumentException exception) { throw TextValidation.invalid("topicId","invalid","주제 ID가 올바르지 않습니다."); }
            topics.owned(userId,topicId);
        }
        if(!"title".equals(sort) && !"updated".equals(sort)) {
            throw TextValidation.invalid("sort","invalid","정렬 기준이 올바르지 않습니다.");
        }
        String pattern=query.isEmpty()?null:"%"+escapeLike(query)+"%";
        return new NoteListResponse(notes.list(userId,all,unassigned,topicId,pattern,sort).stream()
                .map(note -> summary(note,query)).toList());
    }
    private String escapeLike(String query) {
        return query.replace("\\","\\\\").replace("%","\\%").replace("_","\\_");
    }
    @Transactional(readOnly=true)
    public void requireOwned(UUID userId,UUID id) {
        if(!notes.existsByIdAndUserId(id,userId)) {
            throw new ApiException(ErrorCode.NOT_FOUND,"삭제된 노트입니다");
        }
    }
    private Note owned(UUID userId,UUID id,boolean saving) {
        return notes.findByIdAndUserId(id,userId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND,
                saving?"다른 곳에서 삭제된 노트입니다":"삭제된 노트입니다"));
    }
    /**
     * 연결된 노트는 이 앱에서 읽기 전용이다(#216). 노트 소유를 확인한 바로 뒤, version 비교와 제목 중복 검사보다 먼저 거절한다.
     * folder_link를 꺼도, 연결을 끊고 노트를 남겨도 그대로다. MCP의 고치기·이름 바꾸기·옮기기도 이 서비스를 거쳐 같은 이유로 거절된다.
     */
    private static void requireWritable(Note note) {
        if(note.isReadOnly()) {
            throw new ApiException(ErrorCode.NOTE_READ_ONLY,READ_ONLY_MESSAGE);
        }
    }
    private void lock(UUID userId) {
        users.lockById(userId).orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED,"로그인이 필요합니다."));
    }
    private void checkTitle(UUID userId,UUID topicId,String title,UUID except) {
        if(notes.titleExists(userId,topicId,title,except)) { throw duplicate(topicId,title); }
    }
    private Note save(Note note) {
        try { return notes.saveAndFlush(note); }
        catch(DataIntegrityViolationException exception) {
            for(Throwable cause=exception;cause!=null;cause=cause.getCause()) {
                if(cause instanceof ConstraintViolationException constraint && "note_topic_title_unique".equals(constraint.getConstraintName())) {
                    throw duplicate(note.getTopicId(),note.getTitle());
                }
            }
            throw exception;
        }
    }
    private ApiException duplicate(UUID topicId,String title) {
        return new ApiException(ErrorCode.NOTE_TITLE_TAKEN,topicId==null?"미분류에 같은 제목의 노트가 있습니다.":"같은 주제에 같은 제목의 노트가 있습니다.",Map.of("titles",List.of(title)));
    }
    private NoteSummaryResponse summary(Note note,String query) {
        String body=note.getBody();
        int total=body.codePointCount(0,body.length());
        int start=0;
        if(!query.isEmpty()) {
            var match=Pattern.compile(Pattern.quote(query),Pattern.CASE_INSENSITIVE|Pattern.UNICODE_CASE).matcher(body);
            if(match.find()) {
                start=Math.max(0,body.codePointCount(0,match.start())-20);
                start=Math.min(start,Math.max(0,total-80));
            }
        }
        int end=Math.min(total,start+80);
        String snippet=body.substring(body.offsetByCodePoints(0,start),body.offsetByCodePoints(0,end));
        return NoteSummaryResponse.from(note,snippet);
    }
}
