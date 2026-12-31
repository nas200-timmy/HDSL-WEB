/*
 * HDSL-web — tests for SSH host cards, history redaction and persistent shell lifecycle.
 */
package org.jackhuang.hmcl.web.ssh;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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

        // Interactive read must not swallow trailer lines; send supplies the input cleanly.
        JsonObject waiting = new com.google.gson.JsonParser().parseString(mgr.exec(sessionId, "read -p 'Prompt: ' V; echo GOT=$V", 700)).getAsJsonObject();
        assertEquals("still_running", waiting.get("status").getAsString(), waiting::toString);
        mgr.send(sessionId, "InteractiveOk");
        JsonObject readRes = new com.google.gson.JsonParser().parseString(mgr.read(sessionId, 12000)).getAsJsonObject();
        for (int i = 0; i < 30 && !readRes.get("finished").getAsBoolean(); i++) {
            Thread.sleep(100);
            readRes = new com.google.gson.JsonParser().parseString(mgr.read(sessionId, 12000)).getAsJsonObject();
        }
        assertTrue(readRes.get("finished").getAsBoolean() && readRes.get("output").getAsString().contains("GOT=InteractiveOk"), readRes::toString);

        // Timeout followed by next exec when previous just finished: must NOT drop the new command.
        mgr.exec(sessionId, "sleep 1.2 && echo PREV_OK", 250);
        Thread.sleep(1400);
        JsonObject nextRun = new com.google.gson.JsonParser().parseString(mgr.exec(sessionId, "echo NEXT_COMMAND_EXECUTED", 5000)).getAsJsonObject();
        assertTrue(nextRun.get("output").getAsString().contains("NEXT_COMMAND_EXECUTED"), nextRun::toString);

        // Frequent read() while command runs must not swallow partial END token chunks.
        mgr.exec(sessionId, "echo PART_A; sleep 0.4; echo PART_B_DONE", 250);
        boolean finishedOk = false;
        for (int i = 0; i < 40; i++) {
            Thread.sleep(80);
            JsonObject rd = new com.google.gson.JsonParser().parseString(mgr.read(sessionId, 12000)).getAsJsonObject();
            if (rd.get("finished").getAsBoolean()) { finishedOk = true; assertFalse(rd.get("output").getAsString().contains("__HDSL_END_"), rd::toString); break; }
        }
        assertTrue(finishedOk, "read polling must observe completion token");

        mgr.closeAll();
    }

    @Test
    void outputConsumptionIsIncrementalAndLongOutputHasFullLog() throws Exception {
        SshHostManager mgr = new SshHostManager(dataDir, null);
        mgr.useBackendFactoryForTests(SshHostManagerTest::fakeLocalShellBackend);
        JsonObject req = new JsonObject();
        req.addProperty("host", "10.0.0.99");
        req.addProperty("username", "root");
        req.addProperty("password", "p");
        String sid = mgr.connectFromUser(req).get("id").getAsString();
        JsonObject running = JsonParser.parseString(mgr.exec(sid,
                "printf 'tick-1\\n'; sleep 0.8; printf 'tick-2\\n'", 150)).getAsJsonObject();
        assertEquals("still_running", running.get("status").getAsString());
        StringBuilder seen = new StringBuilder(running.get("output").getAsString());
        JsonObject done = null;
        for (int i = 0; i < 40; i++) {
            Thread.sleep(80);
            JsonObject next = JsonParser.parseString(mgr.read(sid, 12000)).getAsJsonObject();
            seen.append(next.get("output").getAsString());
            if (next.get("finished").getAsBoolean()) { done = next; break; }
        }
        assertNotNull(done, "timed-out command must complete through read");
        assertEquals(1, count(seen.toString(), "tick-1"), seen::toString);
        assertEquals(1, count(seen.toString(), "tick-2"), seen::toString);
        assertFalse(seen.toString().contains("__HDSL_END_"), seen::toString);

        JsonObject large = JsonParser.parseString(mgr.exec(sid,
                "printf 'BEGIN_'; head -c 30000 /dev/zero | tr '\\0' A; printf '_END\\n'", 10000)).getAsJsonObject();
        assertTrue(large.get("truncated").getAsBoolean(), large::toString);
        assertTrue(large.has("outputFile"), large::toString);
        String full = Files.readString(Path.of(large.get("outputFile").getAsString()));
        assertTrue(full.startsWith("BEGIN_A"));
        assertTrue(full.endsWith("_END"));
        assertTrue(full.length() >= 30000);
        mgr.closeAll();
    }

    private static int count(String text, String needle) {
        int n = 0, p = 0;
        while ((p = text.indexOf(needle, p)) >= 0) { n++; p += needle.length(); }
        return n;
    }

    @Test
    void windowsInteractiveBatchUsesConsoleForSetP() {
        String script = SshHostManager.windowsInteractiveScript("set /p answer=Input:\r\necho GOT:%answer%");
        assertTrue(script.contains("set /p answer=Input:<CON"), script);
        assertTrue(script.contains("echo GOT:%answer%"), script);
        String already = SshHostManager.windowsInteractiveScript("set /p answer=Input:<CON");
        assertEquals(1, already.split("<CON", -1).length - 1, already);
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
    void cardOwnershipAndCrossSessionLockingFollowOwnerRules() throws Exception {
        SshHostManager mgr = new SshHostManager(dataDir, null);
        mgr.useBackendFactoryForTests(SshHostManagerTest::fakeLocalShellBackend);

        JsonObject humanReq = new JsonObject();
        humanReq.addProperty("host", "10.20.0.1");
        humanReq.addProperty("username", "root");
        humanReq.addProperty("password", "p1");
        String humanCard = mgr.connectFromUser(humanReq).get("id").getAsString();

        JsonObject agentArgs = new JsonObject();
        agentArgs.addProperty("host", "10.20.0.2");
        agentArgs.addProperty("username", "admin");
        agentArgs.addProperty("password", "p2");
        String agentCardA = com.google.gson.JsonParser.parseString(mgr.connectForModel(agentArgs, "chat-A"))
                .getAsJsonObject().get("sessionId").getAsString();

        // 人手动连的卡：所有会话 list 可见可用；模型代连的卡：只对发起对话可见。
        String listA = mgr.listForModel("chat-A");
        String listB = mgr.listForModel("chat-B");
        assertTrue(listA.contains(humanCard) && listA.contains(agentCardA), listA);
        assertTrue(listB.contains(humanCard), listB);
        assertFalse(listB.contains(agentCardA), "B 对话 list 不应看到 A 对话代连的卡: " + listB);

        // B 硬拿 A 的 sessionId 也不能执行。
        assertTrue(mgr.exec(agentCardA, "pwd", 2000, "chat-B").contains("session_not_found"));
        assertTrue(mgr.exec(humanCard, "echo HI", 5000, "chat-B").contains("\"exitCode\"") || mgr.exec(humanCard, "echo HI", 5000, "chat-B").contains("exitCode"));

        // 跨会话联锁：A 在共享人卡上跑长命令期间，B 的 exec/read/send/interrupt 全部返回 ssh_busy 说明；
        // A 命令结束后锁释放，B 可以正常使用。
        final java.util.concurrent.CompletableFuture<String> runningA = new java.util.concurrent.CompletableFuture<>();
        Thread worker = new Thread(() -> {
            try { runningA.complete(mgr.exec(humanCard, "sleep 2", 15000, "chat-A")); }
            catch (Throwable t) { runningA.completeExceptionally(t); }
        });
        worker.start();
        boolean aRunning = false;
        long readyDeadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < readyDeadline) {
            if (mgr.describeCard(humanCard).contains("sleep 2")) { aRunning = true; break; }
            Thread.sleep(30);
        }
        assertTrue(aRunning, "前置条件：A 的前台命令已进入执行状态");
        String bExec = mgr.exec(humanCard, "echo SHOULD_BLOCK", 1000, "chat-B");
        assertTrue(bExec.contains("ssh_busy") && bExec.contains("当前有其它会话正在操作"), bExec);
        assertTrue(mgr.read(humanCard, 12000, "chat-B").contains("ssh_busy"), "B 不能在 A 执行时抢读缓冲区");
        assertTrue(mgr.send(humanCard, "x", "chat-B").contains("ssh_busy"));
        assertTrue(mgr.interrupt(humanCard, "chat-B").contains("ssh_busy"));

        assertTrue(runningA.get(10, java.util.concurrent.TimeUnit.SECONDS).contains("\"exitCode\""));
        String afterFree = mgr.exec(humanCard, "echo AFTER_FREE_OK", 5000, "chat-B");
        assertTrue(afterFree.contains("AFTER_FREE_OK"), afterFree);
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
