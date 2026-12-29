/*
 * HDSL Rescue — bridge from the SshSession tool to the panel's SSH host manager.
 */
package org.hdsl.rescue.core;

import com.google.gson.JsonObject;
import org.jetbrains.annotations.Nullable;

/// Host-side bridge for the SshSession tool. The model can use an established
/// SSH session, connect on behalf of credentials the user just gave in chat, or
/// request a disconnect (which the permission gate ALWAYS forces through human
/// approval). The bridge NEVER returns or persists passwords/passphrases.
public interface SshSessionBridge {

    /// Returns card summaries for the model: sessionId, target, state, cwd,
    /// runningCommand, keyPath (no password/passphrase ever).
    String listForModel();

    /// Connects using credentials supplied by the model from the user's message.
    /// Must NOT persist plaintext secrets into the history table.
    String connectForModel(JsonObject args);

    /// Executes a command on an established session. Returns a JSON object string.
    String exec(String sessionId, String command, long timeoutMillis);

    String read(String sessionId, int maxChars);

    String send(String sessionId, String input);

    String interrupt(String sessionId);

    /// Called ONLY after human approval of `disconnect` (enforced by PermissionGate).
    String disconnectByModel(String sessionId, @Nullable String reason);

    // 带调用方会话标识的重载：区分「人手动连接的全局共享卡」与「某对话模型代连的卡」。
    // callerSessionId 为 null（非会话内部调用）时兼容旧行为全部可见可用。
    default String listForModel(@Nullable String callerSessionId) { return listForModel(); }
    default String connectForModel(JsonObject args, @Nullable String callerSessionId) { return connectForModel(args); }
    default String exec(String sessionId, String command, long timeoutMillis, @Nullable String callerSessionId) {
        return exec(sessionId, command, timeoutMillis);
    }
    default String read(String sessionId, int maxChars, @Nullable String callerSessionId) { return read(sessionId, maxChars); }
    default String send(String sessionId, String input, @Nullable String callerSessionId) { return send(sessionId, input); }
    default String interrupt(String sessionId, @Nullable String callerSessionId) { return interrupt(sessionId); }
    default String disconnectByModel(String sessionId, @Nullable String reason, @Nullable String callerSessionId) {
        return disconnectByModel(sessionId, reason);
    }

    /// 审批卡展示用的目标与当前命令摘要（不含凭据）；默认退回 sessionId。
    default String describeCard(String sessionId) { return sessionId; }

    // SFTP 文件传输（复用已连接 SSH 卡片通道，不存凭据）
    default String sftpList(String sessionId, String remotePath, @Nullable String callerSessionId) {
        return "{\"error\":\"sftp_unsupported\",\"message\":\"当前桥接未实现 SFTP\"}";
    }
    default String sftpUpload(String sessionId, String localPath, String remotePath, @Nullable String callerSessionId) {
        return "{\"error\":\"sftp_unsupported\",\"message\":\"当前桥接未实现 SFTP\"}";
    }
    default String sftpUpload(String sessionId, String localPath, String remotePath, boolean overwrite, @Nullable String callerSessionId) {
        return sftpUpload(sessionId, localPath, remotePath, callerSessionId);
    }
    default String sftpDownload(String sessionId, String remotePath, String localPath, @Nullable String callerSessionId) {
        return "{\"error\":\"sftp_unsupported\",\"message\":\"当前桥接未实现 SFTP\"}";
    }

    /// Sanitizes tool arguments JSON so password/passphrase are never persisted in
    /// session JSONL, SSE broadcasts, approval cards or audit logs. Used by AgentLoop.
    static JsonObject sanitizeArgs(JsonObject args) {
        if (args == null) return new JsonObject();
        JsonObject copy = args.deepCopy();
        for (String key : new String[]{"password", "passphrase", "keyPassword"}) {
            if (copy.has(key) && !copy.get(key).isJsonNull()) {
                copy.addProperty(key, "\u2022\u2022\u2022\u2022\u2022\u2022");
            }
        }
        return copy;
    }
}
