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

    @Test void finalAuthorizationAndResourceVersionRemoveStaleVectorCandidates(){
        var vectors=mock(VectorStore.class);var pictures=mock(GalleryPictureRepository.class);
        Document candidate=Document.builder().id(UUID.randomUUID().toString()).text("secret")
                .metadata(Map.of("_pictureId",99L,"ownerUserId",42L,"resourceVersion","1")).score(0.9).build();
        when(vectors.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(candidate));
        var service=new PgVectorIndexService(vectors,pictures);
        try(var scope=UserExecutionContext.open(new VerifiedIdentity(42,"test",()->{}))){
            when(pictures.findByIds(List.of(99L))).thenReturn(List.of());
            assertThat(service.search("secret",5,0.1)).isEmpty();
            var live=new GalleryPicture(99L,"/content",null,"live",null,null,List.of(),1L,1,1,1D,"png",42L,null,0,null,"UPLOAD",false,null,null,"MAIN","hash","PRIVATE","NOT_SUBMITTED","2");
            when(pictures.findByIds(List.of(99L))).thenReturn(List.of(live));
            assertThat(service.search("secret",5,0.1)).isEmpty();
        }
    }
}
