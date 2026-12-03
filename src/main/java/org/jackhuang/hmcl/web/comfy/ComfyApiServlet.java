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
package org.jackhuang.hmcl.web.comfy;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jackhuang.hmcl.web.brand.Brand;
import org.jackhuang.hmcl.web.brand.BrandInstance;
import org.jackhuang.hmcl.web.brand.BrandInstanceManager;
import org.jackhuang.hmcl.web.config.ServerConfig;
import org.jackhuang.hmcl.web.http.Json;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// The ComfyUI component-selection surface, mapped at `/api/comfy/*` behind the
/// same session gate as every other `/api/*` route:
///
/// - `GET  /api/comfy/manifest` — the tree (`components.json`), the probed
///   machine profile and the recommended preselection
/// - `POST /api/comfy/plan` — `{selected: [id]}`: dependency closure,
///   conflicts, incompatible items, total size and install order; executes
///   nothing, answers 400 when the selection is not installable
/// - `POST /api/comfy/install` — `{instanceId, selected}`: re-resolves the
///   plan, then writes `<instance home>/components.json` with status
///   `pending`. The actual downloads stay in `BrandInstaller#installComfy`,
///   which owns torch, uv and the ComfyUI venv.
///
/// Conflicts and missing dependencies are never downgraded to a warning: both
/// `plan` and `install` answer 400 with the full plan attached.
@NotNullByDefault
public final class ComfyApiServlet extends HttpServlet {

    private final BrandInstanceManager instances;

    public ComfyApiServlet(ServerConfig config) {
        this.instances = new BrandInstanceManager(Brand.COMFY,
                config.dataDir.resolve("brands").resolve(Brand.COMFY.id()).resolve("instances"));
    }

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String[] segments = segments(request);
        if (segments.length == 1 && "manifest".equals(segments[0])) {
            manifest(response);
            return;
        }
        Json.error(response, HttpServletResponse.SC_NOT_FOUND, "not found");
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String[] segments = segments(request);
        if (segments.length != 1) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND, "not found");
            return;
        }
        switch (segments[0]) {
            case "plan" -> plan(request, response);
            case "install" -> install(request, response);
            default -> Json.error(response, HttpServletResponse.SC_NOT_FOUND, "not found");
        }
    }

    private void manifest(HttpServletResponse response) throws IOException {
        ComfyManifest manifest = ComfyManifest.load();
        ComfyHardware.Profile hardware = ComfyHardware.probe();
        Json.write(response, new ManifestBody(manifest.schema(), manifest.updated(),
                manifest.note(), manifest.groups(), manifest.components(), hardware,
                manifest.recommended(hardware.recommendedRuntime())));
    }

    private void plan(HttpServletRequest request, HttpServletResponse response) throws IOException {
        JsonObject body = body(request, response);
        if (body == null) {
            return;
        }
        List<String> selected = selected(body, response);
        if (selected == null) {
            return;
        }
        ComfyManifest manifest = ComfyManifest.load();
        ComfyPlan.Result plan = ComfyPlan.resolve(manifest, selected, ComfyHardware.probe());
        Json.write(response, plan.ok() ? HttpServletResponse.SC_OK
                : HttpServletResponse.SC_BAD_REQUEST, plan);
    }

    private void install(HttpServletRequest request, HttpServletResponse response) throws IOException {
        JsonObject body = body(request, response);
        if (body == null) {
            return;
        }
        String instanceId = string(body, "instanceId");
        if (instanceId == null || instanceId.isBlank()) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST, "instanceId is required");
            return;
        }
        instanceId = instanceId.strip();
        List<String> selected = selected(body, response);
        if (selected == null) {
            return;
        }
        BrandInstance instance = instances.find(instanceId);
        if (instance == null) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND,
                    "no such ComfyUI instance: " + instanceId);
            return;
        }
        if (!Brand.COMFY.id().equals(instance.brand())) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                    instanceId + " is not a ComfyUI instance");
            return;
        }
        ComfyManifest manifest = ComfyManifest.load();
        ComfyHardware.Profile hardware = ComfyHardware.probe();
        ComfyPlan.Result plan = ComfyPlan.resolve(manifest, selected, hardware);
        if (!plan.ok()) {
            // The same body as /plan: the caller can show the conflicts, not
            // just a string that dropped them.
            Json.write(response, HttpServletResponse.SC_BAD_REQUEST, plan);
            return;
        }
        Path home = instances.homeDirectory(instance);
        Path written;
        try {
            written = ComfyInstaller.write(home, instance, manifest, plan, hardware);
        } catch (IOException e) {
            LOG.warning("Could not write the ComfyUI component list for " + instanceId, e);
            Json.error(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                    "无法写入 " + home.resolve(ComfyInstaller.FILE_NAME) + "：" + e.getMessage());
            return;
        }
        LOG.info("Wrote ComfyUI component list for " + instanceId + " ("
                + plan.closure().size() + " components, " + plan.totalMb() + " MB) to " + written);
        Json.write(response, new InstallBody(true, instanceId, ComfyInstaller.STATUS_PENDING,
                written.toString(), instance.version(), plan));
    }

    private static List<String> selected(JsonObject body, HttpServletResponse response)
            throws IOException {
        JsonElement element = body.get("selected");
        if (element == null || !element.isJsonArray()) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                    "selected must be an array of component ids");
            return null;
        }
        JsonArray array = element.getAsJsonArray();
        List<String> selected = new ArrayList<>();
        for (JsonElement item : array) {
            if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
                Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                        "selected must contain only component ids");
                return null;
            }
            selected.add(item.getAsString());
        }
        if (selected.isEmpty()) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                    "selected must contain at least one component");
            return null;
        }
        return selected;
    }

    private static @Nullable JsonObject body(HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        try {
            String text = new String(request.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (text.isBlank()) {
                Json.error(response, HttpServletResponse.SC_BAD_REQUEST, "request body is required");
                return null;
            }
            JsonElement parsed = JsonParser.parseString(text);
            if (!parsed.isJsonObject()) {
                Json.error(response, HttpServletResponse.SC_BAD_REQUEST, "request body must be a JSON object");
                return null;
            }
            return parsed.getAsJsonObject();
        } catch (JsonParseException e) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST, "request body is not valid JSON");
            return null;
        }
    }

    private static @Nullable String string(JsonObject body, String name) {
        JsonElement element = body.get(name);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            return null;
        }
        return element.getAsString();
    }

    private static String[] segments(HttpServletRequest request) {
        String path = request.getPathInfo();
        if (path == null) {
            return new String[0];
        }
        String trimmed = path.replaceAll("^/+", "").replaceAll("/+$", "");
        return trimmed.isEmpty() ? new String[0] : trimmed.split("/+");
    }

    private record ManifestBody(int schema, String updated, String note,
                                List<ComfyGroup> groups, List<ComfyComponent> components,
                                ComfyHardware.Profile hardware, List<String> recommended) {
    }

    private record InstallBody(boolean ok, String instanceId, String status, String path,
                               String comfyVersion, ComfyPlan.Result plan) {
    }
}
