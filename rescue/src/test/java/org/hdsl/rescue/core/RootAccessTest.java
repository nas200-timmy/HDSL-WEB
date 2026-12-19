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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Root detection and the opt-out switch for the root-only tools.
class RootAccessTest {

    @Test
    void effectiveUidIsTheSecondNumberOnTheUidLine() {
        String root = "Name:\tjava\nUid:\t0\t0\t0\t0\nGid:\t0\t0\t0\t0\n";
        String agent = "Name:\tjava\nUid:\t1000\t1000\t1000\t1000\nGid:\t1000\t1000\t1000\t1000\n";
        assertEquals(0, RootAccess.parseEffectiveUid(root));
        assertEquals(1000, RootAccess.parseEffectiveUid(agent));
        assertEquals(-1, RootAccess.parseEffectiveUid(null));
        assertEquals(-1, RootAccess.parseEffectiveUid("Name:\tjava\n"));
        assertEquals(-1, RootAccess.parseEffectiveUid("Uid:\tx\ty\n"));
        // Real root uid vs a non-root real uid with a root-effective one.
        assertEquals(0, RootAccess.parseEffectiveUid("Uid:\t1000\t0\t0\t0\n"));
    }

    @Test
    void rootToolsAreEnabledOnlyForRootAndCanBeSwitchedOff() {
        assertTrue(RootAccess.rootToolsEnabled(true, null));
        assertTrue(RootAccess.rootToolsEnabled(true, ""));
        assertTrue(RootAccess.rootToolsEnabled(true, "1"));
        assertFalse(RootAccess.rootToolsEnabled(false, null));
        assertFalse(RootAccess.rootToolsEnabled(false, "1"));
        for (String off : new String[]{"0", "false", "FALSE", " off ", "No"}) {
            assertFalse(RootAccess.rootToolsEnabled(true, off), "should disable: " + off);
        }
    }

    @Test
    void requireRootRefusesWithAnActionableMessage() throws Exception {
        RootAccess.requireRoot(true);
        ToolException e = org.junit.jupiter.api.Assertions.assertThrows(ToolException.class,
                () -> RootAccess.requireRoot(false));
        assertTrue(e.getMessage().contains("root"), e.getMessage());
    }
}
