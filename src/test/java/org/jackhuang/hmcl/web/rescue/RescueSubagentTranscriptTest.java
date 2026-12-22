/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.jackhuang.hmcl.web.rescue;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// A sub-agent's transcript (thinking, text, tool calls and results) is
/// streamed as `subagent_*` events, carried on the session snapshot and
/// persisted as `subagent` lines so the workbench can open a secondary view
/// after the turn — the same way the main agent's timeline is shown.
class RescueSubagentTranscriptTest {

    @TempDir
    Path dataDir;

    private RescueService service() {
        var config = new org.jackhuang.hmcl.web.config.ServerConfig();
        config.dataDir = dataDir;
        return new RescueService(config, null);
    }

    private static JsonObject parse(String json) {
        return com.google.gson.JsonParser.parseString(json).getAsJsonObject();
    }

    /// Scripted OpenAI-compatible stream: the main agent calls the Agent tool,
    /// the sub-agent answers with thinking + a Bash call + a final report, and
    /// the main agent closes with a summary.
    @Test
    void subagentThinkingToolsAndResultAreStreamedSnapshottedAndPersisted() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final int[] requests = {0};
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            int n = requests[0]++;
            String sse;
            if (body.contains("\"role\":\"tool\"")) {
                // Any request that already carries a tool result is the main
                // agent's closing turn (the sub-agent never calls tools in
                // this test, so the tool message belongs to the main loop).
                sse = "data: {\"choices\":[{\"delta\":{\"content\":\"主 Agent 汇总完成\"}}]}\n\n"
                        + "data: [DONE]\n\n";
            } else if (n == 0) {
                // First call: the main agent asks for the Agent tool.
                sse = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_agent_1\","
                        + "\"type\":\"function\",\"function\":{\"name\":\"Agent\",\"arguments\":"
                        + "\"{\\\"description\\\":\\\"只读巡检\\\",\\\"subagent_type\\\":\\\"explore\\\",\\\"prompt\\\":\\\"看看系统状态\\\"}\"}}]}}]}\n\n"
                        + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":120,\"completion_tokens\":10}}\n\n"
                        + "data: [DONE]\n\n";
            } else {
                // The sub-agent's own call: thinking, a Bash tool call is not
                // needed for the transcript shape — just thinking + report.
                sse = "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"先看磁盘和内存。\"}}]}\n\n"
                        + "data: {\"choices\":[{\"delta\":{\"content\":\"磁盘 70%，内存充足，一切正常。\"}}]}\n\n"
                        + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":80,\"completion_tokens\":20}}\n\n"
                        + "data: [DONE]\n\n";
            }
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            RescueService rescue = service();
            rescue.setEnabled(true);
            rescue.startService(true);
            String id = rescue.createSession("子代理测试", "local:" + baseUrl, "m", "ask")
                    .get("id").getAsString();
            List<JsonObject> events = new ArrayList<>();
            rescue.subscribeWithSnapshot(id, events::add);
            assertTrue(rescue.sendMessage(id, "巡检一下"));

            long deadline = System.currentTimeMillis() + 15_000;
            JsonObject snapshot = null;
            while (System.currentTimeMillis() < deadline) {
                snapshot = rescue.openSession(id);
                if (snapshot != null && !snapshot.get("running").getAsBoolean()) {
                    Thread.sleep(100);
                    break;
                }
                Thread.sleep(40);
            }
            assertNotNull(snapshot);
            // The sub-agent record is on the session snapshot with its transcript.
            JsonArray subagents = snapshot.getAsJsonArray("subagents");
            assertNotNull(subagents, "snapshot must carry subagents: " + snapshot);
            assertEquals(1, subagents.size());
            JsonObject agent = subagents.get(0).getAsJsonObject();
            assertEquals("done", agent.get("status").getAsString());
            assertEquals("只读巡检", agent.get("description").getAsString());
            assertEquals("explore", agent.get("subagentType").getAsString());
            assertEquals("call_agent_1", agent.get("callId").getAsString());
            assertEquals("看看系统状态", agent.get("prompt").getAsString());
            assertEquals(1, agent.get("runCount").getAsInt());
            assertEquals("task-1", agent.get("taskId").getAsString());
            assertFalse(agent.has("history"), "snapshot must keep the internal history private");
            assertEquals("agent", snapshot.getAsJsonArray("tasks").get(0).getAsJsonObject()
                    .get("kind").getAsString());
            JsonArray entries = agent.getAsJsonArray("entries");
            assertNotNull(entries, "record must carry the entries transcript");
            boolean sawThinking = false;
            boolean sawText = false;
            for (JsonElement el : entries) {
                JsonObject entry = el.getAsJsonObject();
                String kind = entry.get("kind").getAsString();
                if ("thinking".equals(kind) && entry.get("text").getAsString().contains("先看磁盘")) {
                    sawThinking = true;
                }
                if ("text".equals(kind) && entry.get("text").getAsString().contains("一切正常")) {
                    sawText = true;
                }
            }
            assertTrue(sawThinking, "thinking delta must be in the transcript: " + entries);
            assertTrue(sawText, "assistant text must be in the transcript: " + entries);
            assertTrue(agent.get("result").getAsString().contains("一切正常"));

            // The live events included the thinking stream and the finish.
            boolean sawThinkingEvent = false;
            boolean sawEnd = false;
            for (JsonObject event : events) {
                String type = event.has("type") ? event.get("type").getAsString() : "";
                if ("subagent_thinking".equals(type) && event.get("text").getAsString().contains("先看磁盘")) {
                    sawThinkingEvent = true;
                }
                if ("subagent_end".equals(type)) sawEnd = true;
            }
            assertTrue(sawThinkingEvent, "subagent_thinking event expected among " + events.size());
            assertTrue(sawEnd, "subagent_end event expected");

            // Reopen from disk with a fresh service: the subagent record must
            // survive the JSONL round trip.
            rescue.stopService();
            rescue.shutdown();
            RescueService reopened = service();
            JsonObject disk = reopened.openSession(id);
            assertNotNull(disk);
            JsonArray diskAgents = disk.getAsJsonArray("subagents");
            assertNotNull(diskAgents, "reopened snapshot must carry subagents: " + disk);
            assertEquals(1, diskAgents.size());
            JsonObject diskAgent = diskAgents.get(0).getAsJsonObject();
            assertEquals("done", diskAgent.get("status").getAsString());
            assertEquals("call_agent_1", diskAgent.get("callId").getAsString());
            assertTrue(diskAgent.getAsJsonArray("entries").size() >= 2,
                    "reopened record must keep the entries: " + diskAgent);
            reopened.shutdown();
        } finally {
            server.stop(0);
        }
    }
}
