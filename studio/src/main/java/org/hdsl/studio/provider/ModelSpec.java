package org.hdsl.studio.provider;

import com.google.gson.JsonObject;
import org.jetbrains.annotations.Nullable;

/**
 * One model offered by a provider (docs/studio.md §4.1). `inputSchema` drives
 * the generated form — the UI never hardcodes a model's parameters.
 */
public record ModelSpec(
        String id,
        String version,
        JsonObject inputSchema,
        JsonObject outputSchema,
        Pricing pricing,
        boolean supportsChinesePrompt,
        boolean chineseTextRender,
        @Nullable Long deprecatedAt) {

    /** Cents per billable unit; `unit` names what is billed (image/second/token). */
    public record Pricing(long unitCents, String unit) {}
}
