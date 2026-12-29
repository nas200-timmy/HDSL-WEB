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
