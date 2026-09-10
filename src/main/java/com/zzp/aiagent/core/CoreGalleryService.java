package com.zzp.aiagent.core;

import com.zzp.aiagent.common.ThrowUtils;
import com.zzp.aiagent.domain.gallery.*;
import com.zzp.aiagent.exception.*;
import com.zzp.aiagent.model.entity.GalleryPicture;
import com.zzp.aiagent.repository.GalleryPictureRepository;
import com.zzp.aiagent.service.*;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.*;
import org.springframework.stereotype.Service;
import java.time.LocalDateTime;
import java.util.*;

@Service @Primary @Profile("!test") @RequiredArgsConstructor
public class CoreGalleryService implements GalleryService,GalleryPictureRepository {
    private final CorePictureClient core;
    private final ObjectProvider<HybridGalleryRetriever> retriever;
    private final ImageDownloadService download;
    private final ObjectProvider<PictureAiProfileService> profileService;
    @Override public GalleryPicture upload(GalleryUploadRequest request){
        String value=request.imageBase64();ThrowUtils.throwIf(value==null || value.isBlank(),ErrorCode.PARAMS_ERROR);
        String mime="image/png";int comma=value.indexOf(',');
        if(value.startsWith("data:")){ThrowUtils.throwIf(comma<0 || !value.substring(0,comma).endsWith(";base64"),ErrorCode.PARAMS_ERROR);mime=value.substring(5,value.indexOf(';'));value=value.substring(comma+1);}
        byte[] bytes;try{bytes=Base64.getDecoder().decode(value);}catch(IllegalArgumentException e){throw new BusinessException(ErrorCode.IMAGE_FORMAT_INVALID);}
        mime=ImageBytes.mediaType(bytes);
        GalleryPicture saved=core.upload(bytes,mime,request.name(),false,null);
        indexAfterSave(saved,bytes,mime);
        return saved;
    }
    @Override public GalleryPicture importUrl(GalleryImportUrlRequest request){
        var image=download.download(request.imageUrl());
        String mime=ImageBytes.mediaType(image.bytes());
        GalleryPicture saved=core.upload(image.bytes(),mime,request.name(),false,null);
        indexAfterSave(saved,image.bytes(),mime);
        return saved;
    }
    @Override public GalleryPicture saveGenerated(com.zzp.aiagent.model.dto.image.ImageGenerationResult result,String name){
        byte[] bytes;
        if(result.imageBase64()!=null && !result.imageBase64().isBlank()){
            String value=result.imageBase64();int comma=value.indexOf(',');if(value.startsWith("data:") && comma>=0)value=value.substring(comma+1);
            try{bytes=Base64.getDecoder().decode(value);}catch(IllegalArgumentException failure){throw new BusinessException(ErrorCode.IMAGE_FORMAT_INVALID);}
        }else{
            ThrowUtils.throwIf(result.imageUrl()==null || result.imageUrl().isBlank(),ErrorCode.IMAGE_GENERATION_FAILED,"生图结果没有可保存内容");
            bytes=download.download(result.imageUrl()).bytes();
        }
        var turn=com.zzp.aiagent.conversation.TurnExecutionContext.get();
        ThrowUtils.throwIf(turn==null,ErrorCode.CONFLICT_ERROR,"生成图保存必须属于已接受的 turn");
        String mime=ImageBytes.mediaType(bytes);
        var provenance=new LinkedHashMap<String,String>();
        Object provider=result.metadata()==null?null:result.metadata().get("provider");
        if(provider!=null){provenance.put("provider","ZHIPU");provenance.put("model",provider.toString());}
        provenance.put("turnId",turn.id().toString());
        String conversationKey=turn.conversationKey();
        int separator=conversationKey.lastIndexOf(':');
        if(separator>=0 && separator+1<conversationKey.length())provenance.put("conversationId",conversationKey.substring(separator+1));
        GalleryPicture saved=core.upload(bytes,mime,name,true,"turn:"+turn.id()+":generated",provenance);
        indexAfterSave(saved,bytes,mime);
        return saved;
    }
    @Override public GalleryPageResult listAll(GalleryQueryRequest q){
        int page=q.page()==null?1:q.page(),size=q.pageSize()==null?20:q.pageSize();
        ThrowUtils.throwIf(page<1 || size<1 || size>100,ErrorCode.PARAMS_ERROR);
        var data=catalog((page-1)*size,size,q.keyword(),q.category(),q.tags(),q.favoritedOnly(),q.sourceType(),recallScope(q.favoritedOnly()),null);
        var list=new ArrayList<GalleryPicture>();data.path("records").forEach(node->list.add(core.picture(node)));
        return new GalleryPageResult(list,data.path("total").asLong(),page,size);
    }
    @Override public GalleryPicture getById(Long id){return core.get(id);}
    @Override public List<GalleryPicture> listByIds(List<Long> ids){return core.authorize(ids);}
    @Override public byte[] downloadPicture(Long id){return core.content(id);}
    @Override public GalleryPicture favorite(Long id,boolean favorite){core.request("/api/v1/pictures/"+id+"/favorite",favorite?"PUT":"DELETE",null);return getById(id);}
    @Override public void delete(Long id){core.request("/api/v1/pictures/"+id,"DELETE",null);}
    @Override public GalleryPicture update(Long id,String name,String introduction,String category,List<String> tags){
        var body=new LinkedHashMap<String,Object>();body.put("name",name);body.put("introduction",introduction);body.put("category",category);body.put("tags",tags);
        core.request("/api/v1/pictures/"+id,"PATCH",body);return getById(id);
    }
    @Override public List<GalleryPicture> search(String query,int limit){
        return retriever.getObject().retrieve(new com.zzp.aiagent.domain.rag.RagSearchCriteria(query,null,List.of(),List.of(),List.of(),List.of(),false,"overall",Math.min(limit*2,50),limit,0.4)).stream().limit(limit).map(com.zzp.aiagent.domain.rag.RagCandidate::picture).toList();
    }
    @Override public Optional<GalleryPicture> findById(Long id){return core.authorize(List.of(id)).stream().findFirst();}
    @Override public List<GalleryPicture> findByIds(List<Long> ids){return core.authorize(ids);}
    @Override public List<GalleryPicture> findAll(){throw new UnsupportedOperationException("Use authorized pagination");}
    @Override public GalleryPicture save(GalleryPicture p){throw new UnsupportedOperationException("Core owns picture writes");}
    @Override public void deleteById(Long id){delete(id);}
    @Override public List<GalleryPicture> findExpiredCache(LocalDateTime cutoff){throw new UnsupportedOperationException("Core owns object lifecycle");}
    @Override public List<GalleryPicture> findByHash(String hash){throw new UnsupportedOperationException("Core performs atomic deduplication");}
    @Override public List<GalleryPicture> searchByKeyword(String query,int limit){return findAllPaged(0,Math.min(limit,100),query,null,null,false,null);}
    @Override public List<GalleryPicture> findAllPaged(int offset,int limit,String keyword,String category,List<String> tags,Boolean favorite,String source){
        var list=new ArrayList<GalleryPicture>();catalog(offset,limit,keyword,category,tags,favorite,source,recallScope(favorite),null).path("records").forEach(node->list.add(core.picture(node)));return list;
    }
    @Override public int countFiltered(String keyword,String category,List<String> tags,Boolean favorite,String source){return catalog(0,1,keyword,category,tags,favorite,source,recallScope(favorite),null).path("total").asInt();}
    /**
     * Explicit-reference recall: metadata for exactly these picture ids. Core still re-authorizes
     * every id through requirePicture(REFERENCE), so the id list narrows nothing by itself.
     */
    public List<GalleryPicture> listExplicit(List<Long> pictureIds){
        if(pictureIds==null || pictureIds.isEmpty())return List.of();
        List<Long> distinct=pictureIds.stream().distinct().limit(100).toList();
        var list=new ArrayList<GalleryPicture>();
        catalog(0,distinct.size(),null,null,null,false,null,"EXPLICIT_IDS",distinct).path("records").forEach(node->list.add(core.picture(node)));
        return list;
    }
    /**
     * launch-plan §5.2: the gallery default is the personal-owned scope; favorites is a separate
     * view. Team spaces and the public gallery are never mixed into the default recall.
     */
    private static String recallScope(Boolean favoritedOnly){
        return Boolean.TRUE.equals(favoritedOnly)?"PERSONAL_FAVORITES":"PERSONAL_OWNED";
    }
    private com.fasterxml.jackson.databind.JsonNode catalog(int offset,int limit,String keyword,String category,List<String> tags,Boolean favorite,String source,String scope,List<Long> pictureIds){
        var body=new LinkedHashMap<String,Object>();body.put("offset",offset);body.put("limit",limit);body.put("keyword",keyword);body.put("category",category);body.put("tags",tags);body.put("favoritedOnly",favorite);body.put("sourceType",source);body.put("scope",scope);
        if(pictureIds!=null && !pictureIds.isEmpty())body.put("pictureIds",pictureIds);
        return core.request("/internal/v1/pictures/catalog","POST",body);
    }
    private void indexAfterSave(GalleryPicture picture,byte[] bytes,String mime){
        try { profileService.getObject().analyzeDirect(picture,bytes,mime); }
        catch (RuntimeException failure) { org.slf4j.LoggerFactory.getLogger(getClass()).warn("[CoreGallery] 图片已保存但画像索引失败 pictureId={}",picture.id(),failure); }
    }
}
