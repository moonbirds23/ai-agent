package com.zzp.aiagent.core;

import com.zzp.aiagent.conversation.TurnExecutionContext;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.model.dto.image.*;
import com.zzp.aiagent.model.entity.GalleryPicture;
import com.zzp.aiagent.security.*;
import com.zzp.aiagent.service.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CoreGalleryServiceTest {
    @SuppressWarnings("unchecked")
    @Test void generatedBytesUseRealFormatAndTurnScopedIdempotencyKey(){
        var core=mock(CorePictureClient.class);var retriever=mock(ObjectProvider.class);var download=mock(ImageDownloadService.class);
        var events=mock(ApplicationEventPublisher.class);
        var service=new CoreGalleryService(core,retriever,download,events);
        byte[] png=new byte[]{(byte)0x89,0x50,0x4e,0x47,0x0d,0x0a,0x1a,0x0a,1};
        var saved=GalleryPicture.forUpload("saved",null,null,List.of(),png.length,1,1,1,"png","AI_GENERATED","MAIN","h");
        when(core.upload(any(),anyString(),anyString(),eq(true),anyString(),anyMap())).thenReturn(saved);
        UUID turn=UUID.randomUUID();
        UUID conversation=UUID.randomUUID();
        try(var user=UserExecutionContext.open(new VerifiedIdentity(7,"token",()->{}));
            var execution=TurnExecutionContext.open(new TurnExecutionContext(turn,"user-7:"+conversation))){
            assertThat(service.saveGenerated(new ImageGenerationResult(null,Base64.getEncoder().encodeToString(png),null,Map.of()),"name")).isSameAs(saved);
        }
        verify(core).upload(argThat(actual->Arrays.equals(actual,png)),eq("image/png"),eq("name"),eq(true),
                eq("turn:"+turn+":generated"),argThat(provenance -> turn.toString().equals(provenance.get("turnId"))
                        && conversation.toString().equals(provenance.get("conversationId"))));
        verify(events).publishEvent((Object) argThat((Object event) ->
                event instanceof com.zzp.aiagent.event.GalleryPictureSavedEvent savedEvent
                        && savedEvent.picture().equals(saved)));
    }

    @SuppressWarnings("unchecked")
    @Test void contentTypeHeaderCannotDisguiseNonImageBytes(){
        var core=mock(CorePictureClient.class);var service=new CoreGalleryService(core,mock(ObjectProvider.class),mock(ImageDownloadService.class),mock(ApplicationEventPublisher.class));
        var request=new com.zzp.aiagent.domain.gallery.GalleryUploadRequest(Base64.getEncoder().encodeToString("not an image".getBytes()),"bad",null,null,List.of(),null,"MAIN");
        assertThatThrownBy(()->service.upload(request)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(core);
    }
}
