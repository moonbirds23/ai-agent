package com.zzp.aiagent.core;

import com.zzp.aiagent.common.ThrowUtils;
import com.zzp.aiagent.domain.pexels.PexelsPhoto;
import com.zzp.aiagent.domain.pexels.PexelsPhotoService;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.model.entity.GalleryPicture;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.Locale;

/** Resolves external assets by provider-owned identifiers; caller URLs are never accepted. */
@Service
@Profile("!test")
@RequiredArgsConstructor
public class ExternalImageService {
    private static final int MAX_IMPORTED_BYTES = 10 * 1024 * 1024;
    private final PexelsPhotoService pexels;
    private final CorePictureClient core;

    public record Content(byte[] bytes,String mediaType,String title,String sourceUrl) {}

    public Content content(String provider,long assetId){
        ThrowUtils.throwIf(assetId<=0,ErrorCode.PARAMS_ERROR);
        ThrowUtils.throwIf(!"PEXELS".equals(normalize(provider)),ErrorCode.PARAMS_ERROR,"不支持的外部图片来源");
        PexelsPhoto photo=pexels.getPhoto(assetId);
        ThrowUtils.throwIf(photo==null || photo.id()!=assetId,ErrorCode.RESOURCE_NOT_FOUND);
        String url=best(photo);
        ThrowUtils.throwIf(url.isBlank(),ErrorCode.RESOURCE_NOT_FOUND);
        byte[] bytes=pexels.downloadPhoto(url);
        ThrowUtils.throwIf(bytes.length==0 || bytes.length>MAX_IMPORTED_BYTES,ErrorCode.IMAGE_TOO_LARGE);
        String mediaType=ImageBytes.mediaType(bytes);
        String title=photo.alt()==null || photo.alt().isBlank()?"pexels-"+assetId:photo.alt().strip();
        return new Content(bytes,mediaType,title,photo.url());
    }

    public GalleryPicture importAsset(String provider,long assetId,String name,String requestKey){
        ThrowUtils.throwIf(requestKey==null || requestKey.isBlank() || requestKey.length()>128,ErrorCode.PARAMS_ERROR,"缺少有效的幂等键");
        Content content=content(provider,assetId);
        String acceptedName=name==null || name.isBlank()?content.title():name.strip();
        if(acceptedName.length()>120)acceptedName=acceptedName.substring(0,120);
        return core.uploadImported(content.bytes(),content.mediaType(),acceptedName,normalize(provider),Long.toString(assetId),requestKey);
    }

    private static String normalize(String provider){return provider==null?"":provider.strip().toUpperCase(Locale.ROOT);}
    private static String best(PexelsPhoto photo){
        if(photo.src()==null)return "";
        if(photo.src().large()!=null && !photo.src().large().isBlank())return photo.src().large();
        if(photo.src().large2x()!=null && !photo.src().large2x().isBlank())return photo.src().large2x();
        if(photo.src().original()!=null)return photo.src().original();
        return "";
    }
}
