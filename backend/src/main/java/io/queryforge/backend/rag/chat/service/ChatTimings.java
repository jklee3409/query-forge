package io.queryforge.backend.rag.chat.service;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Collects how long each step of one chat took. Created per request, not a bean. */
final class ChatTimings {

    private final long started = System.nanoTime();
    private final Map<String, Long> latencies = new LinkedHashMap<>();

    void record(String step, long stepStarted) {
        set(step, elapsedMs(stepStarted));
    }

    void set(String step, long latencyMs) {
        latencies.put(step, latencyMs);
    }

    Map<String, Long> finish() {
        set("totalMs", elapsedMs(started));
        return latencies;
    }

    /** Adds the steps that ran to the metrics. Spring already measures the whole request as http.server.requests. */
    void publish(MeterRegistry meterRegistry) {
        latencies.forEach((step, latencyMs) -> {
            if (!"totalMs".equals(step)) {
                Timer.builder("queryforge.chat.step")
                        .description("Time of one step of a chat request")
                        .tag("step", step.replace("Ms", ""))
                        .register(meterRegistry)
                        .record(latencyMs, TimeUnit.MILLISECONDS);
            }
        });
    }

    private long elapsedMs(long since) {
        return (System.nanoTime() - since) / 1_000_000L;
    }
}
