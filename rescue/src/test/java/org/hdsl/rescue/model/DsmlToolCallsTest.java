/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.model;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DsmlToolCallsTest {

    private static final Set<String> TOOLS = Set.of("Bash", "Read");

    private static String shellCall(String marker, String parameterMarker, String command) {
        return "前言\n" + marker + "\n"
                + marker.replace("calls", "invoke").replace(">", " name=\"Bash\">")
                + "\n" + parameterMarker + " name=\"command\" string=\"true\">" + command
                + "</" + parameterMarker.substring(1) + ">\n"
                + "</" + marker.substring(1) + "\n后记";
    }

    private static String callBlock(String open, String close, String invokeOpen, String invokeClose,
                                    String paramOpen, String paramClose, String command) {
        return "说明\n" + open + "\n" + invokeOpen + " name=\"Bash\">\n"
                + paramOpen + " name=\"command\" string=\"true\">" + command + paramClose + "\n"
                + invokeClose + "\n" + close + "\n结束";
    }

    @Test
    void acceptsSingleDoubleSpacedAndFullWidthMarkers() {
        List<String> blocks = List.of(
                callBlock("<|DSML|calls>", "</|DSML|calls>", "<|DSML|invoke", "</|DSML|invoke>",
                        "<|DSML|parameter", "</|DSML|parameter>", "ls"),
                callBlock("<||DSML|| calls>", "</||DSML|| calls>", "<||DSML|| invoke",
                        "</||DSML|| invoke>", "<||DSML|| parameter", "</||DSML|| parameter>", "pwd"),
                callBlock("<｜｜DSML｜｜tool_calls>", "</｜｜DSML｜｜tool_calls>", "<｜｜DSML｜｜invoke",
                        "</｜｜DSML｜｜invoke>", "<｜｜DSML｜｜parameter", "</｜｜DSML｜｜parameter>", "id"),
                callBlock("<||DSML||tool_calls>", "</||DSML||tool_calls>", "<||DSML||invoke",
                        "</||DSML||invoke>", "<||DSML||parameter", "</||DSML||parameter>", "whoami"));
        for (String block : blocks) {
            List<DsmlToolCalls.Call> calls = DsmlToolCalls.parse(block, TOOLS);
            assertEquals(1, calls.size(), block);
            assertEquals("Bash", calls.get(0).name());
            assertTrue(calls.get(0).argumentsJson().contains("command"));
            String stripped = DsmlToolCalls.strip(block, TOOLS);
            assertFalse(stripped.contains("DSML"), stripped);
            assertTrue(stripped.contains("说明"));
            assertTrue(stripped.contains("结束"));
        }
    }

    @Test
    void safeEmitLengthHoldsEveryVariant() {
        List<String> openers = List.of("<|DSML|calls>", "<||DSML|| calls>", "<｜｜DSML｜｜tool_calls>");
        for (String opener : openers) {
            assertEquals(0, DsmlToolCalls.safeEmitLength(opener), opener);
            assertEquals(2, DsmlToolCalls.safeEmitLength("hi" + opener), opener);
            assertEquals(0, DsmlToolCalls.safeEmitLength("<"), opener);
            assertEquals(3, DsmlToolCalls.safeEmitLength("abc" + "<||DS"), opener);
        }
    }

    @Test
    void proseMentioningMarkupIsKept() {
        String text = "这个 <|DSML|calls> 标记长什么样？";
        assertEquals(text, DsmlToolCalls.strip(text, TOOLS));
        assertTrue(DsmlToolCalls.parse(text, TOOLS).isEmpty());
    }

    @Test
    void unknownToolNamesAreIgnored() {
        String block = callBlock("<|DSML|calls>", "</|DSML|calls>", "<|DSML|invoke",
                "</|DSML|invoke>", "<|DSML|parameter", "</|DSML|parameter>", "ls")
                .replace("Bash", "ImaginaryTool");
        assertTrue(DsmlToolCalls.parse(block, TOOLS).isEmpty());
    }

    /// Models that learned the panel chat's tool name write `search_web` in
    /// DSML even though the rescue tool is declared as `WebSearch`; the call
    /// maps to the declared tool instead of being dropped.
    @Test
    void aSearchAliasInDsmlMapsToTheDeclaredSearchTool() {
        String block = "<|DSML|calls><|DSML|invoke name=\"search_web\">"
                + "<|DSML|parameter name=\"query\" string=\"true\">deepseek v4</|DSML|parameter>"
                + "</|DSML|invoke></|DSML|calls>";
        List<DsmlToolCalls.Call> calls = DsmlToolCalls.parse(block, Set.of("Bash", "WebSearch"));
        assertEquals(1, calls.size());
        assertEquals("WebSearch", calls.get(0).name());
        assertTrue(calls.get(0).argumentsJson().contains("deepseek v4"));

        // No search tool declared -> still rejected.
        assertTrue(DsmlToolCalls.parse(block, Set.of("Bash")).isEmpty());

        // An unclosed block naming the alias counts as a declared tool too.
        String truncated = "前言\n<|DSML|calls><|DSML|invoke name=\"search_web\">";
        assertEquals("前言", DsmlToolCalls.strip(truncated, Set.of("WebSearch")));
    }
}
