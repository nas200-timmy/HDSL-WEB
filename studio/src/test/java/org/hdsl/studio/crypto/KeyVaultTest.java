package org.hdsl.studio.crypto;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KeyVaultTest {

    @TempDir
    Path dir;

    @Test
    void sealOpenRoundTrip() throws Exception {
        KeyVault vault = new KeyVault(dir);
        String sealed = vault.seal("sk-live-abcdef123456");
        assertNotEquals("sk-live-abcdef123456", sealed);
        // same plaintext seals differently each time (random IV)
        assertNotEquals(sealed, vault.seal("sk-live-abcdef123456"));
        assertEquals("sk-live-abcdef123456", vault.open(sealed));
    }

    @Test
    void masterKeyPersistsAcrossRestarts() throws Exception {
        KeyVault first = new KeyVault(dir);
        String sealed = first.seal("sk-persist");
        KeyVault second = new KeyVault(dir); // new instance, same data dir
        assertEquals("sk-persist", second.open(sealed));
    }

    @Test
    void tailShowsOnlyLastFour() {
        assertEquals("…3456", KeyVault.tail("sk-live-abcdef123456"));
        assertEquals("…", KeyVault.tail("abc"));
    }
}
