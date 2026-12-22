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
