/*
 * HDSL-web — tests for SSH host cards, history redaction and persistent shell lifecycle.
 */
package org.jackhuang.hmcl.web.ssh;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class SshHostManagerTest {

    @TempDir
    Path dataDir;

    private static SshBackend fakeLocalShellBackend() {
        return new SshBackend() {
            @Override public String id() { return "java"; }
            @Override public Connection connect(Credentials creds, int timeoutMillis) throws Exception {
                Process p = new ProcessBuilder("python3", "-c", "import pty; pty.spawn([\"/bin/sh\"])").redirectErrorStream(true).start();
                return new Connection() {
                    @Override public InputStream input() { return p.getInputStream(); }
                    @Override public OutputStream output() { return p.getOutputStream(); }
                    @Override public boolean isAlive() { return p.isAlive(); }
                    @Override public void close() { p.destroy(); }
                };
            }
        };
    }

    @Test
    void persistentSessionKeepsCwdAndHistoryNeverStoresPasswords() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        SshHostManager mgr = new SshHostManager(dataDir, ev -> events.add(ev.get("type").getAsString()));
        mgr.useBackendFactoryForTests(SshHostManagerTest::fakeLocalShellBackend);

        JsonObject req = new JsonObject();
        req.addProperty("host", "10.0.0.99");
        req.addProperty("port", 22);
        req.addProperty("username", "root");
        req.addProperty("authType", "password");
        req.addProperty("password", "super-secret-pass-123");
        JsonObject card = mgr.connectFromUser(req);
        assertNotNull(card.get("connected"), card.toString());
        assertTrue(card.get("connected").getAsBoolean(), card.toString());
        String sessionId = card.get("id").getAsString();
        assertTrue(events.contains("ssh_card_changed"), "card added must broadcast an event for UI success effect");

        // cwd persists across separate exec calls on the same card
        Files.createDirectory(dataDir.resolve("workdirA"));
        JsonObject r1 = new com.google.gson.JsonParser().parseString(mgr.exec(sessionId, "cd " + dataDir.resolve("workdirA") + " && pwd", 5000)).getAsJsonObject();
        assertEquals(0, r1.get("exitCode").getAsInt(), r1::toString);
        JsonObject r2 = new com.google.gson.JsonParser().parseString(mgr.exec(sessionId, "pwd", 5000)).getAsJsonObject();
        assertEquals(dataDir.resolve("workdirA").toString(), r2.get("output").getAsString().trim(),
                "second exec must inherit the directory changed by the first: " + r2);

        // History JSON file and list must never contain the password
        String historyRaw = Files.readString(dataDir.resolve("ssh-history.json"));
        assertFalse(historyRaw.contains("super-secret-pass-123"), "history file must never contain password: " + historyRaw);
        assertFalse(mgr.snapshot().toString().contains("super-secret-pass-123"), "snapshot JSON must never contain password");

        // Model connect with secrets returns a card and never persists the secret
        JsonObject mArgs = new JsonObject();
        mArgs.addProperty("host", "10.0.0.100");
        mArgs.addProperty("username", "admin");
        mArgs.addProperty("password", "model-pass-xyz");
        JsonObject mOut = com.google.gson.JsonParser.parseString(mgr.connectForModel(mArgs)).getAsJsonObject();
        assertTrue(mOut.get("connected").getAsBoolean());
        assertTrue(mOut.get("cardVisible").getAsBoolean());
        assertTrue(mOut.has("reportToUser"));
        assertFalse(mOut.toString().contains("model-pass-xyz"));
        assertFalse(Files.readString(dataDir.resolve("ssh-history.json")).contains("model-pass-xyz"));

        // Long-running command times out without killing connection, then interrupt lets shell accept next command.
        String slowRes = mgr.exec(sessionId, "sleep 20", 800);
        assertTrue(slowRes.contains("still_running") || slowRes.contains("stillRunning"), slowRes);
        mgr.interrupt(sessionId);
        Thread.sleep(400);
        JsonObject afterInt = new com.google.gson.JsonParser().parseString(mgr.exec(sessionId, "echo AFTER_INTERRUPT_OK", 5000)).getAsJsonObject();
        assertTrue(afterInt.toString().contains("AFTER_INTERRUPT_OK"), afterInt::toString);

        mgr.closeAll();
    }

    @Test
    void userStopDisconnectsImmediatelyAndModelCannotReconnectOldCard() throws Exception {
        SshHostManager mgr = new SshHostManager(dataDir, null);
        mgr.useBackendFactoryForTests(SshHostManagerTest::fakeLocalShellBackend);
        JsonObject req = new JsonObject();
        req.addProperty("host", "10.1.1.1");
        req.addProperty("username", "root");
        req.addProperty("password", "p");
        String sid = mgr.connectFromUser(req).get("id").getAsString();

        JsonObject stopped = mgr.stopByUser(sid);
        assertEquals("closed_by_user", stopped.get("state").getAsString());
        assertFalse(stopped.get("connected").getAsBoolean());

        String after = mgr.exec(sid, "echo should-not-run", 2000);
        assertTrue(after.contains("disconnected_by_user") || after.contains("disconnected"), after);

        JsonObject mArgs = new JsonObject();
        mArgs.addProperty("sessionId", sid);
        String d = mgr.disconnectByModel(sid, "test");
        assertTrue(d.contains("\"closed\":true") || d.contains("\"closed\": true"), d);
        mgr.closeAll();
    }

    @Test
    void browseDirectoryListsMetadataWithoutReadingFileContents() throws Exception {
        Path sub = Files.createDirectory(dataDir.resolve("keys"));
        Files.writeString(sub.resolve("test_id_key"), "PRIVATE KEY CONTENT MUST NEVER APPEAR");
        SshHostManager mgr = new SshHostManager(dataDir, null);
        JsonObject res = mgr.browseDirectory(sub.toString());
        assertFalse(res.has("error"), res::toString);
        assertTrue(res.getAsJsonArray("entries").size() >= 1);
        assertFalse(res.toString().contains("PRIVATE KEY CONTENT MUST NEVER APPEAR"),
                "folder browser must only return file metadata, never key contents");
    }
}
