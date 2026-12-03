package org.hdsl.studio.crypto;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * At-rest encryption for provider keys (docs/studio.md §8): a random master key
 * lives at <data>/keys/master.key (0600), values are AES-GCM sealed and stored
 * base64(iv | ciphertext | tag). Keys never leave the process unencrypted —
 * APIs echo back only the tail.
 */
public final class KeyVault {

    private final SecretKeySpec key;

    public KeyVault(Path dataRoot) throws Exception {
        Path dir = dataRoot.resolve("keys");
        Files.createDirectories(dir);
        Path file = dir.resolve("master.key");
        byte[] raw;
        if (Files.exists(file)) {
            raw = Files.readAllBytes(file);
        } else {
            raw = new byte[32];
            new SecureRandom().nextBytes(raw);
            Files.write(file, raw);
            file.toFile().setReadable(false, false);
            file.toFile().setReadable(true, true);
        }
        key = new SecretKeySpec(raw, "AES");
    }

    public String seal(String plaintext) throws Exception {
        byte[] iv = new byte[12];
        new SecureRandom().nextBytes(iv);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
        byte[] sealed = cipher.doFinal(plaintext.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(
                ByteBuffer.allocate(12 + sealed.length).put(iv).put(sealed).array());
    }

    public String open(String sealed) throws Exception {
        byte[] raw = Base64.getDecoder().decode(sealed);
        ByteBuffer buf = ByteBuffer.wrap(raw);
        byte[] iv = new byte[12];
        buf.get(iv);
        byte[] ct = new byte[buf.remaining()];
        buf.get(ct);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
        return new String(cipher.doFinal(ct), java.nio.charset.StandardCharsets.UTF_8);
    }

    /** Only the tail is ever shown (§1.2: 密钥只进不出). */
    public static String tail(String plaintext) {
        return plaintext.length() <= 4 ? "…" : "…" + plaintext.substring(plaintext.length() - 4);
    }
}
