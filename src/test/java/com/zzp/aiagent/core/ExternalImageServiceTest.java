package com.zzp.aiagent.core;

import com.zzp.aiagent.domain.pexels.*;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.model.entity.GalleryPicture;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ExternalImageServiceTest {
    private final PexelsPhotoService pexels=mock(PexelsPhotoService.class);
    private final CorePictureClient core=mock(CorePictureClient.class);
    private final ExternalImageService service=new ExternalImageService(pexels,core);

    @Test void resolvesProviderAssetIdAndNeverAcceptsCallerUrl(){
        byte[] png=new byte[]{(byte)0x89,0x50,0x4e,0x47,0x0d,0x0a,0x1a,0x0a,1};
        when(pexels.getPhoto(42)).thenReturn(photo(42,"https://images.pexels.test/trusted.png"));
        when(pexels.downloadPhoto("https://images.pexels.test/trusted.png")).thenReturn(png);
        var saved=GalleryPicture.forUpload("saved",null,null,List.of(),png.length,1,1,1,"png","PEXELS","MAIN","hash");
        when(core.uploadImported(any(),anyString(),anyString(),anyString(),anyString(),anyString())).thenReturn(saved);

        assertThat(service.importAsset("pexels",42,"name","request-42")).isSameAs(saved);
        verify(core).uploadImported(png,"image/png","name","PEXELS","42","request-42");
    }

    @Test void rejectsUnknownProviderAndOversizedResponse(){
        assertThatThrownBy(()->service.content("ARBITRARY_URL",42)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(pexels,core);

        when(pexels.getPhoto(42)).thenReturn(photo(42,"https://images.pexels.test/trusted.png"));
        when(pexels.downloadPhoto(anyString())).thenReturn(new byte[10*1024*1024+1]);
        assertThatThrownBy(()->service.content("PEXELS",42)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(core);
    }

    private static PexelsPhoto photo(long id,String large){
        return new PexelsPhoto(id,940,650,"https://www.pexels.com/photo/"+id,"author","",1,"#fff","title",
                new PexelsPhotoSrc("", "",large,"","","","",""));
    }
}
