package io.queryforge.backend.rag.chat.service;

import java.util.LinkedHashMap;
import java.util.Map;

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

    private long elapsedMs(long since) {
        return (System.nanoTime() - since) / 1_000_000L;
    }
}
