package com.zzp.aiagent.usage;

import com.zzp.aiagent.conversation.TurnExecutionContext;
import lombok.RequiredArgsConstructor;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Last in-process gate before paid Zhipu calls initiated from tools or background helpers. */
@Aspect
@Component
@Profile("!test")
@RequiredArgsConstructor
public class UsagePaidProviderAspect {
    private final UsageSecondaryActionService usage;

    @Around("execution(public * com.zzp.aiagent.api.zhipu.ZhipuVisionAnalysisService.analyze(..))")
    public Object vision(ProceedingJoinPoint call){return usage.execute(UsageAction.IMAGE_ANALYSIS,()->proceed(call));}

    @Around("execution(public * com.zzp.aiagent.api.zhipu.ZhipuImageGenerationService.generate(..))")
    public Object image(ProceedingJoinPoint call){
        TurnExecutionContext turn=TurnExecutionContext.get();
        boolean references=turn!=null && Boolean.TRUE.equals(turn.get("usage.hasReferences"));
        return usage.execute(references?UsageAction.REFERENCE_TO_IMAGE:UsageAction.TEXT_TO_IMAGE,()->proceed(call));
    }

    /**
     * TokenHub reference generation (Stage G4.4/G4.6) is a separately budgeted paid call. The
     * orchestration holds the turn's REFERENCE_TO_IMAGE reservation, and this pointcut is the last
     * in-process gate so that no reference image byte can reach the vendor without one, whatever the
     * caller. A reservation already owned by the turn is reused (never charged twice).
     */
    @Around("execution(public * com.zzp.aiagent.api.tokenhub.TokenHubHyImageProvider.generate(..))")
    public Object referenceImage(ProceedingJoinPoint call){return usage.execute(UsageAction.REFERENCE_TO_IMAGE,()->proceed(call));}

    @Around("execution(public * com.zzp.aiagent.manager.PgVectorIndexService.search(..))")
    public Object semanticSearch(ProceedingJoinPoint call){return usage.execute(UsageAction.GALLERY_SEMANTIC_SEARCH,()->proceed(call));}

    /**
     * Index/reindex embeddings are paid provider calls too: the vector store embeds the document
     * text through the Zhipu embedding model. They belong to the IMAGE_ANALYSIS indexing stage
     * (never to the query action), so the analyze flow and reindex share one reservation instead of
     * paying twice, and an unbilled embedding can never be issued.
     */
    @Around("execution(public * com.zzp.aiagent.manager.PgVectorIndexService.upsertPictureVector(..))")
    public Object pictureIndexEmbedding(ProceedingJoinPoint call){return usage.executeIndexEmbedding(()->proceed(call));}

    private static Object proceed(ProceedingJoinPoint call){
        try{return call.proceed();}
        catch(RuntimeException | Error failure){throw failure;}
        catch(Throwable failure){throw new RuntimeException(failure);}
    }
}
