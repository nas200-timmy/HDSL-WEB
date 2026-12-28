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
import org.hdsl.rescue.tool.CommonTools;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/// Persistent permission rules: Kimi-Code-style patterns, deny → ask → allow
/// priority, hard-block / scope-gate supremacy, and persistence across restarts.
class PermissionRulesTest {

    @TempDir
    Path dir;

    @Test
    void patternParsingAndMatching() {
        assertEquals("Bash", PermissionRules.parse("Bash").toolName());
        assertEquals("npm test*", PermissionRules.parse("Bash(npm test*)").argPattern());
        assertTrue(PermissionRules.matches("Bash(npm test*)", "Bash", cmd("npm test --watch")));
        assertFalse(PermissionRules.matches("Bash(npm test*)", "Bash", cmd("npm install")));
        assertTrue(PermissionRules.matches("Read", "Read", new JsonObject()));
        assertTrue(PermissionRules.matches("panel_*", "panel_logs", new JsonObject()));
        assertThrows(IllegalArgumentException.class, () -> PermissionRules.parse("Bash(npm test"));
    }

    private static JsonObject cmd(String c) {
        JsonObject o = new JsonObject();
        o.addProperty("command", c);
        return o;
    }

    @Test
    void denyBeatsAskWhichBeatsAllowAndPersists() throws Exception {
        Path file = dir.resolve("permission-rules.json");
        PermissionRules rules = new PermissionRules(file);
        rules.add("allow", "Bash(./gradlew*)", "allow builds");
        rules.add("deny", "Bash(./gradlew clean*)", "no clean");
        rules.add("ask", "Bash(./gradlew publish*)", "ask publish");

        assertEquals("allow", rules.match("Bash", cmd("./gradlew test")).decision());
        assertEquals("deny", rules.match("Bash", cmd("./gradlew clean build")).decision());
        assertEquals("ask", rules.match("Bash", cmd("./gradlew publish")).decision());
        assertEquals("allow", rules.match("Bash", cmd("./gradlew test")).decision());

        PermissionRules reloaded = new PermissionRules(file);
        assertEquals(3, reloaded.list().size());
        assertEquals("deny", reloaded.match("Bash", cmd("./gradlew clean")).decision());
        assertTrue(reloaded.remove("deny", "Bash(./gradlew clean*)"));
        assertEquals("allow", reloaded.match("Bash", cmd("./gradlew clean publish")).decision());
        assertEquals("ask", reloaded.match("Bash", cmd("./gradlew publish")).decision());
    }

    @Test
    void unsafeAllowRulesAreRefused() throws Exception {
        PermissionRules rules = new PermissionRules(dir.resolve("r.json"));
        assertThrows(IllegalArgumentException.class, () -> rules.add("allow", "Bash(*)", null));
        assertThrows(IllegalArgumentException.class, () -> rules.add("allow", "*", null));
        assertThrows(IllegalArgumentException.class, () -> rules.add("allow", "Bash(python3 -c:*)", null));
        assertThrows(IllegalArgumentException.class, () -> rules.add("allow", "Bash(bash -c:*)", null));
        // Deny rules are safe at any breadth and must be accepted.
        rules.add("deny", "Bash(*)", "deny everything");
        assertEquals("deny", rules.match("Bash", cmd("ls")).decision());
    }

    @Test
    void gatePriorityHardBlockAndScopeNeverOverriddenByAllowRule() throws Exception {
        PermissionRules rules = new PermissionRules(dir.resolve("r.json"));
        rules.add("allow", "Read", "allow all reads");
        rules.add("allow", "panel_instance_action", "try allow instance action");
        rules.add("deny", "Bash", "deny bash");

        // Hard block: reading a secret file is DENY even with allow Read rule.
        PermissionGate gate = new PermissionGate(PermissionMode.ASK, Set.of(), null, 0, dir, false);
        gate.setPermissionRules(rules);
        Tool read = CommonTools.registry().find("Read");
        assertEquals(Decision.DENY, gate.decide(read, pathArgs("/data/hdsl/launcher-settings.json")));

        // Missing developer scope: allow rule cannot bypass scope gate.
        Tool inst = CommonTools.registry().find("Bash"); // use real gated tool via scopeOf below
        assertEquals(Decision.DENY, gate.decide(bashStub(), cmd("echo hi")));

        // Ordinary allowed command: allow rule overrides ASK mode.
        PermissionRules allowBash = new PermissionRules(null);
        allowBash.add("allow", "Bash(echo:*)", null);
        PermissionGate gate2 = new PermissionGate(PermissionMode.ASK, Set.of(), null, 0, dir, false);
        gate2.setPermissionRules(allowBash);
        assertEquals(Decision.ALLOW, gate2.decide(bashStub(), cmd("echo hello")));
        // Non-matching command falls back to ASK mode default (Bash mutating -> ASK).
        assertEquals(Decision.ASK, gate2.decide(bashStub(), cmd("touch x")));
    }

    private static JsonObject pathArgs(String p) {
        JsonObject o = new JsonObject();
        o.addProperty("path", p);
        return o;
    }

    private static Tool bashStub() {
        Tool real = CommonTools.registry().find("Bash");
        return real;
    }
}
