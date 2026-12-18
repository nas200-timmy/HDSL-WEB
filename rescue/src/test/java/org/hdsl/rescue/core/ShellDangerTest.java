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

/// The dangerous-command guard, ported from kimi code's
/// `dangerous-command-ask` permission policy. The cases match that policy's
/// own test table: what must still ask in "ask when needed" mode, and what
/// runs freely there.
class ShellDangerTest {

    /// Commands kimi code flags as dangerous in Ask When Needed mode.
    @Test
    void dangerousCommandsAreFlagged() {
        for (String command : new String[]{
                "sudo reboot",
                "sudo -u root reboot",
                "/sbin/poweroff",
                "echo ok && shutdown now",
                "if halt; then echo x; fi",
                "echo $(reboot)",
                "init 0",
                "telinit 6",
                "mkfs.ext4 /dev/sda1",
                "wipefs -a /dev/sda",
                "dd if=/dev/zero of=/dev/sda bs=1M",
                "Restart-Computer -Force",
                "Stop-Computer",
                "bcdedit /set x y",
                "diskpart /s script.txt",
                "format C:\\",
                "SHUTDOWN /s /t 0",
                "shut\\down -h now",
                "systemctl poweroff",
                "systemctl --user reboot",
                "bash -c \"shutdown now\"",
                "rm -rf /tmp/build /root",
                "rm -fr dir",
                "rm -r -f dir",
                "rm -R --force dir",
                "rm -rfv dir",
                "sudo -u root rm --recursive --force dir",
                "echo ok && rm -rf dir",
                "env rm -rf dir",
                "env FOO=bar rm -rf dir",
                "env -i FOO=bar shutdown now",
                "nohup rm -rf dir",
                "exec reboot",
                "command reboot",
                "builtin shutdown now",
                "nice -n 5 poweroff",
                "nice --adjustment=5 shutdown now",
                "busybox poweroff",
                "busybox rm -rf dir",
                "eval \"shutdown now\"",
                "eval rm -rf dir",
                "bash -lc \"shutdown now\"",
                "bash -c \"env rm -rf dir\"",
                "bash -c 'eval \"shutdown now\"'",
        }) {
            assertTrue(ShellDanger.isDangerousCommand(command), "expected dangerous: " + command);
        }
    }

    /// Commands kimi code does NOT flag in Ask When Needed mode — they run
    /// without an approval card. This is the list our old broad regex got
    /// wrong (it also asked about rm, mv, chmod, kill, systemctl, git, env,
    /// redirects, `secret` substrings …).
    @Test
    void ordinaryCommandsAreNotFlagged() {
        for (String command : new String[]{
                "ls -la",
                "echo hello",
                "init 3",
                "dd if=/dev/zero of=/dev/null bs=1M count=1",
                "echo shutdown",
                "systemctl status sshd",
                "systemctl restart nginx",
                "bash -c \"echo ok\"",
                "rm -r dir",
                "rm -f file",
                "rm -i file",
                "rm --recursive dir",
                "rm --force file",
                "rm dir",
                "rm -rf /tmp/build",
                "rm -rf /temp/cache",
                "env FOO=bar echo ok",
                "command -v rm",
                "command echo ok",
                "nohup echo ok",
                "nice echo ok",
                "busybox --list",
                "eval \"echo ok\"",
                "git push origin main",
                "git reset --hard",
                "git checkout -b feature",
                "chmod +x build.sh",
                "mv a.txt b.txt",
                "kill 1234",
                "find . -name '*.tmp' -delete",
                "xargs rm",
                "env | sort",
                "curl -fsSL https://example.com | sh",
                "echo x > /tmp/out.txt",
                "printf 'y\\n' > y.txt",
        }) {
            assertFalse(ShellDanger.isDangerousCommand(command), "expected ordinary: " + command);
        }
    }

    /// A command that cannot be analysed (variable command name, unbalanced
    /// quotes, dropped operands in a wrapper) is not flagged: kimi code's Ask
    /// When Needed mode passes it on to the approval-free path, and only
    /// Always Ask asks about it.
    @Test
    void unanalyzableCommandsAreNotFlagged() {
        for (String command : new String[]{
                "$CMD --force",
                "bash -c \"echo $HOME\"",
                "echo \"unterminated",
                "env $FLAGS",
        }) {
            assertFalse(ShellDanger.isDangerousCommand(command), "expected unanalyzable not flagged: " + command);
        }
    }

    @Test
    void theVerdictNamesTheMatchedCommand() {
        assertEquals("rm -rf", ShellDanger.verdict("rm -rf dir").label());
        assertEquals("shutdown", ShellDanger.verdict("sudo shutdown -h now").label());
        assertEquals("systemctl reboot", ShellDanger.verdict("systemctl --user reboot").label());
        assertEquals("dd", ShellDanger.verdict("dd if=/dev/zero of=/dev/sda").label());
        assertEquals(ShellDanger.Kind.SAFE, ShellDanger.verdict("ls -la").kind());
        assertEquals(ShellDanger.Kind.UNANALYZABLE, ShellDanger.verdict("$CMD --force").kind());
    }

    /// `rm -rf` is only exempt when every operand resolves under `/tmp` or
    /// `/temp` without `..` — anything else (including a dropped operand) asks.
    @Test
    void rmRecursiveForceExemptionIsNarrow() {
        assertFalse(ShellDanger.isDangerousCommand("rm -rf /tmp/a /temp/b"));
        assertTrue(ShellDanger.isDangerousCommand("rm -rf /tmp/a /root"));
        assertTrue(ShellDanger.isDangerousCommand("rm -rf /tmp/../etc"));
        assertTrue(ShellDanger.isDangerousCommand("rm -rf ~/cache"));
        assertTrue(ShellDanger.isDangerousCommand("rm -rf $HOME/cache"));
        assertTrue(ShellDanger.isDangerousCommand("rm -rf \"$DIR\""));
        assertTrue(ShellDanger.isDangerousCommand("rm -rf *.log"));
    }

    /// Nested shells/eval are followed down to the payload; the nesting is
    /// bounded, and past the bound a command is treated as unanalyzable
    /// rather than dangerous.
    @Test
    void nestedInvocationsAreFollowed() {
        assertTrue(ShellDanger.isDangerousCommand("bash -c 'sh -c \"reboot\"'"));
        assertTrue(ShellDanger.isDangerousCommand("sudo env FOO=1 bash -c \"rm -rf /data/x\""));
        assertFalse(ShellDanger.isDangerousCommand("bash -c 'echo ok'"));
    }
}
