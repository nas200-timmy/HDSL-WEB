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
import java.nio.file.Path;
import org.hdsl.rescue.core.PermissionGate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 验证新转码工具的参数合并、权限分级与 schema 契约。 */
class TranscodeToolsTest {

    private static JsonObject args(String action) {
        JsonObject o = new JsonObject();
        o.addProperty("action", action);
        return o;
    }

    @Test
    void scopeIsSplitBetweenTranscodeQueueWorkAndRootSystemFfmpegManagement() {
        for (String a : new String[]{"submit", "queue", "preset_save", "tools", "enable", "ffmpeg_wait"}) {
            assertEquals("transcode", TranscodeManageTool.requiredScope(args(a)), a);
        }
        for (String a : new String[]{"ffmpeg_install", "ffmpeg_select", "ffmpeg_rollback", "ffmpeg_cancel_install"}) {
            assertEquals("root:system", TranscodeManageTool.requiredScope(args(a)), a);
        }
    }

    @Test
    void schemasAndNamesAreWellFormed() {
        TranscodeInspectTool inspect = new TranscodeInspectTool();
        TranscodeManageTool manage = new TranscodeManageTool();
        assertEquals("transcode_inspect", inspect.name());
        assertFalse(inspect.mutates(), "transcode_inspect must stay read-only");
        assertTrue(manage.mutates());
        assertTrue(inspect.parametersSchema().getAsJsonObject("properties").has("action"));
        assertTrue(manage.parametersSchema().getAsJsonObject("properties").has("overrides"));
        assertTrue(manage.description().contains("ffmpeg_install"));
    }

    @Test
    void previewMergesOverridesOverPresetWithoutMutatingOriginal(@TempDir Path mediaRoot) throws Exception {
        org.jackhuang.hmcl.web.config.ServerConfig config = new org.jackhuang.hmcl.web.config.ServerConfig();
        config.dataDir = mediaRoot.resolve("data");
        config.transcode.mediaRoot = mediaRoot.resolve("media").toString();
        java.nio.file.Files.createDirectories(mediaRoot.resolve("media"));
        org.jackhuang.hmcl.web.transcode.TranscodeModule module =
                new org.jackhuang.hmcl.web.transcode.TranscodeModule(config, new org.jackhuang.hmcl.web.event.EventBus());
        try {
            JsonObject previewArgs = args("preview");
            previewArgs.addProperty("presetId", "h264-quality");
            JsonObject overrides = new JsonObject();
            overrides.addProperty("container", "mp4");
            overrides.addProperty("qualityValue", "26");
            previewArgs.add("overrides", overrides);
            JsonObject result = TranscodePresets.preview(module, previewArgs);
            JsonObject resolved = result.getAsJsonObject("resolvedPreset");
            assertEquals("mp4", resolved.get("container").getAsString());
            assertEquals("26", resolved.get("qualityValue").getAsString());
            assertEquals("libx264", resolved.get("videoEncoder").getAsString(), "untouched fields come from preset");
            assertTrue(result.get("command").getAsString().contains("libx264"));
            // 原内置预设未被修改
            assertEquals("mkv", module.presets().get("h264-quality").orElseThrow().preset().container);
        } finally {
            module.queue().stop();
        }
    }

    @Test
    void permissionGateEnforcesScopesAndAllowsInspectWithoutScopes(@TempDir Path ws) {
        // 无任何开发者 scope 时：inspect 放行（ALLOW 或常规询问），manage 因缺 scope 被拒绝/需授权
        org.hdsl.rescue.core.PermissionGate gate = new org.hdsl.rescue.core.PermissionGate(
                org.hdsl.rescue.core.PermissionMode.ASK, java.util.Set.of(),
                null, 0L, ws);
        org.hdsl.rescue.core.Decision inspectDecision = gate.decide(new TranscodeInspectTool(), args("overview"));
        assertNotEquals(org.hdsl.rescue.core.Decision.DENY, inspectDecision,
                "inspect overview should not be denied without scopes: " + inspectDecision);
        org.hdsl.rescue.core.Decision submitDecision = gate.decide(new TranscodeManageTool(), args("submit"));
        assertNotEquals(inspectDecision, submitDecision,
                "submit (needs transcode scope) must be treated differently from read-only overview");
    }
}
