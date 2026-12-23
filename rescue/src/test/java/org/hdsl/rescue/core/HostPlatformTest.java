/*
 * HDSL Rescue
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
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.hdsl.rescue.core;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class HostPlatformTest {
    @Test
    void parsesAllTargetOperatingSystems() {
        assertEquals(HostPlatform.Kind.MACOS, HostPlatform.parse("Mac OS X"));
        assertEquals(HostPlatform.Kind.MACOS, HostPlatform.parse("Darwin"));
        assertEquals(HostPlatform.Kind.FREEBSD, HostPlatform.parse("FreeBSD"));
        assertEquals(HostPlatform.Kind.OPENBSD, HostPlatform.parse("OpenBSD"));
        assertEquals(HostPlatform.Kind.LINUX, HostPlatform.parse("Linux"));
        assertEquals(HostPlatform.Kind.WINDOWS, HostPlatform.parse("Windows 11"));
    }

    @Test
    void defaultPosixPathCoversHomebrewAndBsdSbin() {
        String p = HostPlatform.POSIX_DEFAULT_PATH;
        assertTrue(p.contains("/opt/homebrew/bin"), p);
        assertTrue(p.contains("/usr/local/sbin"), p);
        assertTrue(p.contains("/usr/sbin"), p);
        assertTrue(p.contains("/bin"), p);
    }
}
