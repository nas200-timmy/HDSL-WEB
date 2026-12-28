package org.jackhuang.hmcl.web.chat;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class DeepSeekLadderNormalizationTest {
    private static ChatCapabilities.ReasoningMode dirty5(boolean canDisable, String dialect) {
        return new ChatCapabilities.ReasoningMode("effort", canDisable,
                List.of("low", "medium", "high", "xhigh", "max"), 0, 0, "probe", dialect);
    }

    @Test
    void officialVendorTablesOverrideMappedProbeEfforts() {
        // DeepSeek：官方 low/high/max（canDisable 尊重探针 true）
        var ds = ChatCapabilities.normalizeVendorEffortLadder("deepseek-flash", dirty5(true, "effort"));
        assertEquals(List.of("low", "high", "max"), ds.efforts());
        assertTrue(ds.canDisable());

        // Kimi K3.1 Pro：官方 low/high/max 三档，不能被 probe 塞 5 档
        var k31 = ChatCapabilities.normalizeVendorEffortLadder("kimi-k3.1-pro", dirty5(false, "effort"));
        assertEquals(List.of("low", "high", "max"), k31.efforts());

        // Kimi K3.2 Flash：官方五档真保留
        var k32 = ChatCapabilities.normalizeVendorEffortLadder("k3.2-flash", dirty5(true, "output-config-effort"));
        assertEquals(List.of("low", "medium", "high", "xhigh", "max"), k32.efforts());

        // GLM-5.2：官方 low/medium 都映射到 high、xhigh 映射到 max，真实只有 high/max + 可关
        var glm52 = ChatCapabilities.normalizeVendorEffortLadder("glm-5.2", dirty5(true, "effort"));
        assertEquals(List.of("high", "max"), glm52.efforts());
        assertTrue(glm52.canDisable());

        // GLM-5.3/5.4：官方仅 low/high/max 且强制思考不可关
        var glm53 = ChatCapabilities.normalizeVendorEffortLadder("glm-5.3", dirty5(true, "effort"));
        assertEquals(List.of("low", "high", "max"), glm53.efforts());
        assertFalse(glm53.canDisable());

        // MiniMax M4 五档不可关；MiniMax M3 不支持强度调节（被 probe 误塞 5 档也收敛成纯开关）
        var mm4 = ChatCapabilities.normalizeVendorEffortLadder("MiniMax-M4", dirty5(true, "effort"));
        assertEquals(List.of("low", "medium", "high", "xhigh", "max"), mm4.efforts());
        assertFalse(mm4.canDisable());
        var mm3 = ChatCapabilities.normalizeVendorEffortLadder("MiniMax-M3", dirty5(false, "effort"));
        assertEquals("toggle", mm3.kind());
        assertTrue(mm3.efforts().isEmpty());

        // 百炼 dashscope budget 方言不收敛
        var dsBudget = ChatCapabilities.normalizeVendorEffortLadder("deepseek-v4-pro",
                new ChatCapabilities.ReasoningMode("effort", true, List.of("low", "medium", "high", "xhigh"), 0, 0, "probe", "dashscope"));
        assertEquals(4, dsBudget.efforts().size());
    }
}
