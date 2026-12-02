package org.hdsl.studio.http;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.stream.Stream;
import org.hdsl.studio.server.Json;

/** /api/logs — 面板页直接看 Studio 自己的日志尾部。 */
public final class LogsServlet extends HttpServlet {

    private final Path logsDir;

    public LogsServlet(Path dataDir) {
        // 面板启动时会把实例日志文件路径交过来；独立运行时退回 <data>/logs。
        String explicit = System.getenv("HDSL_STUDIO_LOG_FILE");
        this.logsDir = explicit == null || explicit.isBlank()
                ? dataDir.resolve("logs") : Path.of(explicit).getParent();
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        int tail = 200;
        String raw = req.getParameter("tail");
        if (raw != null) {
            try {
                tail = Math.max(1, Math.min(2000, Integer.parseInt(raw.trim())));
            } catch (NumberFormatException ignored) {
            }
        }
        Path file = newest();
        JsonObject body = new JsonObject();
        if (file == null) {
            body.addProperty("file", "");
            body.add("lines", new JsonArray());
            Json.ok(res, body);
            return;
        }
        Deque<String> lines = new ArrayDeque<>(tail);
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (lines.size() == tail) lines.removeFirst();
            lines.addLast(line);
        }
        JsonArray out = new JsonArray();
        for (String line : lines) out.add(line);
        body.addProperty("file", file.getFileName().toString());
        body.add("lines", out);
        Json.ok(res, body);
    }

    private Path newest() {
        if (!Files.isDirectory(logsDir)) return null;
        try (Stream<Path> stream = Files.list(logsDir)) {
            return stream.filter(Files::isRegularFile)
                    .max(Comparator.comparingLong(p -> p.toFile().lastModified()))
                    .orElse(null);
        } catch (IOException e) {
            return null;
        }
    }
}
