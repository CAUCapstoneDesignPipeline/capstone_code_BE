package com.example.capstone.conversion.service;

import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import com.example.capstone.conversion.worker.HandwritingWorker;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.example.capstone.conversion.repository.ConversionRepository;

@Component
public class ConversionCleanup {
    private final ConversionRepository db;private final ConversionService service;private final SourceStorage storage;private final TransactionTemplate tx;private final ObjectProvider<HandwritingWorker> handwriting;
    public ConversionCleanup(ConversionRepository db,ConversionService service,SourceStorage storage,PlatformTransactionManager manager,ObjectProvider<HandwritingWorker> handwriting) { this.db=db;this.service=service;this.storage=storage;tx=new TransactionTemplate(manager);this.handwriting=handwriting; }
    @Scheduled(fixedDelayString="${capstone.conversion.cleanup-ms:60000}",initialDelayString="${capstone.conversion.cleanup-ms:60000}")
    public void sweep() {
        if(!storage.configured())return;
        for(var f:tx.execute(status->db.dueFiles()))service.expireSourceIfEligible(UUID.fromString(f.path("user_id").asString()),UUID.fromString(f.path("id").asString()));
        deletePending();
        storage.garbageCollect(key->tx.execute(status->db.referenced(key)));
        // 필기 변환의 남은 작업 폴더(지금 쓰지 않고 1시간 넘게 바뀌지 않은 것)
        var worker=handwriting.getIfAvailable();if(worker!=null)worker.sweepWorkFolders(false);
    }
    public void deletePending() {
        if(!storage.configured())return;
        for(var f:tx.execute(status->db.pendingDeletes()))if(storage.delete(UUID.fromString(f.path("object_key").asString())))tx.executeWithoutResult(status->db.deleted(UUID.fromString(f.path("id").asString())));
    }
}
