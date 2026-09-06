package com.zzp.aiagent.model.entity;

import com.zzp.aiagent.model.enums.StorageLocation;

import java.time.LocalDateTime;
import java.util.List;

@com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown=true)
public record GalleryPicture(
        Long id,
        String url,
        String thumbnailUrl,
        String name,
        String introduction,
        String category,
        List<String> tags,
        Long picSize,
        Integer picWidth,
        Integer picHeight,
        Double picScale,
        String picFormat,
        Long userId,
        Long spaceId,
        Integer reviewStatus,
        String picColor,
        String sourceType,
        Boolean favorited,
        LocalDateTime createTime,
        LocalDateTime updateTime,
        String storageLocation,
        String picHash,
        String visibility,
        String reviewState,
        String resourceVersion
) {
    public GalleryPicture(Long id,String url,String thumbnailUrl,String name,String introduction,String category,List<String> tags,
            Long picSize,Integer picWidth,Integer picHeight,Double picScale,String picFormat,Long userId,Long spaceId,Integer reviewStatus,
            String picColor,String sourceType,Boolean favorited,LocalDateTime createTime,LocalDateTime updateTime,String storageLocation,String picHash){
        this(id,url,thumbnailUrl,name,introduction,category,tags,picSize,picWidth,picHeight,picScale,picFormat,userId,spaceId,reviewStatus,picColor,sourceType,favorited,createTime,updateTime,storageLocation,picHash,"PRIVATE",reviewStatus!=null && reviewStatus==1?"APPROVED":"NOT_SUBMITTED",null);
    }
    public GalleryPicture {
        if (storageLocation == null) storageLocation = StorageLocation.MAIN;
    }

    /** Build the object storage key for this picture's original file. */
    public String storageKey() {
        String ext = picFormat != null && !picFormat.isBlank() ? picFormat : "png";
        return "gallery/" + userId + "/" + id + "/origin." + ext;
    }

    /** Create a new picture record for upload (id=null, url=null, defaults applied). */
    public static GalleryPicture forUpload(String name, String introduction, String category,
            List<String> tags, long picSize, int width, int height, double scale,
            String picFormat, String sourceType, String storageLocation, String picHash) {
        return new GalleryPicture(null, null, null, name, introduction, category,
                tags != null ? List.copyOf(tags) : List.of(),
                picSize, width, height, scale, picFormat, null, 0L, 1, null,
                sourceType, false, LocalDateTime.now(), LocalDateTime.now(),
                storageLocation, picHash);
    }

    /** Return a copy of this picture with a new url. */
    public GalleryPicture withOwner(long ownerId) {
        return new GalleryPicture(id,url,thumbnailUrl,name,introduction,category,tags,picSize,picWidth,picHeight,picScale,
                picFormat,ownerId,spaceId,reviewStatus,picColor,sourceType,favorited,createTime,updateTime,storageLocation,picHash,
                visibility,reviewState,resourceVersion);
    }

    public GalleryPicture withUrl(String url) {
        return new GalleryPicture(id, url, thumbnailUrl, name, introduction, category,
                tags, picSize, picWidth, picHeight, picScale, picFormat,
                userId, spaceId, reviewStatus, picColor, sourceType, favorited,
                createTime, updateTime, storageLocation, picHash,visibility,reviewState,resourceVersion);
    }

    /** Return a copy of this picture with the favorited flag and updateTime set to now. */
    public GalleryPicture withFavorite(boolean favorited) {
        return new GalleryPicture(id, url, thumbnailUrl, name, introduction, category,
                tags, picSize, picWidth, picHeight, picScale, picFormat,
                userId, spaceId, reviewStatus, picColor, sourceType, favorited,
                createTime, LocalDateTime.now(), storageLocation, picHash,visibility,reviewState,resourceVersion);
    }

    /** Return a copy with updated metadata (name, introduction, category, tags). */
    public GalleryPicture withMeta(String name, String introduction, String category, List<String> tags) {
        return new GalleryPicture(id, url, thumbnailUrl, name, introduction, category,
                tags != null ? List.copyOf(tags) : this.tags,
                picSize, picWidth, picHeight, picScale, picFormat,
                userId, spaceId, reviewStatus, picColor, sourceType, favorited,
                createTime, LocalDateTime.now(), storageLocation, picHash,visibility,reviewState,resourceVersion);
    }
}
