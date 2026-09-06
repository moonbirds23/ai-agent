package com.zzp.aiagent.manager;

import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.LocalDateTime;

/** Internal scheduled maintenance: the database selects expired CACHE rows, never caller supplied IDs/owners. */
@Service
@Profile("legacy-gallery & !test")
@RequiredArgsConstructor
public class ExpiredGalleryMaintenance {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final org.springframework.ai.vectorstore.VectorStore vectors;
    private final ObjectStorageService storage;

    public int cleanupBefore(LocalDateTime cutoff) {
        return transactions.execute(tx -> {
            var rows=jdbc.queryForList("""
                    SELECT id,user_id,pic_format FROM gallery_picture
                    WHERE storage_location='CACHE' AND is_delete=0 AND create_time<?
                    ORDER BY create_time,id LIMIT 100 FOR UPDATE SKIP LOCKED
                    """,cutoff);
            for (var row:rows) {
                long id=((Number)row.get("id")).longValue();
                vectors.delete(PgVectorIndexService.uuidForPicture(id).toString());
                jdbc.update("DELETE FROM picture_ai_profile WHERE picture_id=?",id);
                jdbc.update("UPDATE gallery_picture SET is_delete=1,update_time=CURRENT_TIMESTAMP WHERE id=?",id);
                String format=(String)row.get("pic_format");
                String key="gallery/"+row.get("user_id")+"/"+id+"/origin."+(format==null || format.isBlank()?"png":format);
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCommit() { storage.delete(key); }
                });
            }
            return rows.size();
        });
    }
}
