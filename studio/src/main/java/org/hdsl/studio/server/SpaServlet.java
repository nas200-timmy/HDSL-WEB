package org.hdsl.studio.server;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;

/**
 * Serves the SPA from the classpath (/webapp, built by vite with `base: './'`).
 * Asset requests hit real resources; everything else falls back to index.html
 * so the same jar works under any mount point (docs/studio.md §0 boundary 2 —
 * the panel strips the /i/<id> prefix, and the page only ever uses relative
 * URLs, so nothing here knows or cares about the mount point).
 */
public final class SpaServlet extends HttpServlet {

    private static final String ROOT = "/webapp";
    private static final Map<String, String> MIME = Map.of(
            ".html", "text/html; charset=utf-8",
            ".js", "text/javascript; charset=utf-8",
            ".css", "text/css; charset=utf-8",
            ".json", "application/json; charset=utf-8",
            ".png", "image/png",
            ".webp", "image/webp",
            ".svg", "image/svg+xml",
            ".ico", "image/x-icon",
            ".woff2", "font/woff2",
            ".mp4", "video/mp4");

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String path = req.getPathInfo() == null ? "/" : req.getPathInfo();
        if (path.contains("..")) {
            res.sendError(400);
            return;
        }
        String resource = ROOT + (path.equals("/") ? "/index.html" : path);
        if (!exists(resource)) resource = ROOT + "/index.html"; // SPA fallback

        res.setContentType(mime(resource));
        // Vite hashes asset filenames → cache forever; index.html never.
        if (resource.startsWith(ROOT + "/assets/")) {
            res.setHeader("Cache-Control", "public, max-age=31536000, immutable");
        } else {
            res.setHeader("Cache-Control", "no-cache");
        }
        res.setHeader("X-Content-Type-Options", "nosniff");
        try (InputStream in = getClass().getResourceAsStream(resource)) {
            in.transferTo(res.getOutputStream());
        }
    }

    private static boolean exists(String resource) {
        try (InputStream in = SpaServlet.class.getResourceAsStream(resource)) {
            return in != null;
        } catch (IOException e) {
            return false;
        }
    }

    private static String mime(String resource) {
        int dot = resource.lastIndexOf('.');
        if (dot >= 0) {
            String m = MIME.get(resource.substring(dot));
            if (m != null) return m;
        }
        return "application/octet-stream";
    }
}
