package com.zzp.aiagent.controller;

import com.zzp.aiagent.common.BaseResponse;
import com.zzp.aiagent.common.ResultUtils;
import com.zzp.aiagent.domain.rag.RagSearchCriteria;
import com.zzp.aiagent.service.HybridGalleryRetriever;
import com.zzp.aiagent.service.RagReranker;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Single user-facing semantic search endpoint shared by gallery surfaces. */
@RestController
@Profile("!test")
@RequestMapping("/api/v1/ai/gallery/search")
@RequiredArgsConstructor
public class GallerySearchController {
    private final HybridGalleryRetriever retriever;
    private final RagReranker reranker;

    @GetMapping
    public BaseResponse<?> search(@RequestParam String query,
                                  @RequestParam(defaultValue = "24") int limit,
                                  @RequestParam(defaultValue = "false") boolean favoritedOnly) {
        int size=Math.max(1,Math.min(limit,100));
        var criteria=new RagSearchCriteria(query,null,java.util.List.of(),java.util.List.of(),java.util.List.of(),java.util.List.of(),favoritedOnly,"overall",Math.min(size*2,50),size,0.25);
        var records=reranker.rerank(retriever.retrieve(criteria),criteria).stream().map(c -> java.util.Map.of(
                "picture",c.picture(),"score",c.finalScore(),"reasons",c.reasons())).toList();
        return ResultUtils.success(java.util.Map.of("records",records,"total",records.size()));
    }
}
