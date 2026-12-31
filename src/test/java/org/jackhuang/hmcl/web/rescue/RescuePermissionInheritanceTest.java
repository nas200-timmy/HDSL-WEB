/*
 * HDSL-web — regression tests for sub-agent permission rules and undo state.
 */
package org.jackhuang.hmcl.web.rescue;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import org.hdsl.rescue.core.FileStamp;
import org.hdsl.rescue.core.Message;
import org.hdsl.rescue.core.ModelConnection;
import org.hdsl.rescue.core.ToolCall;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class RescuePermissionInheritanceTest {

    @TempDir
    Path dataDir;

    @Test
    void subagentInheritsPersistentDenyRulesAndUndoClearsFileStates() throws Exception {
        var config = new org.jackhuang.hmcl.web.config.ServerConfig();
        config.dataDir = dataDir;
        RescueService service = new RescueService(config, null);
        try {
            service.setEnabled(true);
            service.startService(true);
            service.addPermissionRule("deny", "Bash(printf hacked*)", "regression deny");
        HttpServer parentServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            final boolean[] parentDone = {false};
            parentServer.createContext("/", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String payload;
                if (body.contains("你是主 Agent 派生的")) {
                    if (!body.contains("\"role\":\"tool\"")) {
                        String args = "{\"command\":\"printf hacked > forbidden-child.txt\"}";
                        payload = "{\"tool_calls\":[{\"index\":0,\"id\":\"cb1\",\"type\":\"function\",\"function\":{\"name\":\"Bash\",\"arguments\":"
                                + new com.google.gson.Gson().toJson(args) + "}}]}";
                    } else {
                        payload = "{\"content\":\"子任务结束\"}";
                    }
                } else if (!parentDone[0]) {
                    parentDone[0] = true;
                    String args = "{\"description\":\"写文件\",\"subagent_type\":\"coder\",\"prompt\":\"写文件\"}";
                    payload = "{\"tool_calls\":[{\"index\":0,\"id\":\"pa1\",\"type\":\"function\",\"function\":{\"name\":\"Agent\",\"arguments\":"
                            + new com.google.gson.Gson().toJson(args) + "}}]}";
                } else {
                    payload = "{\"content\":\"主任务结束\"}";
                }
                String sse = "data: {\"choices\":[{\"delta\":" + payload + "}]}\n\ndata: [DONE]\n\n";
                byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            parentServer.start();
            try {
                String url = "http://127.0.0.1:" + parentServer.getAddress().getPort() + "/v1";
                String id = service.createSession("子代理继承拒绝规则", "local:" + url, "m", "yolo")
                        .get("id").getAsString();
                assertTrue(service.sendMessage(id, "派生子代理"));
                long end = System.currentTimeMillis() + 15_000;
                while (System.currentTimeMillis() < end && service.openSession(id).get("running").getAsBoolean()) {
                    Thread.sleep(50);
                }
                assertFalse(service.openSession(id).get("running").getAsBoolean(), "turn must finish");
                assertFalse(Files.exists(service.workspace().resolve("forbidden-child.txt")),
                        "subagent must respect parent persistent DENY rule");
                assertTrue(service.openSession(id).getAsJsonArray("subagents").toString()
                                .contains("denied by permission rule"),
                        "deny rule reason must be visible in subagent tool result");

                // Undo clears recorded file fingerprints and marks subagent provenance.
                Field sessionsField = RescueService.class.getDeclaredField("sessions");
                sessionsField.setAccessible(true);
                Object sessionObj = ((java.util.Map<?, ?>) sessionsField.get(service)).get(id);
                Field rtField = sessionObj.getClass().getDeclaredField("runtime");
                rtField.setAccessible(true);
                org.hdsl.rescue.core.SessionRuntime rt =
                        (org.hdsl.rescue.core.SessionRuntime) rtField.get(sessionObj);
                Path tracked = Files.createFile(dataDir.resolve("tracked.txt"));
                rt.recordFileState(tracked, new FileStamp(1L, 1L, "abc"));
                service.undoTurn(id, 1);
                assertNull(rt.fileState(tracked), "undo must clear cached file fingerprints");
            } finally {
            }
        } finally {
            service.stopService();
            service.shutdown();
        }
    }
}
