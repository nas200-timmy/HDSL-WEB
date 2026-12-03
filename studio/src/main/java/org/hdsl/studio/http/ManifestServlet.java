package org.hdsl.studio.http;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.hdsl.studio.config.StudioConfig;
import org.hdsl.studio.provider.MediaProvider;
import org.hdsl.studio.provider.ProviderRegistry;
import org.hdsl.studio.server.Json;

/** Self-description for the panel (docs/studio.md §1.1). */
public final class ManifestServlet extends HttpServlet {

    private final StudioConfig config;
    private final ProviderRegistry providers;
    private final String version;

    public ManifestServlet(StudioConfig config, ProviderRegistry providers, String version) {
        this.config = config;
        this.providers = providers;
        this.version = version;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        JsonObject o = new JsonObject();
        o.addProperty("id", "hdsl-studio");
        o.addProperty("version", version);
        o.addProperty("mode", config.mode().name());
        // 顶栏预算显示（docs/studio.md §9.3）：与审批门（§4.4）同一组阈值。
        o.addProperty("agentApproveAboveCents", config.agentApproveAboveCents());
        o.addProperty("agentDailyCapCents", config.agentDailyCapCents());
        JsonArray caps = new JsonArray();
        for (MediaProvider p : providers.all()) {
            for (var c : p.capabilities()) caps.add(p.id() + ":" + c.name());
        }
        o.add("capabilities", caps);
        o.addProperty("providersConfigured", !providers.all().isEmpty());
        Json.ok(res, o);
    }
}
