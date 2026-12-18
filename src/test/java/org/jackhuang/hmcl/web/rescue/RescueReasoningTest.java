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
 */
package org.jackhuang.hmcl.web.rescue;

import com.google.gson.JsonObject;
import org.hdsl.rescue.core.ReasoningMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Thinking-level wiring: the rescue model picker reads the same
/// `reasoningMode` declaration as the chat page, and the level is a session
/// setting persisted with the session and kept across a model switch.
class RescueReasoningTest {

    @TempDir
    Path dataDir;

    private RescueService service() {
        var config = new org.jackhuang.hmcl.web.config.ServerConfig();
        config.dataDir = dataDir;
        return new RescueService(config, null);
    }

    @Test
    void reasoningModeComesFromTheSameDeclarationAsChat() {
        // A reasoning model on a generic OpenAI-compatible endpoint: effort
        // steps with "off" allowed.
        ReasoningMode gpt5 = RescueConnections.rescueMode(
                "openai", "https://api.openai.com", "gpt-5");
        assertNotNull(gpt5);
        assertEquals("effort", gpt5.kind());
        assertTrue(gpt5.usable());
        assertTrue(gpt5.efforts().contains("high"));

        // Anthropic Messages: budget-based thinking.
        ReasoningMode claude = RescueConnections.rescueMode(
                "anthropic", "https://api.anthropic.com", "claude-sonnet-4-5");
        assertNotNull(claude);
        assertEquals("budget", claude.kind());
        assertTrue(claude.minBudget() >= 1024);
        assertTrue(claude.maxBudget() > 0);

        // A model the chat declares as always-thinking is not switchable.
        ReasoningMode reasoner = RescueConnections.rescueMode(
                "openai", "https://api.deepseek.com", "deepseek-reasoner");
        assertNotNull(reasoner);
        assertEquals("forced", reasoner.kind());
        assertEquals(false, reasoner.usable());

        // A non-reasoning model cannot be given a level.
        ReasoningMode plain = RescueConnections.rescueMode(
                "openai", "https://api.openai.com", "gpt-4o");
        assertNotNull(plain);
        assertEquals(false, plain.usable());
    }

    @Test
    void levelsAreNormalizedToThePickerValues() {
        assertEquals("high", RescueService.normalizeReasoningLevel(" High "));
        assertEquals("", RescueService.normalizeReasoningLevel("bogus"));
        assertEquals("", RescueService.normalizeReasoningLevel(null));
        assertEquals("off", RescueService.normalizeReasoningLevel("off"));
    }

    @Test
    void theLevelIsStoredOnTheSessionAndSurvivesAReload() throws Exception {
        RescueService rescue = service();
        rescue.setEnabled(true);
        rescue.startService(true);
        JsonObject created = rescue.createSession("t", "local:http://127.0.0.1:9/v1", "m", "ask", null, "high");
        String id = created.get("id").getAsString();
        assertEquals("high", created.get("reasoningLevel").getAsString());

        JsonObject updated = rescue.setReasoningLevel(id, "low");
        assertEquals("low", updated.get("reasoningLevel").getAsString());

        // A bogus value clears back to the model default rather than failing.
        JsonObject cleared = rescue.setReasoningLevel(id, "weird");
        assertEquals("", cleared.get("reasoningLevel").getAsString());

        JsonObject back = rescue.setReasoningLevel(id, "xhigh");
        assertEquals("xhigh", back.get("reasoningLevel").getAsString());

        // Switching the model keeps the level.
        JsonObject switched = rescue.setModel(id, "local:http://127.0.0.1:9/v1", "m2");
        assertEquals("xhigh", switched.get("reasoningLevel").getAsString());

        // Reloading the session from disk restores it.
        RescueService reopened = service();
        JsonObject opened = reopened.openSession(id);
        assertNotNull(opened);
        assertEquals("xhigh", opened.get("reasoningLevel").getAsString());
        rescue.stopService();
    }
}
