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

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.hdsl.rescue.core.AgentLoop;
import org.hdsl.rescue.core.ApprovalBroker;
import org.hdsl.rescue.core.DefaultToolContext;
import org.hdsl.rescue.core.LoopEvents;
import org.hdsl.rescue.core.Message;
import org.hdsl.rescue.core.ModelClient;
import org.hdsl.rescue.core.ModelConnection;
import org.hdsl.rescue.core.PermissionGate;
import org.hdsl.rescue.core.PermissionMode;
import org.hdsl.rescue.core.SessionRuntime;
import org.hdsl.rescue.core.StreamHandler;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolCall;
import org.hdsl.rescue.tool.CommonTools;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * End-to-end regression test for the production compaction history pipeline:
 * runs a real CompactContext tool round through AgentLoop with a compactor that
 * calls the REAL RescueService.buildCompactedHistory (no mock summary stub),
 * and asserts the second model request never contains the stale "it runs before
 * your next step" tool message and ends with the completion reminder.
 */
class RealCompactionPipelineTest {

    @TempDir
    Path workspace;

    @Test
    void secondModelRequestAfterModelTriggeredCompactionHasCleanTailAndFinalReminder() throws Exception {
        SessionRuntime runtime = new SessionRuntime();
        List<Message> history = new ArrayList<>(List.of(Message.user("你主动压缩一下上下文")));
        runtime.setContextCompactor(request -> {
            // 完全复刻 RescueService.doCompact 找最新真实 user 消息为 keepFrom 的逻辑
            int keepFrom = -1;
            for (int i = history.size() - 1; i >= 0; i--) {
                Message m = history.get(i);
                if (m.role() == Message.Role.USER && !isInjected(m)) {
                    keepFrom = i;
                    break;
                }
            }
            if (keepFrom < 0) keepFrom = Math.max(0, history.size() - 4);
            List<Message> tail = new ArrayList<>(history.subList(keepFrom, history.size()));
            List<Message> rebuilt = invokeProductionBuild(request.handover(), tail);
            synchronized (history) {
                history.clear();
                history.addAll(rebuilt);
            }
        });

        AtomicInteger step = new AtomicInteger();
        List<List<Message>> requestsSeen = new ArrayList<>();
        ModelClient scripted = (ModelClient) (connection, messages, tools, handler) -> {
            int turn = step.incrementAndGet();
            requestsSeen.add(new ArrayList<>(messages));
            if (turn == 1) {
                handler.onTextDelta("我来压缩一下。");
                handler.onToolCall(new ToolCall("cmp-1", "CompactContext",
                        "{\"handover\":\"正在验证压缩尾部顺序\"}"));
            } else {
                handler.onTextDelta("压缩已完成，继续干活。");
            }
            handler.onDone(10L, 5L);
        };

        ModelConnection conn = new ModelConnection("openai", "https://example.invalid", null, "test");
        ToolContextGateHolder holder = new ToolContextGateHolder(workspace, runtime);
        AgentLoop loop = new AgentLoop(CommonTools.registry(), holder.ctx, holder.gate,
                new ApprovalBroker(), () -> false, new java.util.HashSet<>(), "SYS");
        Method runMethod = AgentLoop.class.getDeclaredMethod("runTurn",
                List.class, ModelConnection.class, LoopEvents.class, ModelClient.class);
        runMethod.setAccessible(true);
        LoopEvents events = new LoopEvents() {
            @Override public void error(String message) { }
            @Override public void assistantText(String delta) { }
            @Override public void toolCallRequested(ToolCall call) { }
            @Override public void approvalRequested(org.hdsl.rescue.core.Approval approval) { }
            @Override public void toolExecuted(String toolCallId, String name, String result, boolean isError) { }
            @Override public void toolRejected(String toolCallId, String name, String reason) { }
            @Override public void turnFinished(Long inputTokens, Long outputTokens, String stopReason) { }
        };
        String stop = (String) runMethod.invoke(loop, history, conn, events, scripted);
        assertEquals("stop", stop);
        assertEquals(2, requestsSeen.size());

        List<Message> secondRequest = requestsSeen.get(1);
        // 核心断言 1：不能含旧的 scheduled 工具返回或触发压缩的 tool_use/tool 对
        for (Message m : secondRequest) {
            assertFalse(m.content() != null && m.content().contains("context compaction scheduled"),
                    "stale CompactContext tool result leaked into compacted request: " + m.content());
            assertFalse("cmp-1".equals(m.toolCallId()),
                    "orphan tool result for CompactContext leaked: " + m.toolCallId());
            if (m.toolCalls() != null) {
                for (ToolCall tc : m.toolCalls()) {
                    assertNotEquals("CompactContext", tc.name(), "trigger CompactContext call leaked");
                }
            }
        }
        // 核心断言 2：最后一条消息（除 system 外）是压缩完成 reminder
        Message last = secondRequest.get(secondRequest.size() - 1);
        assertEquals(Message.Role.USER, last.role());
        assertTrue(last.content().startsWith("<system-reminder>"), last.content());
        assertTrue(last.content().contains("上下文已压缩完成"));
        // 保留了用户的最新请求和模型的交接
        assertTrue(secondRequest.stream().anyMatch(m -> "你主动压缩一下上下文".equals(m.content())));
        assertTrue(secondRequest.stream().anyMatch(m -> m.content().contains("正在验证压缩尾部顺序")));
    }

    private static boolean isInjected(Message m) {
        return m.content() != null && (m.content().startsWith("<system-reminder>")
                || m.content().startsWith("[历史上下文压缩摘要]")
                || m.content().startsWith("[压缩前模型自己写的交接]"));
    }

    @SuppressWarnings("unchecked")
    private static List<Message> invokeProductionBuild(String handover, List<Message> tail) {
        try {
            Class<?> svc = Class.forName("org.jackhuang.hmcl.web.rescue.RescueService");
            Method m = svc.getDeclaredMethod("buildCompactedHistory", String.class, String.class, int.class, List.class);
            m.setAccessible(true);
            return (List<Message>) m.invoke(null, "测试摘要", handover, 1, tail);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static final class ToolContextGateHolder {
        final DefaultToolContext ctx;
        final PermissionGate gate;

        ToolContextGateHolder(Path ws, SessionRuntime rt) {
            ctx = new DefaultToolContext(ws, () -> false, rt);
            gate = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0L, ws);
        }
    }
}
