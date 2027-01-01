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
package org.jackhuang.hmcl.web.minimax;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jackhuang.hmcl.web.config.ServerConfig;
import org.jackhuang.hmcl.web.emergency.EmergencyStop;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.io.StringWriter;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MiniMaxWebApiServletTest {

    @TempDir
    Path dataDir;

    @Test
    void emergencyFreezesStartAndProxyButStillAllowsStopAndStatus() throws Exception {
        ServerConfig config = new ServerConfig();
        config.dataDir = dataDir;
        EmergencyStop emergency = new EmergencyStop();
        MiniMaxAppServerManager manager = new MiniMaxAppServerManager(config, emergency, (b, i) -> { });
        MiniMaxWebApiServlet servlet = new MiniMaxWebApiServlet(manager, emergency);
        try {
            assertTrue(emergency.engage("test", "unit test", Instant.now()));

            FakeResp start = call(servlet, "POST", "/inst-x/start");
            assertEquals(503, start.status);
            assertTrue(start.body().contains("紧急停机中"), start.body());

            FakeResp proxy = call(servlet, "POST", "/inst-x/http/minimax-desktop/api/v1/session");
            assertEquals(503, proxy.status);
            assertTrue(proxy.body().contains("紧急停机中"), proxy.body());

            FakeResp stop = call(servlet, "POST", "/inst-x/stop");
            assertEquals(404, stop.status);
            assertTrue(stop.body().contains("实例不存在"), stop.body());

            FakeResp status = call(servlet, "GET", "/inst-x/status");
            assertEquals(404, status.status);
            assertTrue(status.body().contains("实例不存在"), status.body());
        } finally {
            manager.closeAll();
        }
    }

    @Test
    void stopAllRunningHookIsIdempotentAndDoesNotDisableManager() {
        ServerConfig config = new ServerConfig();
        config.dataDir = dataDir;
        EmergencyStop emergency = new EmergencyStop();
        MiniMaxAppServerManager manager = new MiniMaxAppServerManager(config, emergency, (b, i) -> { });
        try {
            manager.stopAllRunning();
            emergency.onEngage(manager::stopAllRunning);
            assertTrue(emergency.engage("test", "unit test", Instant.now()));
            assertTrue(emergency.isEngaged());
            manager.stopAllRunning();
        } finally {
            manager.closeAll();
        }
    }

    private static FakeResp call(MiniMaxWebApiServlet servlet, String method, String pathInfo) throws Exception {
        FakeResp resp = new FakeResp();
        HttpServletRequest req = (HttpServletRequest) Proxy.newProxyInstance(
                HttpServletRequest.class.getClassLoader(), new Class<?>[]{HttpServletRequest.class},
                (p, m, args) -> switch (m.getName()) {
                    case "getMethod" -> method;
                    case "getPathInfo" -> pathInfo;
                    case "getRequestURI" -> "/api/minimax" + pathInfo;
                    case "getInputStream" -> new jakarta.servlet.ServletInputStream() {
                        private final ByteArrayInputStream in = new ByteArrayInputStream(new byte[0]);

                        @Override public int read() { return in.read(); }
                        @Override public boolean isFinished() { return in.available() == 0; }
                        @Override public boolean isReady() { return true; }
                        @Override public void setReadListener(jakarta.servlet.ReadListener l) { }
                    };
                    case "getHeader" -> null;
                    case "getParameter" -> null;
                    case "toString" -> "FakeReq[" + method + " " + pathInfo + "]";
                    default -> defaultValue(m.getReturnType());
                });
        servlet.service(req, resp.raw);
        return resp;
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == int.class || type == long.class || type == short.class || type == byte.class) return 0;
        return null;
    }

    private static final class FakeResp {
        int status = 200;
        final StringWriter buffer = new StringWriter();
        final java.io.PrintWriter writer = new java.io.PrintWriter(buffer);
        final HttpServletResponse raw;

        FakeResp() {
            raw = (HttpServletResponse) Proxy.newProxyInstance(
                    HttpServletResponse.class.getClassLoader(), new Class<?>[]{HttpServletResponse.class},
                    (proxy, m, args) -> switch (m.getName()) {
                        case "setStatus" -> {
                            status = (Integer) args[0];
                            yield null;
                        }
                        case "getStatus" -> status;
                        case "getWriter" -> writer;
                        case "getCharacterEncoding" -> StandardCharsets.UTF_8.name();
                        case "toString" -> "FakeResp";
                        default -> defaultValue(m.getReturnType());
                    });
        }

        String body() {
            writer.flush();
            return buffer.toString();
        }
    }
}
