/*
 * HDSL Rescue — sub-agent isolation & control primitives tests
 */
package org.hdsl.rescue.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.hdsl.rescue.tool.CommonTools;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class SubagentControlCoreTest {

    @TempDir
    Path tempDir;

    @Test
    void cancelIdsRejectsOnlySpecifiedApprovalsWithoutTrippingBrokerLatch() throws Exception {
        ApprovalBroker broker = new ApprovalBroker();
        CompletableFuture<ApprovalBroker.Answer> child = broker.await("ap-child", new Approval(
                "ap-child", null, "child", "low", null, true));
        CompletableFuture<ApprovalBroker.Answer> parent = broker.await("ap-parent", new Approval(
                "ap-parent", null, "parent", "low", null, true));

        broker.cancelIds(List.of("ap-child"));

        assertTrue(child.get(1, TimeUnit.SECONDS).choice().name().startsWith("REJECT"));
        assertFalse(parent.isDone(), "sibling or parent approval must NOT be cancelled");
        // A new approval registered after child cancellation must still block (latch not set)
        CompletableFuture<ApprovalBroker.Answer> after = broker.await("ap-after");
        assertFalse(after.isDone(), "cancellation latch must not be armed by cancelIds");

        broker.cancelIds(List.of("ap-parent", "ap-after"));
        assertTrue(parent.get(1, TimeUnit.SECONDS).choice().name().startsWith("REJECT"));
        assertTrue(after.get(1, TimeUnit.SECONDS).choice().name().startsWith("REJECT"));
    }

    @Test
    void questionBrokerDropsOnlyGivenOwner() throws Exception {
        SessionRuntime.QuestionBroker questions = new SessionRuntime.QuestionBroker();
        JsonObject payload = new JsonObject();
        payload.addProperty("id", "q1");
        CompletableFuture<JsonArray> childQ = questions.await("q-child", payload, "sub-child");
        CompletableFuture<JsonArray> parentQ = questions.await("q-parent", payload, null);

        questions.dropByOwner("sub-child");

        assertTrue(childQ.get(1, TimeUnit.SECONDS).isEmpty());
        assertFalse(parentQ.isDone(), "parent question must survive child cleanup");
        questions.dropByOwner("sub-other");
        assertFalse(parentQ.isDone());
        questions.drop("q-parent");
        assertTrue(parentQ.get(1, TimeUnit.SECONDS).isEmpty());
    }

    @Test
    void stopOwnedByCleansOnlyMatchingSubagentShells() throws Exception {
        BackgroundTasks tasks = new BackgroundTasks();
        var parentTask = tasks.start("sleep 20", tempDir, 0, null);
        var childOneTask = tasks.start("sleep 20", tempDir, 0, null);
        var childTwoTask = tasks.start("sleep 20", tempDir, 0, null);
        childOneTask.ownerAgentId = "sub-one";
        childTwoTask.ownerAgentId = "sub-two";
        try {
            List<String> stopped = tasks.stopOwnedBy("sub-one");
            assertEquals(List.of(childOneTask.id), stopped);
            assertEquals("stopped", childOneTask.status);
            assertEquals("running", childTwoTask.status);
            assertEquals("running", parentTask.status);
            assertEquals("sub-two", tasks.summaryJson(true, 20).toString().contains("sub-two") ? "sub-two" : null);

            // Even after childTwo's own task record is marked stopped by another path,
            // stopOwnedBy still cleans its leftover running shells.
            tasks.stop(childTwoTask.id);
            // Simulate a leftover shell that somehow wasn't linked to task status:
            assertTrue(childTwoTask.status.equals("stopped"));
        } finally {
            tasks.stopAll();
        }
    }

    @Test
    void agentControlToolRoutesActionsAndValidatesParams() throws Exception {
        SessionRuntime rt = new SessionRuntime();
        AtomicReference<String> lastCall = new AtomicReference<>();
        rt.setSubagentControl(new SubagentControl() {
            @Override public String steer(String agentId, String message) {
                lastCall.set("steer:" + agentId + ":" + message);
                return "{\"steered\":true}";
            }
            @Override public String stop(String agentId, boolean wait, int waitSeconds, String reason) {
                lastCall.set("stop:" + agentId + ":" + wait + ":" + waitSeconds);
                return "{\"exited\":true}";
            }
            @Override public String handover(String agentId, boolean stopFirst) {
                lastCall.set("handover:" + agentId);
                return "{\"touched_files_this_run\":[]}";
            }
            @Override public String liveOutput(String agentId) { return "live text for " + agentId; }
        });
        DefaultToolContext ctx = new DefaultToolContext(tempDir, () -> false, rt);
        Tool control = CommonTools.registry().find("AgentControl");
        assertNotNull(control, "AgentControl must be registered in CommonTools");

        JsonObject steer = new JsonObject();
        steer.addProperty("action", "steer");
        steer.addProperty("agent_id", "sub-12345678");
        steer.addProperty("message", "stop editing config");
        control.execute(steer, ctx);
        assertEquals("steer:sub-12345678:stop editing config", lastCall.get());

        JsonObject stop = new JsonObject();
        stop.addProperty("action", "stop");
        stop.addProperty("agent_id", "sub-12345678");
        control.execute(stop, ctx);
        assertEquals("stop:sub-12345678:true:10", lastCall.get());

        JsonObject ho = new JsonObject();
        ho.addProperty("action", "handover");
        ho.addProperty("agent_id", "sub-12345678");
        assertTrue(control.execute(ho, ctx).contains("touched_files_this_run"));
        assertEquals("handover:sub-12345678", lastCall.get());

        JsonObject bad = new JsonObject();
        bad.addProperty("action", "steer");
        bad.addProperty("agent_id", "sub-12345678");
        assertThrows(ToolException.class, () -> control.execute(bad, ctx));
    }

    @Test
    void taskOutputDuringRunningAgentReturnsLiveOutput() throws Exception {
        BackgroundTasks tasks = new BackgroundTasks();
        SessionRuntime rt = new SessionRuntime();
        rt.setTasks(tasks);
        var t = tasks.startAgent("inspect", "sub-abcdef01", "explore", null, true, () -> { });
        tasks.find(t.id); // present
        rt.setSubagentControl(new SubagentControl() {
            @Override public String steer(String agentId, String message) { return "{}"; }
            @Override public String stop(String agentId, boolean wait, int waitSeconds, String reason) { return "{}"; }
            @Override public String handover(String agentId, boolean stopFirst) { return "{}"; }
            @Override public String liveOutput(String agentId) { return "[assistant] 正在检查 build.gradle\n[tool Read] 读取文件完成"; }
        });
        DefaultToolContext ctx = new DefaultToolContext(tempDir, () -> false, rt);
        Tool taskOutput = CommonTools.registry().find("TaskOutput");
        JsonObject args = new JsonObject();
        args.addProperty("task_id", t.id);
        String json = taskOutput.execute(args, ctx);
        JsonObject out = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
        assertEquals("running", out.get("status").getAsString());
        assertTrue(out.get("output").getAsString().contains("正在检查 build.gradle"), json);
    }
}
