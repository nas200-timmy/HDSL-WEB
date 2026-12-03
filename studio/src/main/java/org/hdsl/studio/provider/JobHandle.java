package org.hdsl.studio.provider;

import java.util.List;
import org.hdsl.studio.job.JobState;
import org.jetbrains.annotations.Nullable;

/** Handle to one in-flight provider-side job (docs/studio.md §4.1). */
public interface JobHandle {

    String externalId();

    MediaProvider.PollResult poll() throws ProviderException;

    default void cancel() {}

    /** Valid once poll() reached DONE. */
    default List<MediaProvider.ArtifactDraft> collect() throws ProviderException {
        throw new IllegalStateException("job not done");
    }
}
