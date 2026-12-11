package com.zzp.aiagent.agent.task;

import com.zzp.aiagent.model.dto.chat.ChatRequest;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TaskPlannerTest {

    private final TaskPlanner planner = new TaskPlanner();

    @Test
    void autoModeRecognizesCommonImageSearchPhrasing() {
        TaskPlan plan = planner.plan(request("帮我搜索几张赛博朋克歌手的照片", null, null), "turn-search");
        assertThat(plan.taskType()).isEqualTo(TaskType.WEB_IMAGE_SEARCH);
        assertThat(plan.steps()).extracting(TaskStep::toolName).contains("pexelsSearchPhotos");
    }

    @Test
    void autoModeTreatsReferenceModificationAsCreativeWorkflow() {
        TaskPlan plan = planner.plan(request("基于这张图片继续修改：加一些雪", null, List.of(9L)), "turn-edit");
        assertThat(plan.taskType()).isEqualTo(TaskType.CREATIVE_WORKFLOW);
        assertThat(plan.steps()).extracting(TaskStep::toolName).contains("generateImage");
    }

    @Test
    void selectedReferenceIsValidImageAnalysisInput() {
        TaskPlan plan = planner.plan(request("帮我分析当前图片", ChatRequest.MODE_IMAGE_ANALYSIS, List.of(9L)), "turn-analysis");
        assertThat(plan.taskType()).isEqualTo(TaskType.IMAGE_ANALYSIS);
    }

    @Test
    void explicitGallerySourceWinsOverGenericPhotoAndAssetWords() {
        for (String message : List.of(
                "在我的图库里找几张冬日照片素材",
                "从本地图片中搜索几张海报参考图",
                "在我保存的素材里找图片",
                "看看已上传的照片里有没有雪景")) {
            TaskPlan plan = planner.plan(request(message, null, null), "turn-gallery");
            assertThat(plan.taskType()).as(message).isEqualTo(TaskType.GALLERY_SEARCH);
            assertThat(plan.steps()).as(message).extracting(TaskStep::toolName)
                    .containsExactly("searchGallery");
        }
    }

    @Test
    void rejectedGallerySourceDoesNotOverrideExplicitNetworkSearch() {
        for (String message : List.of(
                "不要从图库找，去 Pexels 搜几张照片",
                "不用本地图片，帮我搜索网络素材",
                "不是图库，去网上找图",
                "图库不要，去网上搜索照片")) {
            TaskPlan plan = planner.plan(request(message, null, null), "turn-web");
            assertThat(plan.taskType()).as(message).isEqualTo(TaskType.WEB_IMAGE_SEARCH);
        }
    }

    private static ChatRequest request(String message, String mode, List<Long> references) {
        return new ChatRequest(message, null, null, null, null, mode, references,
                true, "overall", null, true);
    }
}
