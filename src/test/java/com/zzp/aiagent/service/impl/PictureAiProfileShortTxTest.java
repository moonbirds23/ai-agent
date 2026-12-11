package com.zzp.aiagent.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zzp.aiagent.core.CorePictureClient;
import com.zzp.aiagent.manager.ObjectStorageService;
import com.zzp.aiagent.manager.VectorIndexService;
import com.zzp.aiagent.model.dto.image.VisionAnalysisResult;
import com.zzp.aiagent.model.entity.GalleryPicture;
import com.zzp.aiagent.model.entity.PictureAiProfile;
import com.zzp.aiagent.repository.PictureAiProfileRepository;
import com.zzp.aiagent.service.GalleryService;
import com.zzp.aiagent.service.VisionAnalysisService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PictureAiProfileShortTxTest {

    @Test
    void visionAnalysisRunsOutsideDatabaseTransaction() {
        PictureAiProfileRepository repo = mock(PictureAiProfileRepository.class);
        VectorIndexService vector = mock(VectorIndexService.class);
        VisionAnalysisService vision = mock(VisionAnalysisService.class);
        GalleryService gallery = mock(GalleryService.class);
        ObjectStorageService storage = mock(ObjectStorageService.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        CorePictureClient core = mock(CorePictureClient.class);
        TransactionTemplate txTemplate = mock(TransactionTemplate.class);

        AtomicBoolean insideTx = new AtomicBoolean(false);
        AtomicBoolean visionObservedTx = new AtomicBoolean(false);
        AtomicBoolean txEntered = new AtomicBoolean(false);

        when(txTemplate.execute(any())).thenAnswer(inv -> {
            txEntered.set(true);
            insideTx.set(true);
            try {
                @SuppressWarnings("unchecked")
                TransactionCallback<Object> cb = inv.getArgument(0);
                return cb.doInTransaction(null);
            } finally {
                insideTx.set(false);
            }
        });

        PictureAiProfile saved = PictureAiProfile.pending(
                77L, "cat", "park", "photo", "warm", "center", "daylight", "calm", "prompt", "index")
                .withAnalyzedAt(LocalDateTime.now());
        PictureAiProfile indexed = saved.withVectorStatus(1);

        when(repo.findByPictureId(77L))
                .thenReturn(Optional.empty()) // pre-check outside tx
                .thenReturn(Optional.empty()) // double-check inside short tx
                .thenReturn(Optional.of(saved)) // inside index()
                .thenReturn(Optional.of(indexed)); // final read
        when(repo.save(any())).thenReturn(saved, indexed);
        when(vision.analyze(isNull(), anyString(), isNull())).thenAnswer(inv -> {
            visionObservedTx.set(insideTx.get());
            return new VisionAnalysisResult("ok", "cat", "park", "photo", "warm", "center", "daylight", "calm", "prompt");
        });

        PictureAiProfileServiceImpl service = new PictureAiProfileServiceImpl(
                repo, vector, vision, new ObjectMapper(), gallery, storage, jdbc, core, txTemplate);

        GalleryPicture picture = new GalleryPicture(
                77L, "https://cos.invalid/cat.png", null, "cat", "intro", "animal", List.of("cat"),
                100L, 10, 10, 1.0, "png", 1L, null, 1, null,
                "UPLOAD", false, LocalDateTime.now(), LocalDateTime.now(), "MAIN", "a".repeat(64),
                "PRIVATE", "NOT_SUBMITTED", "1");

        PictureAiProfile result = service.analyzeDirectWithBase64(picture, "data:image/png;base64,AA==", "image/png");

        assertThat(result.vectorStatus()).isEqualTo(1);
        assertThat(visionObservedTx.get()).isFalse();
        assertThat(txEntered.get()).isTrue();
        verify(jdbc).queryForList(contains("pg_advisory_xact_lock"), eq("profile:77"));
        verify(vector).upsertPictureVector(eq(77L), anyString(), anyMap());
    }
}
