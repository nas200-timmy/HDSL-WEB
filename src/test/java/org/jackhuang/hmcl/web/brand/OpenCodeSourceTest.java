/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.jackhuang.hmcl.web.brand;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenCodeSourceTest {

    @Test
    void supportedVersionsAre26PlusAnd1x() {
        assertFalse(OpenCodeSource.supported("2.5.1"));
        assertFalse(OpenCodeSource.supported("2.4.0"));
        assertFalse(OpenCodeSource.supported("2.0.0"));
        assertTrue(OpenCodeSource.supported("2.6.0"));
        assertTrue(OpenCodeSource.supported("2.6.7"));
        assertTrue(OpenCodeSource.supported("1.19.6"));
        assertTrue(OpenCodeSource.bundledWeb("2.6.0"));
        assertFalse(OpenCodeSource.bundledWeb("2.5.9"));
        assertFalse(OpenCodeSource.bundledWeb("1.19.6"));
    }

    @Test
    void packageNameSwitchesAtMajorTwoAndPasswordIsStable() {
        assertEquals("@opencode/cli", OpenCodeSource.packageName("2.6.7"));
        assertEquals("opencode-ai", OpenCodeSource.packageName("1.19.6"));
        assertEquals(OpenCodeSource.password("abc"), OpenCodeSource.password("abc"));
        assertEquals(32, OpenCodeSource.password("abc").length());
    }
}
