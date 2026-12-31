package org.jackhuang.hmcl.web.ssh;

import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import static org.junit.jupiter.api.Assertions.*;

class JschSshBackendKeyCheckTest {
    private static byte[] openSshKeyWithCipher(String cipher) {
        byte[] magic = "openssh-key-v1\0".getBytes(StandardCharsets.US_ASCII);
        byte[] c = cipher.getBytes(StandardCharsets.US_ASCII);
        byte[] rest = new byte[]{0,0,0,4,'n','o','n','e', 0,0,0,0};
        byte[] raw = new byte[magic.length + 4 + c.length + rest.length];
        System.arraycopy(magic, 0, raw, 0, magic.length);
        int pos = magic.length;
        raw[pos+3] = (byte)(c.length & 0xff);
        raw[pos+2] = (byte)((c.length >> 8) & 0xff);
        System.arraycopy(c, 0, raw, pos + 4, c.length);
        System.arraycopy(rest, 0, raw, pos + 4 + c.length, rest.length);
        String b64 = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(raw);
        return ("-----BEGIN OPENSSH PRIVATE KEY-----\n" + b64 + "\n-----END OPENSSH PRIVATE KEY-----\n").getBytes(StandardCharsets.US_ASCII);
    }

    @Test
    void detectsPassphraseProtectedOpenSshKey() {
        assertTrue(JschSshBackend.isEncryptedOpenSshKey(openSshKeyWithCipher("aes256-ctr")));
        assertFalse(JschSshBackend.isEncryptedOpenSshKey(openSshKeyWithCipher("none")));
        assertFalse(JschSshBackend.isEncryptedOpenSshKey("not a key".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void detectsLocalSampleKeyIsEncryptedWithoutReadingSecret() throws Exception {
        Path p = Path.of("/home/hdsl/mc/nas200");
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isRegularFile(p));
        assertTrue(JschSshBackend.isEncryptedOpenSshKey(Files.readAllBytes(p)));
    }
}
