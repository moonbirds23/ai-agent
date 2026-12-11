package com.zzp.aiagent.tool;

import com.zzp.aiagent.agent.executor.AgentInput;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.tool.annotation.Tool;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SearchPreviewPolicyTest {

    @Test
    void bulkSearchImportMethodsAreNotExposedToTheModel() throws Exception {
        Method bingBulkImport = WebSearchTools.class.getMethod(
                "searchAndDownload", String.class, Integer.class,
                org.springframework.ai.chat.model.ToolContext.class);
        Method pexelsBulkImport = PexelsSearchTools.class.getMethod(
                "pexelsSearchAndImport", String.class, Integer.class, String.class,
                String.class, String.class, org.springframework.ai.chat.model.ToolContext.class);

        assertThat(bingBulkImport.getAnnotation(Tool.class)).isNull();
        assertThat(pexelsBulkImport.getAnnotation(Tool.class)).isNull();
    }

    @Test
    void shortRegenerationInstructionKeepsThePreviousConcreteRequest() {
        AgentInput input = AgentInput.of(
                "重新生成",
                "",
                List.of(new UserMessage("生成一张C罗身穿皇马球衣的写实照片")),
                null,
                Map.of(),
                "chat-1",
                null);

        assertThat(BackendToolExecutor.generationPromptSource(input))
                .contains("C罗身穿皇马球衣")
                .contains("重新生成")
                .contains("Preserve the original subject");
    }
}
