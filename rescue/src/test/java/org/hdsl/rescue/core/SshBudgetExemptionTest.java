package org.hdsl.rescue.core;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SshBudgetExemptionTest {
    @Test
    void sshSessionIsExemptFromDuplicateBudgetAndOtherToolsStillGuarded() {
        assertTrue(AgentLoop.duplicateBudget("SshSession") > 1000, "SshSession must not hit the 2-call duplicate budget");
        assertEquals(2, AgentLoop.duplicateBudget("Bash"), "Bash keeps default repeat guard");
        assertTrue(AgentLoop.duplicateBudget("TaskOutput") >= 20, "TaskOutput keeps polling budget");
    }
}
