package org.hdsl.studio.auth;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Login throttling per source address (docs/studio.md §1.2): 15 failures within
 * 5 minutes locks the address for 10 minutes. The check runs before PBKDF2 so a
 * flood cannot even buy password hashes.
 */
public final class LoginRateLimit {

    private static final int MAX_FAILURES = 15;
    private static final long WINDOW_MS = 5 * 60_000;
    private static final long LOCK_MS = 10 * 60_000;

    private static final class Entry {
        long windowStart;
        int failures;
        long lockedUntil;
    }

    private final ConcurrentHashMap<String, Entry> byAddress = new ConcurrentHashMap<>();

    /** @return remaining lock milliseconds, 0 when the address may try. */
    public long lockedFor(String address) {
        Entry e = byAddress.get(address);
        if (e == null) return 0;
        long left = e.lockedUntil - System.currentTimeMillis();
        return Math.max(left, 0);
    }

    public void onFailure(String address) {
        long now = System.currentTimeMillis();
        byAddress.compute(address, (k, e) -> {
            if (e == null || now - e.windowStart > WINDOW_MS) {
                e = new Entry();
                e.windowStart = now;
            }
            e.failures++;
            if (e.failures >= MAX_FAILURES) {
                e.lockedUntil = now + LOCK_MS;
                e.failures = 0;
                e.windowStart = now;
            }
            return e;
        });
        sweep(now);
    }

    public void onSuccess(String address) {
        byAddress.remove(address);
    }

    private void sweep(long now) {
        if (byAddress.size() < 1024) return;
        Iterator<Map.Entry<String, Entry>> it = byAddress.entrySet().iterator();
        while (it.hasNext()) {
            Entry e = it.next().getValue();
            if (e.lockedUntil < now && now - e.windowStart > WINDOW_MS) it.remove();
        }
    }
}
