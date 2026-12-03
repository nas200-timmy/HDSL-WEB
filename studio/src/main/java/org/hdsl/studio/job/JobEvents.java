package org.hdsl.studio.job;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * In-process pub/sub for job updates; the SSE endpoint subscribes here
 * (docs/studio.md §6 `/api/jobs/{id}/events`). Topics: a job id, or the global
 * "jobs" topic the queue view listens on.
 */
public final class JobEvents {

    private final Map<String, List<Consumer<String>>> listeners = new ConcurrentHashMap<>();

    public AutoCloseable subscribe(String topic, Consumer<String> listener) {
        listeners.computeIfAbsent(topic, k -> new CopyOnWriteArrayList<>()).add(listener);
        return () -> {
            List<Consumer<String>> l = listeners.get(topic);
            if (l != null) l.remove(listener);
        };
    }

    public void publish(String topic, String json) {
        List<Consumer<String>> l = listeners.get(topic);
        if (l != null) for (Consumer<String> c : l) c.accept(json);
    }
}
