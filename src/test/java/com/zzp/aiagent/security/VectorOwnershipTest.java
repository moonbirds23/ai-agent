package com.zzp.aiagent.security;

import com.zzp.aiagent.manager.PgVectorIndexService;
import com.zzp.aiagent.model.entity.GalleryPicture;
import com.zzp.aiagent.repository.GalleryPictureRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class VectorOwnershipTest {
    @Test void ownerFilterIsAppliedBeforeVectorSearchAndCannotBeSuppliedByMetadata() {
        var vectors=mock(VectorStore.class);var pictures=mock(GalleryPictureRepository.class);
        when(vectors.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        var picture=GalleryPicture.forUpload("a",null,null,List.of(),1,1,1,1,"png","UPLOAD","MAIN","hash").withOwner(42);
        when(pictures.findById(10L)).thenReturn(Optional.of(picture));
        var service=new PgVectorIndexService(vectors,pictures);
        try(var scope=UserExecutionContext.open(new VerifiedIdentity(42,"test",()->{}))) {
            service.search("match another user's image",5,0.1);
            service.upsertPictureVector(10L,"index",Map.of("ownerUserId",99));
        }
        var request=ArgumentCaptor.forClass(SearchRequest.class);verify(vectors).similaritySearch(request.capture());
        assertThat(request.getValue().getFilterExpression().toString()).contains("ownerUserId","42").doesNotContain("99");
        @SuppressWarnings("unchecked") ArgumentCaptor<List<Document>> docs=ArgumentCaptor.forClass(List.class);
        verify(vectors).add(docs.capture());assertThat(docs.getValue().getFirst().getMetadata().get("ownerUserId")).isEqualTo(42L);
    }
    @Test void foreignOrRevokedActorCannotWriteOrDeleteVector() {
        var vectors=mock(VectorStore.class);var pictures=mock(GalleryPictureRepository.class);
        when(pictures.findById(anyLong())).thenReturn(Optional.empty());
        var service=new PgVectorIndexService(vectors,pictures);
        try(var scope=UserExecutionContext.open(new VerifiedIdentity(42,"test",()->{}))) {
            assertThatThrownBy(()->service.upsertPictureVector(99L,"text",Map.of())).isInstanceOf(com.zzp.aiagent.exception.BusinessException.class);
            assertThatThrownBy(()->service.deletePictureVector(99L)).isInstanceOf(com.zzp.aiagent.exception.BusinessException.class);
        }
        try(var scope=UserExecutionContext.open(new VerifiedIdentity(42,"test",()->{throw new LoginFailure(401);}))) {
            assertThatThrownBy(()->service.deletePictureVector(99L)).isInstanceOf(LoginFailure.class);
        }
        verifyNoInteractions(vectors);
    }
}
