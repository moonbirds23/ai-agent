package com.zzp.aiagent.agent.executor;

import com.zzp.aiagent.agent.task.TaskPlan;
import com.zzp.aiagent.agent.task.TaskStep;
import com.zzp.aiagent.agent.task.TaskType;
import com.zzp.aiagent.agent.task.ToolCapabilityRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class AgentExecutorRouterTest {

    @Test
    void explicitImageAnalysisUsesBackendExecutorInsteadOfSendingMediaToTextModel() {
        SpringAiAutoToolExecutor auto = mock(SpringAiAutoToolExecutor.class);
        ManualReactExecutor manual = mock(ManualReactExecutor.class);
        AgentExecutorRouter router = new AgentExecutorRouter(
                auto, manual, new AgentExecutionProperties("hybrid"), new ToolCapabilityRegistry());
        TaskPlan plan = new TaskPlan(
                "turn-vision", TaskType.IMAGE_ANALYSIS, "分析图片",
                List.of(TaskStep.of("analyze", "分析图片", true, "analyzeImage")),
                true, false, false, Map.of());

        assertThat(router.select(plan)).isSameAs(manual);
    }

    @Test
    void imageGenerationUsesBackendExecutorSoToolEvidenceIsRecorded() {
        SpringAiAutoToolExecutor auto = mock(SpringAiAutoToolExecutor.class);
        ManualReactExecutor manual = mock(ManualReactExecutor.class);
        AgentExecutorRouter router = new AgentExecutorRouter(
                auto, manual, new AgentExecutionProperties("hybrid"), new ToolCapabilityRegistry());
        TaskPlan plan = new TaskPlan(
                "turn-generation", TaskType.IMAGE_GENERATION, "基于参考图继续修改",
                List.of(TaskStep.of("generate", "生成图片", true, "generateImage")),
                true, true, false, Map.of());

        assertThat(router.select(plan)).isSameAs(manual);
    }
}
