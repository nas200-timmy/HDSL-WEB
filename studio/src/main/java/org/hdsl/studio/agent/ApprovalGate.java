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

    /**
     * 一次决定：是否放行、拒绝理由、免问范围。
     *
     * @param scope `""` 只这一次；`turn` 本轮不再问同类调用；`session` 本会话不再问；
     *              `timeout` 等审批超时（不是用户拒绝，工具据此给不同的错误码）
     */
    public record Decision(boolean approved, String feedback, String scope) {
        public Decision(boolean approved, String feedback) {
            this(approved, feedback, "");
        }
    }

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

        /**
         * 免问的键：工具 + 调用方给的 {@code scopeKey}（shell 是命令的程序名，所以批准过
         * {@code cat} 之后同类 {@code cat} 不再问，而 {@code rm} 仍会问）。没有 scopeKey
         * 就退回整个 context，等于「一模一样的调用才免问」。
         */
        public static String scopeKey(String tool, JsonObject context) {
            String key = null;
            if (context != null && context.has("scopeKey") && !context.get("scopeKey").isJsonNull()) {
                key = context.get("scopeKey").getAsString();
            }
            return tool + "|" + (key == null || key.isBlank() ? String.valueOf(context) : key);
        }

        private static String sessionKey(String tool, JsonObject context) {
            return scopeKey(tool, context);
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
            if (future == null) return new Decision(false, "", "timeout");
            try {
                Decision d = future.get(timeoutMillis, TimeUnit.MILLISECONDS);
                return d == null ? new Decision(false, "", "timeout") : d;
            } catch (Exception e) {
                // 超时按拒绝处理（fail closed），但标成 timeout：工具要给「等审批超时」
                // 而不是「用户拒绝」，否则模型会以为用户不同意它做这件事。
                return new Decision(false, "", "timeout");
            } finally {
                pendings.remove(id);
                futures.remove(id);
            }
        }

        public boolean resolve(String id, boolean approved, String feedback, String scope) {
            CompletableFuture<Decision> future = futures.get(id);
            Pending pending = pendings.get(id);
            if (future == null || pending == null) return false;
            String normalized = scope == null ? "" : scope.trim();
            if (approved && "session".equals(normalized)) {
                sessionApproved.add(sessionKey(pending.tool(), pending.context()));
            }
            return future.complete(new Decision(approved, feedback == null ? "" : feedback,
                    normalized));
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
