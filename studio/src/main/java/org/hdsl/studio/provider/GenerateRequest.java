package org.hdsl.studio.provider;

import com.google.gson.JsonObject;
import java.util.List;
import org.hdsl.studio.provider.MediaProvider.Reference;

/**
 * One generation request. `params` is validated against the model's
 * inputSchema by the provider; references carry roles because a reference is
 * never "just an image" (docs/studio.md §2.3).
 */
public record GenerateRequest(
        Capability capability,
        String model,
        JsonObject params,
        List<Reference> references) {}
