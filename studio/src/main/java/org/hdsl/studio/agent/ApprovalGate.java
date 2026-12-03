package org.hdsl.studio.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 人工审批门（参考 Kimi Code 的审批卡）：敏感工具调用先挂起，等用户在界面上
 * 批准/本会话批准/拒绝/拒绝并说明。拒绝理由会作为工具结果回给模型。
 * 超时或进程重启都按「拒绝」处理（fail closed）；待审批项只在内存里。
 */
public final class ApprovalGate {

    /** 一次决定：是否放行、拒绝理由、是否本会话免问。 */
    public record Decision(boolean approved, String feedback) {}

    /** 工具拿到的回调；context 是给审批人看的结构化信息（command/cwd/purpose）。 */
    public interface Gate {
        Decision request(String tool, String summary, JsonObject context);
    }

    public static final class Registry {

        public record Pending(String id, String tool, String summary, JsonObject context,
                              long createdAt) {}

        private final Map<String, CompletableFuture<Decision>> futures = new ConcurrentHashMap<>();
        private final Map<String, Pending> pendings = new ConcurrentHashMap<>();
        private final Set<String> sessionApproved = ConcurrentHashMap.newKeySet();

        private static String sessionKey(String tool, JsonObject context) {
            return tool + "|" + context;
        }

        public boolean isSessionApproved(String tool, JsonObject context) {
            return sessionApproved.contains(sessionKey(tool, context));
        }

        public Pending open(String tool, String summary, JsonObject context) {
            String id = UUID.randomUUID().toString();
            Pending pending = new Pending(id, tool, summary, context, System.currentTimeMillis());
            pendings.put(id, pending);
            futures.put(id, new CompletableFuture<>());
            return pending;
        }

        public Decision await(String id, long timeoutMillis) {
            CompletableFuture<Decision> future = futures.get(id);
            if (future == null) return new Decision(false, "");
            try {
                Decision d = future.get(timeoutMillis, TimeUnit.MILLISECONDS);
                return d == null ? new Decision(false, "") : d;
            } catch (Exception e) {
                return new Decision(false, "");
            } finally {
                pendings.remove(id);
                futures.remove(id);
            }
        }

        public boolean resolve(String id, boolean approved, String feedback, boolean session) {
            CompletableFuture<Decision> future = futures.get(id);
            Pending pending = pendings.get(id);
            if (future == null || pending == null) return false;
            if (approved && session) {
                sessionApproved.add(sessionKey(pending.tool(), pending.context()));
            }
            return future.complete(new Decision(approved, feedback == null ? "" : feedback));
        }

        public JsonArray list() {
            JsonArray out = new JsonArray();
            for (Pending p : pendings.values()) {
                JsonObject o = new JsonObject();
                o.addProperty("id", p.id());
                o.addProperty("tool", p.tool());
                o.addProperty("summary", p.summary());
                o.add("context", p.context());
                o.addProperty("createdAt", p.createdAt());
                out.add(o);
            }
            return out;
        }
    }
}
