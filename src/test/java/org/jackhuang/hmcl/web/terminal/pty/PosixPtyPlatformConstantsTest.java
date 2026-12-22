/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.jackhuang.hmcl.web.terminal.pty;

import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PosixPtyPlatformConstantsTest {

    @Test
    void dupFdCloexecMatchesEachKernelHeader() {
        assertEquals(1030, PosixPty.dupFdCloexecCommand(OperatingSystem.LINUX));
        assertEquals(17, PosixPty.dupFdCloexecCommand(OperatingSystem.FREEBSD));
        assertEquals(10, PosixPty.dupFdCloexecCommand(OperatingSystem.OPENBSD));
        assertEquals(67, PosixPty.dupFdCloexecCommand(OperatingSystem.MACOS));
    }
}
