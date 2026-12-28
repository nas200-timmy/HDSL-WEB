package org.jackhuang.hmcl.web.chat;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class DeepSeekLadderNormalizationTest {
    @Test
    void legacyDirtyProbeEffortsAreNormalizedOnRead() {
        var dirty = new ChatCapabilities.ReasoningMode("effort", true,
                List.of("low", "medium", "high", "xhigh", "max"), 0, 0, "probe", "effort");
        var fixed = ChatCapabilities.normalizeVendorEffortLadder("deepseek-flash", dirty);
        assertEquals(List.of("low", "high", "max"), fixed.efforts());
        assertTrue(fixed.canDisable());
        var k32 = ChatCapabilities.normalizeVendorEffortLadder("k3.2-flash",
                new ChatCapabilities.ReasoningMode("effort", true, List.of("low", "medium", "high", "xhigh", "max"), 0, 0, "probe", "effort"));
        assertEquals(5, k32.efforts().size());
        var dsBudget = ChatCapabilities.normalizeVendorEffortLadder("deepseek-v4-pro",
                new ChatCapabilities.ReasoningMode("effort", true, List.of("low", "medium", "high", "xhigh"), 0, 0, "probe", "dashscope"));
        assertEquals(4, dsBudget.efforts().size());
    }
}
