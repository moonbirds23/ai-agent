package com.zzp.aiagent.agent.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Baseline writes are opt-in. A normal test run can never update committed expectations.
 */
public final class AgentEvalBaselineStore {

    public static final String UPDATE_PROPERTY = "agent.eval.updateBaseline";

    private AgentEvalBaselineStore() {
    }

    public static void write(Path target, AgentEvalReport report) throws IOException {
        if (!Boolean.parseBoolean(System.getProperty(UPDATE_PROPERTY, "false"))) {
            throw new IllegalStateException(
                    "Baseline update denied; set -D" + UPDATE_PROPERTY + "=true explicitly");
        }
        new ObjectMapper()
                .enable(SerializationFeature.INDENT_OUTPUT)
                .writeValue(target.toFile(), report);
    }
}
