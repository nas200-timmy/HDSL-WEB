package org.hdsl.studio.http;

import com.google.gson.JsonObject;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.hdsl.studio.server.Json;

/** Readiness probe for whoever launched us (docs/studio.md §1.1). */
public final class HealthServlet extends HttpServlet {

    private final long startedAt = System.currentTimeMillis();
    private final String version;

    public HealthServlet(String version) {
        this.version = version;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        JsonObject o = new JsonObject();
        o.addProperty("status", "ok");
        o.addProperty("version", version);
        o.addProperty("uptimeMs", System.currentTimeMillis() - startedAt);
        Json.ok(res, o);
    }
}
