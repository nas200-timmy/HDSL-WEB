package org.hdsl.studio.provider;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.hdsl.studio.provider.placeholder.PlaceholderProvider;
import org.jetbrains.annotations.Nullable;

/** All providers, keyed by id. Placeholder is always present and needs no key. */
public final class ProviderRegistry {

    private final Map<String, MediaProvider> providers = new LinkedHashMap<>();

    public ProviderRegistry() {
        register(new PlaceholderProvider());
    }

    public void register(MediaProvider p) {
        providers.put(p.id(), p);
    }

    public @Nullable MediaProvider get(String id) {
        return providers.get(id);
    }

    public List<MediaProvider> all() {
        return List.copyOf(providers.values());
    }

    /** Providers with at least one usable key (or keyless placeholder). */
    public boolean isConfigured(String id, ProviderKeys keys) {
        if ("placeholder".equals(id)) return true;
        try {
            return keys.resolve(id) != null;
        } catch (Exception e) {
            return false;
        }
    }
}
