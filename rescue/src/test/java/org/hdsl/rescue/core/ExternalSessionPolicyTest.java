/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.core;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ExternalSessionPolicyTest {

    private static Tool tool(String name) {
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return "test"; }
            @Override public JsonObject parametersSchema() { return new JsonObject(); }
            @Override public boolean mutates() { return true; }
            @Override public String execute(JsonObject args, ToolContext ctx) {
                throw new AssertionError("外部会话被拒工具绝不能进入 execute()");
            }
        };
    }

    private static JsonObject args(String action) {
        JsonObject o = new JsonObject();
        o.addProperty("action", action);
        return o;
    }

    @Test
    void disabledToolsAreAllRejected() {
        List<String> alwaysDisabled = List.of(
                "Agent", "SshSession", "panel_instance_action", "panel_mc_action",
                "panel_transcode_action", "transcode_inspect", "present");
        for (String name : alwaysDisabled) {
            assertNotNull(ExternalSessionPolicy.checkToolCall(tool(name), new JsonObject()), name);
        }
        // pkg / root_file / panel_runtime_manage 的变更动作被拒
        assertNotNull(ExternalSessionPolicy.checkToolCall(tool("pkg"), args("install")));
        assertNotNull(ExternalSessionPolicy.checkToolCall(tool("pkg"), args("update")));
        assertNotNull(ExternalSessionPolicy.checkToolCall(tool("root_file"), args("write")));
        assertNotNull(ExternalSessionPolicy.checkToolCall(tool("panel_runtime_manage"), args("install")));
        assertNotNull(ExternalSessionPolicy.checkToolCall(tool("panel_runtime_manage"), args("unknown_typo")));
    }

    @Test
    void readOnlyPanelToolsAreAllowed() {
        List<String> readOnlyTools = List.of(
                "panel_status", "panel_self_check", "panel_logs", "panel_diagnose_instance",
                "panel_instances_list", "panel_models_list", "panel_accounts_list",
                "panel_config_show", "panel_audit_log", "panel_transcode_status", "panel_node_status",
                "Read", "Bash");
        for (String name : readOnlyTools) {
            assertNull(ExternalSessionPolicy.checkToolCall(tool(name), new JsonObject()), name);
        }
        assertNull(ExternalSessionPolicy.checkToolCall(tool("pkg"), args("search")));
        assertNull(ExternalSessionPolicy.checkToolCall(tool("root_file"), args("read")));
        assertNull(ExternalSessionPolicy.checkToolCall(tool("panel_runtime_manage"), args("list")));
        assertNull(ExternalSessionPolicy.checkToolCall(tool("panel_runtime_manage"), args("resolve")));
    }

    @Test
    void transcodeManageSeparatesReadOnlyAndMutatingActions() {
        assertNull(ExternalSessionPolicy.checkToolCall(tool("transcode_manage"), args("ffmpeg_wait")));
        assertNull(ExternalSessionPolicy.checkToolCall(tool("transcode_manage"), args(" FFMPEG_WAIT ")));
        assertNull(ExternalSessionPolicy.checkToolCall(tool("transcode_manage"), new JsonObject()));

        for (String action : List.of("submit", "queue", "preset_save", "tools",
                "ffmpeg_install", "ffmpeg_select", "ffmpeg_rollback", "ffmpeg_cancel_install")) {
            assertNotNull(ExternalSessionPolicy.checkToolCall(tool("transcode_manage"), args(action)), action);
        }
        // 未知 action 保守按变更拒绝
        assertNotNull(ExternalSessionPolicy.checkToolCall(tool("transcode_manage"), args("bogus")));
    }

    @Test
    void budgetThresholdsTriggerIndependently() {
        long now = System.currentTimeMillis();
        // 未超限
        assertFalse(ExternalSessionPolicy.exceedsBudget(3, now, 10, 60));
        // 仅 toolCalls 超限（时间远未到）
        assertTrue(ExternalSessionPolicy.exceedsBudget(10, now, 10, 3600));
        assertTrue(ExternalSessionPolicy.exceedsBudget(11, now, 10, 3600));
        // 仅 wallSeconds 超限（调用次数远未到）
        assertTrue(ExternalSessionPolicy.exceedsBudget(1, now - 61_000L, 1000, 60));
    }

    @Test
    void guardActionsRecordedAndCounted() {
        JsonObject sink = new JsonObject();
        assertEquals(0, ExternalSessionPolicy.guardCount(sink));

        ExternalSessionPolicy.recordGuardAction(sink, "Bash", "杀面板硬阻断");
        assertEquals(1, ExternalSessionPolicy.guardCount(sink));
        assertEquals(1, sink.getAsJsonArray("guardActions").size());
        assertEquals("Bash", sink.getAsJsonArray("guardActions").get(0).getAsJsonObject().get("tool").getAsString());

        ExternalSessionPolicy.recordGuardAction(sink, "Agent", "外部会话禁用子代理");
        assertEquals(2, ExternalSessionPolicy.guardCount(sink));
        assertEquals(2, sink.get("guardInterventions").getAsInt());
        assertEquals(2, sink.getAsJsonArray("guardActions").size());
    }

    @Test
    void modeIsLockedToAsk() {
        assertEquals(PermissionMode.ASK, ExternalSessionPolicy.forcedMode());
        for (String mode : new String[]{null, "", "ask", "auto_edit", "yolo", "YOLO", "plan"}) {
            assertFalse(ExternalSessionPolicy.isModeChangeAllowed(mode), String.valueOf(mode));
        }
    }

    @Test
    void httpElevationActionListContainsAllSix() {
        for (String action : List.of("elevate", "agent-auth", "panel-token",
                "mode", "plan-mode", "subagent-model")) {
            assertTrue(ExternalSessionPolicy.isHttpElevationAction(action), action);
        }
        assertTrue(ExternalSessionPolicy.isHttpElevationAction(" ELEVATE "));
        assertFalse(ExternalSessionPolicy.isHttpElevationAction("submit"));
        assertFalse(ExternalSessionPolicy.isHttpElevationAction(null));
    }

    @Test
    void diagnoseTierAllowsOnlyReadOnlyDiagnosticTools() {
        assertNull(ExternalSessionPolicy.checkToolCallForTier("diagnose", "panel_diagnose_instance", json("{}")));
        assertNull(ExternalSessionPolicy.checkToolCallForTier("diagnose", "jvm_diag", json("{}")));
        assertNull(ExternalSessionPolicy.checkToolCallForTier("diagnose", "net_probe", json("{}")));
        assertNull(ExternalSessionPolicy.checkToolCallForTier("diagnose", "NetInfo", json("{}")));

        for (String forbidden : List.of("Bash", "Read", "Write", "Edit", "Glob", "Grep", "Agent",
                "SshSession", "panel_instance_action", "present", "Download")) {
            assertNotNull(ExternalSessionPolicy.checkToolCallForTier("diagnose", forbidden, json("{}")),
                    "diagnose must forbid " + forbidden);
        }
        assertNotNull(ExternalSessionPolicy.checkToolCallForTier("diagnose", "panel_runtime_manage",
                json("{\"action\":\"install\",\"version\":\"22\"}")));
    }

    @Test
    void executeAndLegacyProposeUseNormalSessionApprovalExceptSubagentAndSsh() {
        for (String tool : List.of("Bash", "Write", "Edit", "Read", "panel_instance_action",
                "present", "root_file", "pkg", "transcode_manage")) {
            assertNull(ExternalSessionPolicy.checkToolCallForTier("execute", tool, json("{}")), tool);
            assertNull(ExternalSessionPolicy.checkToolCallForTier("propose", tool, json("{}")),
                    "legacy propose is now a session-approval alias: " + tool);
        }
        assertNotNull(ExternalSessionPolicy.checkToolCallForTier("execute", "Agent", json("{}")));
        assertNotNull(ExternalSessionPolicy.checkToolCallForTier("execute", "AgentControl", json("{}")));
        assertNotNull(ExternalSessionPolicy.checkToolCallForTier("execute", "SshSession", json("{}")));
        assertNotNull(ExternalSessionPolicy.checkToolCallForTier("propose", "Agent", json("{}")));

        // readonly legacy still blocks writes and shell.
        assertNotNull(ExternalSessionPolicy.checkToolCallForTier("readonly", "Bash", json("{}")));
        assertNotNull(ExternalSessionPolicy.checkToolCallForTier("readonly", "Write", json("{}")));
        assertNull(ExternalSessionPolicy.checkToolCallForTier("readonly", "Read", json("{}")));
    }

    private static com.google.gson.JsonObject json(String s) {
        return com.google.gson.JsonParser.parseString(s).getAsJsonObject();
    }
}
