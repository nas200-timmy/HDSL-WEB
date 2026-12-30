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
package org.jackhuang.hmcl.web.terminal;

import jakarta.servlet.http.HttpServletRequest;
import org.jackhuang.hmcl.web.auth.AuthFilter;
import org.jackhuang.hmcl.web.developer.AgentScopes;
import org.jackhuang.hmcl.web.developer.DeveloperElevation;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// An agent grant can only attach to an MC console, so it must be refused before an instance
/// terminal stops the web runtime and spawns a PTY it could never attach to.
class InstanceTerminalAgentGateTest {

    private static HttpServletRequest requestWithGrant(DeveloperElevation.AgentGrant grant) {
        return (HttpServletRequest) Proxy.newProxyInstance(
                HttpServletRequest.class.getClassLoader(),
                new Class<?>[]{HttpServletRequest.class},
                (proxy, method, args) -> {
                    if ("getAttribute".equals(method.getName())
                            && AuthFilter.AGENT_GRANT_ATTRIBUTE.equals(args[0])) {
                        return grant;
                    }
                    return null;
                });
    }

    @Test
    void agentGrantIsRefusedBeforeAnythingStopsOrSpawns() {
        DeveloperElevation store = new DeveloperElevation();
        store.elevate(DeveloperElevation.key("session-1", null));
        String token = store.mintAgentToken("bot", Set.of(AgentScopes.INSTANCES), "dsh/test",
                Duration.ofMinutes(10), null, DeveloperElevation.MintedBy.SESSION);
        DeveloperElevation.AgentGrant grant = store.agentGrant(token);
        assertNotNull(grant);

        // Every dependency left null on purpose: reaching any of them would NPE instead of Refused.
        InstanceTerminal terminal = new InstanceTerminal(null, null, null, null, null, null, null);
        InstanceTerminal.Refused refused = assertThrows(InstanceTerminal.Refused.class,
                () -> terminal.authorize(requestWithGrant(grant)));
        assertEquals(403, refused.status());
        assertTrue(refused.getMessage().contains("agent_terminal_scope_refused"), refused.getMessage());
    }
}
