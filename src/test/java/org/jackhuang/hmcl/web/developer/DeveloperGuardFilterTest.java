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
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.jackhuang.hmcl.web.developer;

import org.jackhuang.hmcl.web.config.DeveloperGuardScope;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Pins what the two gates cover. The filter class is the only place that
/// knows, so the table is asserted here rather than through a booted server —
/// these are the questions an operator asks ("does `instance` cover the start
/// button? does `off` really change nothing?"), and the answers must not drift
/// silently.
class DeveloperGuardFilterTest {

    @Test
    void offGatesNothing() {
        assertFalse(DeveloperGuardFilter.gated(DeveloperGuardScope.OFF, "/i/dsh-1/", "GET"));
        assertFalse(DeveloperGuardFilter.gated(DeveloperGuardScope.OFF, "/api/instances/dsh-1/start", "POST"));
        assertFalse(DeveloperGuardFilter.gated(DeveloperGuardScope.OFF, "/api/accounts", "POST"));
    }

    @Test
    void proxyGatesOnlyTheInstanceWebPages() {
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.PROXY, "/i/dsh-1/", "GET"));
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.PROXY, "/i/dsh-1/api/session", "POST"));
        // The instance APIs are not the proxy: they keep working.
        assertFalse(DeveloperGuardFilter.gated(DeveloperGuardScope.PROXY, "/api/instances/dsh-1/start", "POST"));
    }

    @Test
    void instanceLevelAddsTheMutationVerbs() {
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.INSTANCE, "/i/dsh-1/", "GET"));
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.INSTANCE, "/api/instances/dsh-1/start", "POST"));
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.INSTANCE, "/api/instances/dsh-1", "DELETE"));
        // Reads stay open, and so does the developer page that explains the gate.
        assertFalse(DeveloperGuardFilter.gated(DeveloperGuardScope.INSTANCE, "/api/instances", "GET"));
        assertFalse(DeveloperGuardFilter.gated(DeveloperGuardScope.INSTANCE, "/api/developer/status", "GET"));
    }

    @Test
    void allLevelGatesEveryApiExceptTheAllowlist() {
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.ALL, "/api/instances", "GET"));
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.ALL, "/api/accounts", "POST"));
        // The minimum a browser needs to log in, elevate and read the status.
        assertFalse(DeveloperGuardFilter.gated(DeveloperGuardScope.ALL, "/api/health", "GET"));
        assertFalse(DeveloperGuardFilter.gated(DeveloperGuardScope.ALL, "/api/auth/login", "POST"));
        assertFalse(DeveloperGuardFilter.gated(DeveloperGuardScope.ALL, "/api/developer/elevate", "POST"));
    }

    @Test
    void cleartextRemoteOnlyForcesAllWhenAPasswordExists() {
        // A fresh HTTP panel has nobody to ask for a password; forcing ALL
        // would lock settings, TLS and Node behind an unset password.
        assertEquals(DeveloperGuardScope.OFF,
                DeveloperGuardFilter.effectiveScope(DeveloperGuardScope.OFF, false, false, false));
        assertEquals(DeveloperGuardScope.INSTANCE,
                DeveloperGuardFilter.effectiveScope(DeveloperGuardScope.INSTANCE, false, false, false));
        // With a password the second factor is usable, so the promotion applies.
        assertEquals(DeveloperGuardScope.ALL,
                DeveloperGuardFilter.effectiveScope(DeveloperGuardScope.OFF, false, false, true));
        // TLS and loopback are not promoted at all.
        assertEquals(DeveloperGuardScope.OFF,
                DeveloperGuardFilter.effectiveScope(DeveloperGuardScope.OFF, true, false, true));
        assertEquals(DeveloperGuardScope.OFF,
                DeveloperGuardFilter.effectiveScope(DeveloperGuardScope.OFF, false, true, true));
    }

    @Test
    void tlsBootstrapCoversCertificateManagementOnly() {
        // The chicken-and-egg escape hatch: a cleartext panel must reach these
        // to stop being cleartext.
        assertTrue(DeveloperGuardFilter.tlsBootstrapPath("/api/settings/tls"));
        assertTrue(DeveloperGuardFilter.tlsBootstrapPath("/api/settings/tls/self-signed"));
        assertTrue(DeveloperGuardFilter.tlsBootstrapPath("/api/settings/certificates"));
        assertTrue(DeveloperGuardFilter.tlsBootstrapPath("/api/settings/certificates/abc/activate"));
        assertTrue(DeveloperGuardFilter.tlsBootstrapPath("/api/settings/acme"));
        assertTrue(DeveloperGuardFilter.tlsBootstrapPath("/api/settings/dns-credentials"));
        // Everything else keeps the normal gate: this is not a general hole.
        assertFalse(DeveloperGuardFilter.tlsBootstrapPath("/api/instances"));
        assertFalse(DeveloperGuardFilter.tlsBootstrapPath("/api/settings/download-source"));
        assertFalse(DeveloperGuardFilter.tlsBootstrapPath("/api/node/install"));
    }

    @Test
    void emergencyStopFreezesPagesTerminalsAndStarts() {
        assertTrue(DeveloperGuardFilter.blockedByEmergency("/i/dsh-1/", "GET"));
        assertTrue(DeveloperGuardFilter.blockedByEmergency("/api/instances/dsh-1/terminal", "POST"));
        assertTrue(DeveloperGuardFilter.blockedByEmergency("/api/instances/dsh-1/start", "POST"));
        assertTrue(DeveloperGuardFilter.blockedByEmergency("/api/packs/install", "POST"));
        // Reads and the developer routes stay reachable: the status has to be
        // readable and the release button has to work, or the stop is a brick.
        assertFalse(DeveloperGuardFilter.blockedByEmergency("/api/instances", "GET"));
        assertFalse(DeveloperGuardFilter.blockedByEmergency("/api/developer/estop/release", "POST"));
        assertFalse(DeveloperGuardFilter.blockedByEmergency("/api/health", "GET"));
        // Static assets are not under /api and not under /i: the panel still loads.
        assertFalse(DeveloperGuardFilter.blockedByEmergency("/", "GET"));
    }

    @Test
    void piNativeSurfaceIsGatedLikeInstanceProxy() {
        assertFalse(DeveloperGuardFilter.gated(DeveloperGuardScope.OFF, "/pi/abc", "GET"));
        assertFalse(DeveloperGuardFilter.gated(DeveloperGuardScope.OFF, "/api/pi-native/abc/command", "POST"));
        assertFalse(DeveloperGuardFilter.gated(DeveloperGuardScope.PROXY, "/plugins", "GET"));

        for (DeveloperGuardScope scope : new DeveloperGuardScope[]{
                DeveloperGuardScope.PROXY, DeveloperGuardScope.INSTANCE, DeveloperGuardScope.ALL}) {
            assertTrue(DeveloperGuardFilter.gated(scope, "/pi/abc", "GET"), scope.name());
            assertTrue(DeveloperGuardFilter.gated(scope, "/api/pi-native/abc/bootstrap", "GET"), scope.name());
            assertTrue(DeveloperGuardFilter.gated(scope, "/api/pi-native/abc/command", "POST"), scope.name());
            assertTrue(DeveloperGuardFilter.gated(scope, "/api/pi-native/abc/workspace", "POST"), scope.name());
            assertTrue(DeveloperGuardFilter.gated(scope, "/api/pi-native/abc/auth", "DELETE"), scope.name());
        }

        assertTrue(DeveloperGuardFilter.blockedByEmergency("/pi/abc", "GET"));
        assertTrue(DeveloperGuardFilter.blockedByEmergency("/api/pi-native/abc/command", "POST"));
        assertFalse(DeveloperGuardFilter.blockedByEmergency("/api/pi-native/abc/info", "GET"));

        assertTrue(AgentScopes.forbidden("GET", "/api/pi-native/abc/bootstrap"));
        assertTrue(AgentScopes.forbidden("POST", "/api/pi-native/abc/command"));
        assertTrue(AgentScopes.forbidden("DELETE", "/api/pi-native/abc/auth"));
    }

    @Test
    void rescueAgentIsPolicedAtEveryGuardScope() {
        // OFF changes nothing.
        assertFalse(DeveloperGuardFilter.gated(DeveloperGuardScope.OFF, "/rescue", "GET"));
        assertFalse(DeveloperGuardFilter.gated(DeveloperGuardScope.OFF, "/rescue/chat", "GET"));
        assertFalse(DeveloperGuardFilter.gated(DeveloperGuardScope.OFF, "/api/rescue/start", "POST"));

        // Even the basic PROXY scope must gate the rescue page AND its whole API:
        // otherwise the page could be bypassed by calling /api/rescue directly.
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.PROXY, "/rescue", "GET"));
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.PROXY, "/rescue/chat", "GET"));
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.PROXY, "/api/rescue/status", "GET"));
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.PROXY, "/api/rescue/bootstrap", "GET"));
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.PROXY, "/api/rescue/start", "POST"));
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.PROXY, "/api/rescue/sessions/abc/stream", "GET"));

        // INSTANCE gates every rescue route too.
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.INSTANCE, "/rescue", "GET"));
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.INSTANCE, "/rescue/chat", "GET"));
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.INSTANCE, "/api/rescue/start", "POST"));
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.INSTANCE, "/api/rescue/stop", "POST"));
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.INSTANCE, "/api/rescue/policy", "PUT"));
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.INSTANCE, "/api/rescue/sessions/abc/messages", "POST"));
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.INSTANCE, "/api/rescue/sessions/abc/approval", "POST"));
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.INSTANCE, "/api/rescue/checkpoints/restore", "POST"));
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.INSTANCE, "/api/rescue/status", "GET"));

        // ALL gates rescue reads too.
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.ALL, "/api/rescue/status", "GET"));
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.ALL, "/api/rescue/sessions/abc/stream", "GET"));
    }

    @Test
    void emergencyStopFreezesTheRescueAgent() {
        assertTrue(DeveloperGuardFilter.blockedByEmergency("/rescue", "GET"));
        assertTrue(DeveloperGuardFilter.blockedByEmergency("/rescue/chat", "GET"));
        assertTrue(DeveloperGuardFilter.blockedByEmergency("/api/rescue/start", "POST"));
        assertTrue(DeveloperGuardFilter.blockedByEmergency("/api/rescue/sessions/abc/messages", "POST"));
        assertFalse(DeveloperGuardFilter.blockedByEmergency("/api/rescue/status", "GET"));
    }

    @Test
    void externalAgentTokensAreClosedToTheRescueAgent() {
        // Even a fully-scoped external agent token can never drive the rescue
        // agent or flip its developer-mode switch.
        assertTrue(AgentScopes.forbidden("GET", "/api/rescue/status"));
        assertTrue(AgentScopes.forbidden("GET", "/api/rescue/bootstrap"));
        assertTrue(AgentScopes.forbidden("GET", "/api/rescue/sessions/abc"));
        assertTrue(AgentScopes.forbidden("POST", "/api/rescue/start"));
        assertTrue(AgentScopes.forbidden("PUT", "/api/rescue/policy"));
        assertTrue(AgentScopes.forbidden("POST", "/api/rescue/sessions/abc/messages"));
        assertTrue(AgentScopes.forbidden("POST", "/api/rescue/"));
    }

    @Test
    void minimaxWorkbenchIsPolicedAtEveryGuardScope() {
        assertFalse(DeveloperGuardFilter.gated(DeveloperGuardScope.OFF, "/minimax/abc", "GET"));
        assertFalse(DeveloperGuardFilter.gated(DeveloperGuardScope.OFF, "/api/minimax/abc/start", "POST"));

        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.PROXY, "/minimax/abc", "GET"));
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.PROXY, "/api/minimax/abc/status", "GET"));
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.PROXY, "/api/minimax/abc/start", "POST"));
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.PROXY,
                "/api/minimax/abc/http/minimax-desktop/api/v1/session/x/message", "POST"));

        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.INSTANCE,
                "/api/minimax/abc/http/minimax-desktop/api/v1/models/select", "POST"));
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.INSTANCE,
                "/api/minimax/abc/status", "GET"));
        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.INSTANCE, "/minimax/abc", "GET"));

        assertTrue(DeveloperGuardFilter.gated(DeveloperGuardScope.ALL, "/api/minimax/abc/status", "GET"));
        assertTrue(DeveloperGuardFilter.blockedByEmergency("/minimax/abc", "GET"));
        assertTrue(DeveloperGuardFilter.blockedByEmergency("/api/minimax/abc/start", "POST"));
        assertFalse(DeveloperGuardFilter.blockedByEmergency("/api/minimax/abc/status", "GET"));
        // The servlet lets POST stop through while the rest of the workbench is
        // frozen; the filter must not turn that answer into a 503 first.
        assertFalse(DeveloperGuardFilter.blockedByEmergency("/api/minimax/abc/stop", "POST"));
        assertTrue(DeveloperGuardFilter.blockedByEmergency("/api/minimax/abc/restart", "POST"));
        assertTrue(DeveloperGuardFilter.blockedByEmergency(
                "/api/minimax/abc/http/mavis/api/permission/batch-reply", "POST"));
        assertFalse(DeveloperGuardFilter.isMiniMaxStop("/api/minimax/abc/stop/", "POST"));
        assertFalse(DeveloperGuardFilter.isMiniMaxStop("/api/minimax/abc/stop", "GET"));

        assertTrue(AgentScopes.forbidden("GET", "/api/minimax/abc/status"));
        assertTrue(AgentScopes.forbidden("POST", "/api/minimax/abc/start"));
    }
}
