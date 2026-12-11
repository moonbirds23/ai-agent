package com.zzp.aiagent.agent.eval;

import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;

import java.util.ArrayList;
import java.util.List;

/**
 * Reads completed Micrometer observations without depending on package-private
 * internals of TestObservationRegistry.
 */
final class AgentEvalObservationCollector
        implements ObservationHandler<Observation.Context> {

    private final List<String> names = new ArrayList<>();
    private final List<String> telemetryValues = new ArrayList<>();

    @Override
    public void onStop(Observation.Context context) {
        names.add(context.getName());
        for (KeyValue keyValue : context.getAllKeyValues()) {
            telemetryValues.add(keyValue.getKey());
            telemetryValues.add(keyValue.getValue());
        }
        if (context.getError() != null) {
            telemetryValues.add(context.getError().getClass().getName());
        }
    }

    @Override
    public boolean supportsContext(Observation.Context context) {
        return true;
    }

    List<String> names() {
        return List.copyOf(names);
    }

    List<String> telemetryValues() {
        return List.copyOf(telemetryValues);
    }
}
