package org.hdsl.studio.provider;

import com.google.gson.JsonObject;
import java.util.List;
import java.util.Optional;
import org.hdsl.studio.job.JobState;
import org.jetbrains.annotations.Nullable;

/**
 * A media backend (docs/studio.md §4.1). Synchronous providers must still wrap
 * themselves as async: submit returns immediately, poll reports progress.
 */
public interface MediaProvider {

    String id();

    java.util.Set<Capability> capabilities();

    List<ModelSpec> models();

    default @Nullable ModelSpec model(String id) {
        for (ModelSpec m : models()) if (m.id().equals(id)) return m;
        return null;
    }

    /** Pre-generation quote in cents; the UI shows this before any money moves. */
    long estimateCents(GenerateRequest r);

    JobHandle submit(GenerateRequest r) throws ProviderException;

    /** Reattach after a process restart; empty when the provider cannot say. */
    default Optional<JobHandle> reattach(String externalId) {
        return Optional.empty();
    }

    /** A role-tagged reference input (subject/style/motion/camera/audio/first/last). */
    record Reference(String assetId, String role, double weight, int sort) {}

    /** What one poll() reports back. */
    record PollResult(JobState state, double progress, @Nullable Integer queuePosition,
                      @Nullable String errorCode, @Nullable String errorMessage) {}

    /** One finished output, before it lands in the artifact store. */
    record ArtifactDraft(byte[] bytes, String mime, @Nullable String prompt,
                         @Nullable Long seed, JsonObject params) {}
}
