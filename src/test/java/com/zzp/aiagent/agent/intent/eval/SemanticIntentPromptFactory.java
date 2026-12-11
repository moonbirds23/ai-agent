package com.zzp.aiagent.agent.intent.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.converter.BeanOutputConverter;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

final class SemanticIntentPromptFactory {

    static final String PROMPT_RESOURCE =
            "semantic-intent-eval/v1/system-prompt.txt";
    private final ObjectMapper mapper = new ObjectMapper();
    private final String baseSystemPrompt;

    SemanticIntentPromptFactory() throws IOException {
        try (InputStream input = getClass().getClassLoader()
                .getResourceAsStream(PROMPT_RESOURCE)) {
            if (input == null) {
                throw new IOException("Prompt not found: " + PROMPT_RESOURCE);
            }
            baseSystemPrompt = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    String systemPrompt(BeanOutputConverter<?> converter) {
        return baseSystemPrompt + "\n\nOUTPUT FORMAT\n" + converter.getFormat();
    }

    String userPrompt(SemanticIntentEvalCase evalCase) throws IOException {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("requestFields", evalCase.input().requestFields());
        envelope.put("currentMessage", evalCase.input().currentMessage());
        return "Parse this single-turn request envelope:\n"
                + mapper.writerWithDefaultPrettyPrinter().writeValueAsString(envelope);
    }

    String promptHash(BeanOutputConverter<?> converter) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(systemPrompt(converter).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to hash semantic prompt", e);
        }
    }
}
