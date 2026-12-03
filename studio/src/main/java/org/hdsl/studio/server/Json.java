package org.hdsl.studio.server;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;

/** JSON glue shared by every /api servlet. */
public final class Json {

    public static final Gson GSON = new Gson();

    private Json() {}

    public static JsonObject body(HttpServletRequest req) throws IOException {
        StringBuilder sb = new StringBuilder();
        String line;
        var reader = req.getReader();
        while ((line = reader.readLine()) != null) sb.append(line);
        if (sb.isEmpty()) return new JsonObject();
        return GSON.fromJson(sb.toString(), JsonObject.class);
    }

    public static void ok(HttpServletResponse res, Object payload) throws IOException {
        res.setStatus(200);
        res.setContentType("application/json; charset=utf-8");
        res.getWriter().write(payload instanceof String s ? s : GSON.toJson(payload));
    }

    public static void created(HttpServletResponse res, Object payload) throws IOException {
        res.setStatus(201);
        res.setContentType("application/json; charset=utf-8");
        res.getWriter().write(GSON.toJson(payload));
    }

    /** Classified errors (docs/studio.md §6) — the class decides retryability. */
    public static void error(HttpServletResponse res, int status, String code, String message)
            throws IOException {
        res.setStatus(status);
        res.setContentType("application/json; charset=utf-8");
        JsonObject o = new JsonObject();
        o.addProperty("error", code);
        o.addProperty("message", message);
        res.getWriter().write(GSON.toJson(o));
    }
}
