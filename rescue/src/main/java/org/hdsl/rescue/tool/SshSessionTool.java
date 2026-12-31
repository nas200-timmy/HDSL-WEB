/*
 * HDSL Rescue — SshSession tool: use persistent SSH cards with password-free model context.
 */
package org.hdsl.rescue.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.hdsl.rescue.core.SshSessionBridge;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.Nullable;

/// Gives the model a handle to persistent SSH cards on the panel:
/// - list: discover ready cards (also recovers sessionIds after compaction);
/// - exec/read/send/interrupt: work on an established session (interrupt sends Ctrl-C
///   without dropping the connection);
/// - connect: connect using credentials the user just gave in chat (secrets are
///   consumed in memory, never persisted or echoed back);
/// - disconnect: request closing a connection — PermissionGate forces human approval
///   in EVERY mode (including YOLO and allow rules).
public final class SshSessionTool implements Tool {

    private final @Nullable SshSessionBridge bridge;
    private final @Nullable String callerSessionId;

    public SshSessionTool(@Nullable SshSessionBridge bridge) {
        this(bridge, null);
    }

    public SshSessionTool(@Nullable SshSessionBridge bridge, @Nullable String callerSessionId) {
        this.bridge = bridge;
        this.callerSessionId = callerSessionId;
    }

    public String describeSession(String sessionId) {
        return bridge == null ? sessionId : bridge.describeCard(sessionId);
    }

    @Override public String name() { return "SshSession"; }

    @Override public String description() {
        return "Use persistent SSH sessions shown on the panel's SSH host cards (outbound only, never an SSH server). "
                + "Prefer list first to see already-connected cards (sessionId, server, state, cwd, current command). "
                + "exec runs a command on the SAME logged-in shell so cd, env and login state persist across calls; "
                + "when a long command hits timeoutSeconds it returns still_running without dropping the link (use read to poll, "
                + "interrupt to send Ctrl-C, or send to provide input). interrupt never closes the SSH link. "
                + "SFTP over the same card is built in: use action=sftp_ls (remotePath) to list remote files, upload (localPath, remotePath) "
                + "and download (remotePath, localPath) to transfer files directly without base64 or manual scp. "
                + "If the user gave credentials directly in their chat message (IP/domain, username, password or private-key path + "
                + "passphrase), call connect with them: a persistent SSH card is added on the page with a success state and the "
                + "result includes cardVisible=true and reportToUser. Passwords/passphrases are used in memory only and never echoed. "
                + "The model CANNOT close cards by itself: disconnect always asks a human for one-time approval (even in auto mode); "
                + "the human can also press the card's Stop button anytime, which disconnects immediately and forbids auto-reconnect. "
                + "Never attempt Bash ssh or plain `ssh` interactive logins for remote work when SshSession is available. "
                + "Cards connected manually by the user are shared for all chats; cards you connect are only visible/usable by this chat. "
                + "If a call returns error=ssh_busy, another session is currently operating this connection—do not force concurrent commands, wait and retry later.";
    }

    @Override public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        JsonObject action = ToolSupport.prop("string", "Action to perform");
        JsonArray allowed = new JsonArray();
        for (String a : new String[]{"list", "exec", "read", "send", "interrupt", "connect", "disconnect", "sftp_ls", "upload", "download"}) allowed.add(a);
        action.add("enum", allowed);
        props.add("action", action);
        props.add("sessionId", ToolSupport.prop("string", "Session/card id from list or connect result (required for exec/read/send/interrupt/disconnect)"));
        props.add("command", ToolSupport.prop("string", "Shell command to run on the persistent remote shell (for exec)"));
        props.add("timeoutSeconds", ToolSupport.prop("integer", "Exec wait timeout in seconds (default 30, max 300). On timeout connection stays alive."));
        props.add("input", ToolSupport.prop("string", "Text to send to an interactive program (for send)"));
        props.add("host", ToolSupport.prop("string", "Target IP or domain (for connect with user-supplied credentials)"));
        props.add("port", ToolSupport.prop("integer", "SSH port (default 22)"));
        props.add("username", ToolSupport.prop("string", "Login username (for connect)"));
        props.add("authType", ToolSupport.prop("string", "Authentication: password or publickey (for connect)"));
        props.add("password", ToolSupport.prop("string", "Login password (only when user gave it in chat; memory-only, never persisted)"));
        props.add("keyPath", ToolSupport.prop("string", "Absolute path to private key file on this host (publickey auth)"));
        props.add("passphrase", ToolSupport.prop("string", "Private-key passphrase if encrypted (memory-only, never persisted)"));
        props.add("backend", ToolSupport.prop("string", "Backend: auto (default, pure-Java JSch), java, or system (system OpenSSH)"));
        props.add("localPath", ToolSupport.prop("string", "Local file path on the panel host (for upload / download; must not point at credential stores or panel private secrets)"));
        props.add("remotePath", ToolSupport.prop("string", "Remote file or directory path on the SSH server (for sftp_ls / upload / download)"));
        props.add("overwrite", ToolSupport.prop("boolean", "For upload: allow overwriting an existing remote file (default false; the call fails with remote_file_exists instead of clobbering)"));
        props.add("reason", ToolSupport.prop("string", "Why disconnect was requested (shown to the human approver)"));
        return ToolSupport.objectSchema(props, "action");
    }

    @Override public boolean mutates() { return true; }

    @Override public String execute(JsonObject args, ToolContext ctx) throws ToolException {
        if (bridge == null) {
            throw new ToolException("SSH session bridge is not available in this host (use the panel Rescue workbench)");
        }
        String action = ToolSupport.str(args, "action");
        if (action == null || action.isBlank()) throw new ToolException("action is required");
        switch (action.trim()) {
            case "list" -> { return bridge.listForModel(callerSessionId); }
            case "exec" -> {
                String sid = required(args, "sessionId");
                String cmd = required(args, "command");
                long timeout = Math.max(1, Math.min(300, ToolSupport.intOr(args, "timeoutSeconds", 30))) * 1000L;
                return bridge.exec(sid, cmd, timeout, callerSessionId);
            }
            case "read" -> {
                String sid = required(args, "sessionId");
                return bridge.read(sid, 12000, callerSessionId);
            }
            case "send" -> {
                String sid = required(args, "sessionId");
                return bridge.send(sid, ToolSupport.str(args, "input") == null ? "" : ToolSupport.str(args, "input"), callerSessionId);
            }
            case "interrupt" -> { return bridge.interrupt(required(args, "sessionId"), callerSessionId); }
            case "connect" -> { return bridge.connectForModel(args, callerSessionId); }
            case "sftp_ls" -> { return bridge.sftpList(required(args, "sessionId"), ToolSupport.str(args, "remotePath"), callerSessionId); }
            case "upload" -> {
                boolean overwrite = args.has("overwrite") && args.get("overwrite").isJsonPrimitive() && args.get("overwrite").getAsBoolean();
                return bridge.sftpUpload(required(args, "sessionId"), required(args, "localPath"), required(args, "remotePath"), overwrite, callerSessionId);
            }
            case "download" -> {
                return bridge.sftpDownload(required(args, "sessionId"), required(args, "remotePath"), required(args, "localPath"), callerSessionId);
            }
            case "disconnect" -> {
                // Execution reaches here ONLY after human approval (PermissionGate forces ASK).
                return bridge.disconnectByModel(required(args, "sessionId"), ToolSupport.str(args, "reason"), callerSessionId);
            }
            default -> throw new ToolException("Unknown SshSession action: " + action);
        }
    }

    private static String required(JsonObject args, String key) throws ToolException {
        String v = ToolSupport.str(args, key);
        if (v == null || v.isBlank()) throw new ToolException(key + " is required for this action");
        return v;
    }

    /// Whether this specific SshSession call mutates the remote session or link state
    /// (used by PermissionGate and Plan mode).
    public static boolean isMutatingCall(@Nullable JsonObject args) {
        String a = args != null && args.has("action") && args.get("action").isJsonPrimitive()
                ? args.get("action").getAsString() : "";
        if ("list".equals(a) || "read".equals(a) || "sftp_ls".equals(a)) return false;
        if ("exec".equals(a)) {
            String cmd = args != null && args.has("command") && args.get("command").isJsonPrimitive()
                    ? args.get("command").getAsString() : "";
            return !org.hdsl.rescue.core.ShellPolicy.isReadOnlyCommand(cmd);
        }
        return true; // send, interrupt, connect, disconnect
    }

    public static @Nullable String disconnectTargetLabel(@Nullable JsonObject args) {
        return args != null && args.has("sessionId") && args.get("sessionId").isJsonPrimitive()
                ? args.get("sessionId").getAsString() : null;
    }
}
