package com.zzp.aiagent.controller;

import com.zzp.aiagent.common.BaseResponse;
import com.zzp.aiagent.common.ResultUtils;
import com.zzp.aiagent.core.ExternalImageService;
import com.zzp.aiagent.model.entity.GalleryPicture;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("!test")
@RequestMapping("/api/v1/ai/external-images")
@RequiredArgsConstructor
public class ExternalImageController {
    private final ExternalImageService images;

    public record ImportRequest(String provider,Long assetId,String name) {}
    public record ImportResult(Long pictureId) {}

    @GetMapping("/{provider}/{assetId}/content")
    public ResponseEntity<byte[]> content(@PathVariable String provider,@PathVariable long assetId){
        var content=images.content(provider,assetId);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(content.mediaType()))
                .cacheControl(CacheControl.maxAge(java.time.Duration.ofMinutes(5)).cachePrivate())
                .body(content.bytes());
    }

    @PostMapping("/import")
    public BaseResponse<ImportResult> importAsset(@RequestBody ImportRequest request,
            @RequestHeader("X-Idempotency-Key") String requestKey){
        com.zzp.aiagent.common.ThrowUtils.throwIf(request==null || request.assetId()==null,
                com.zzp.aiagent.exception.ErrorCode.PARAMS_ERROR);
        GalleryPicture picture=images.importAsset(request.provider(),request.assetId(),request.name(),requestKey);
        return ResultUtils.success(new ImportResult(picture.id()));
    }
}
