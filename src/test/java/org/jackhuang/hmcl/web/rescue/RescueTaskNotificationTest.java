package org.jackhuang.hmcl.web.rescue;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Regression for round-5 P2: task-finished wake-up notifications used to cut
/// at 16,000 chars (keeping only ~3,200 short numeric lines and dropping the
/// final build/test error). They must keep both head and tail and point at
/// TaskOutput/outputFile for the omitted middle.
class RescueTaskNotificationTest {

    private static String bound(String text) throws Exception {
        Method m = RescueService.class.getDeclaredMethod(
                "boundNotificationOutput", String.class, String.class);
        m.setAccessible(true);
        return (String) m.invoke(null, text, "task-42");
    }

    @Test
    void shortOutputIsReturnedUnchanged() throws Exception {
        assertEquals("line1\nline2", bound("line1\nline2"));
    }

    @Test
    void longOutputKeepsTailAndOmitsMiddleWithTaskOutputHint() throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 5_000; i++) sb.append(i).append('\n');
        sb.append("FINAL_FAILURE_LINE_AT_VERY_END\n");
        String full = sb.toString();

        String out = bound(full);
        assertTrue(out.length() < 12_000, "notification output bounded: " + out.length());
        assertTrue(out.startsWith("1\n2\n3\n"), "keeps head");
        assertTrue(out.contains("middle omitted in notification"));
        assertTrue(out.contains("TaskOutput(task_id=\"task-42\")"));
        assertTrue(out.endsWith("FINAL_FAILURE_LINE_AT_VERY_END\n"), "keeps final error tail");
        assertFalse(out.contains("9999\n10000\n"), "middle omitted");
    }
}
