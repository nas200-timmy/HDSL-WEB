/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.jackhuang.hmcl.web.rescue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The rescue agent's developer-mode switch and explicit start/stop lifecycle.
class RescueServiceLifecycleTest {

    @TempDir
    Path dataDir;

    private RescueService service() {
        var config = new org.jackhuang.hmcl.web.config.ServerConfig();
        config.dataDir = dataDir;
        return new RescueService(config, null);
    }

    @Test
    void startsDisabledAndCannotStartUntilEnabled() {
        RescueService rescue = service();
        assertFalse(rescue.isEnabled());
        assertFalse(rescue.isRunning());

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> rescue.startService(true));
        assertTrue(e.getMessage().contains("rescue_disabled"));
    }

    @Test
    void firstStartRequiresAcknowledgement() throws Exception {
        RescueService rescue = service();
        rescue.setEnabled(true);

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> rescue.startService(false));
        assertTrue(e.getMessage().contains("acknowledgement_required"));
        assertFalse(rescue.isRunning());

        rescue.startService(true);
        assertTrue(rescue.isRunning());
        assertNotEquals(0, rescue.status().get("acknowledgedAt").getAsLong());

        // Subsequent starts do not re-ask once acknowledged.
        rescue.stopService();
        rescue.startService(false);
        assertTrue(rescue.isRunning());
    }

    @Test
    void stoppingCancelsTurnsAndDisablingStopsTheInstance() throws Exception {
        RescueService rescue = service();
        rescue.setEnabled(true);
        rescue.startService(true);
        assertTrue(rescue.isRunning());

        rescue.setEnabled(false);
        assertFalse(rescue.isEnabled());
        assertFalse(rescue.isRunning());

        // While stopped (or disabled), new sessions and turns are refused.
        IllegalStateException createErr = assertThrows(IllegalStateException.class,
                () -> rescue.createSession("t", "env:OPENAI", null, "ask"));
        assertTrue(createErr.getMessage().contains("rescue_not_running"));
    }

    @Test
    void panelRestartKeepsEnabledAndAcknowledgementButResetsRunning() throws Exception {
        RescueService first = service();
        first.setEnabled(true);
        first.startService(true);
        long ack = first.status().get("acknowledgedAt").getAsLong();
        assertTrue(first.isRunning());

        // Simulate a panel restart: a brand-new service instance over the same data dir.
        RescueService restarted = service();
        assertTrue(restarted.isEnabled(), "the developer switch survives a restart");
        assertFalse(restarted.isRunning(), "the instance must never auto-start after a panel restart");
        assertEquals(ack, restarted.status().get("acknowledgedAt").getAsLong(),
                "the operator's acknowledgement is remembered");
        assertTrue(Files.isRegularFile(dataDir.resolve("rescue/policy.json")));

        restarted.startService(false);
        assertTrue(restarted.isRunning());
        assertTrue(Files.readString(dataDir.resolve("rescue/launch.log")).contains("STARTED"));

        restarted.shutdown();
        assertFalse(restarted.isRunning());
    }
}
