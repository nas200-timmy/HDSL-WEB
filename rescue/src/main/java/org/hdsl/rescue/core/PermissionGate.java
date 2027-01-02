/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.core;

import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/// Decides whether a tool call may run, must ask, or is refused.
///
/// Three layers, in order, so the strictest always wins:
///
/// 1. **Hard blocks** — secret files, the panel's own jar and process, and
///    self-destructive commands. These refuse in every mode and cannot be
///    unlocked by approval, because this agent runs inside the panel: killing
///    the panel kills the agent with it ("一荣俱荣，一损俱损").
/// 2. **Scope gates** — tools marked with a required developer scope refuse
///    until the session is elevated for that scope.
/// 3. **Mode** — read-only tools always allow; mutating tools follow the
///    session's [PermissionMode].
@NotNullByDefault
public final class PermissionGate {

    /// Programs that alter system accounts or passwords. Matched ONLY as the
    /// resolved program of a command invocation (after sudo/env/busybox/bash -c
    /// unwrapping), never against raw command text.
    private static final Set<String> ACCOUNT_MUTATION_PROGRAMS = Set.of(
            "usermod", "useradd", "userdel", "groupadd", "groupdel", "chpasswd", "passwd");

    /// Programs that power the machine off; matched as the program of a
    /// command segment so that `grep shutdown notes.md` is not blocked.
    private static final Set<String> SHUTDOWN_PROGRAMS = Set.of(
            "shutdown", "poweroff", "halt", "reboot", "stop-computer", "restart-computer");
    private static final Set<String> WINDOWS_DISK_WIPE_PROGRAMS = Set.of(
            "clear-disk", "format-volume");

    /// Redirections that discard output or duplicate a descriptor — not writes.
    private volatile PermissionMode mode;
    /// Live scope supplier: read on every decision so a revocation or an expiry
    /// takes effect mid-turn. A plain Set is wrapped in a constant supplier.
    private final java.util.function.Supplier<Set<String>> elevatedScopes;
    private final @Nullable Path panelJarPath;
    private final long panelPid;
    private final @Nullable Path workspace;
    /// The panel is root in a container, but no usable setpriv exists, so child
    /// processes run with the panel's own root uid — the uid split the security
    /// model rests on is inactive. Mutating tools and the root-only tools refuse
    /// (fail-closed) instead of pretending the sandbox still holds.
    private final boolean uidIsolationBroken;
    private volatile @Nullable PermissionRules permissionRules;

    public void setPermissionRules(@Nullable PermissionRules rules) {
        this.permissionRules = rules;
    }

    public @Nullable PermissionRules permissionRules() {
        return permissionRules;
    }

    public PermissionGate(PermissionMode mode, Set<String> elevatedScopes,
                          @Nullable Path panelJarPath, long panelPid) {
        this(mode, elevatedScopes, panelJarPath, panelPid, null);
    }

    public PermissionGate(PermissionMode mode, Set<String> elevatedScopes,
                          @Nullable Path panelJarPath, long panelPid,
                          @Nullable Path workspace) {
        this(mode, constantScopes(elevatedScopes), panelJarPath, panelPid, workspace, false);
    }

    /// The live form: scopes are re-read on every decision (the session owns a
    /// mutable elevation window) and `uidIsolationBroken` turns on fail-closed
    /// behaviour when the OS uid split is unavailable.
    public PermissionGate(PermissionMode mode, java.util.function.Supplier<Set<String>> elevatedScopes,
                          @Nullable Path panelJarPath, long panelPid,
                          @Nullable Path workspace, boolean uidIsolationBroken) {
        this.mode = mode;
        this.elevatedScopes = elevatedScopes == null ? PermissionGate::noScopes : elevatedScopes;
        this.panelJarPath = panelJarPath;
        this.panelPid = panelPid;
        this.workspace = workspace == null ? null : workspace.toAbsolutePath().normalize();
        this.uidIsolationBroken = uidIsolationBroken;
    }

    /// Constant scopes with the fail-closed flag (tests, one-shot gates).
    public PermissionGate(PermissionMode mode, Set<String> elevatedScopes,
                          @Nullable Path panelJarPath, long panelPid,
                          @Nullable Path workspace, boolean uidIsolationBroken) {
        this(mode, constantScopes(elevatedScopes), panelJarPath, panelPid, workspace, uidIsolationBroken);
    }

    private static java.util.function.Supplier<Set<String>> constantScopes(@Nullable Set<String> scopes) {
        Set<String> copy = scopes == null ? Set.of() : Set.copyOf(scopes);
        return () -> copy;
    }

    private static Set<String> noScopes() {
        return Set.of();
    }

    private static boolean isRootTool(String name) {
        return "pkg".equals(name) || "root_file".equals(name);
    }

    private Set<String> currentScopes() {
        Set<String> scopes = elevatedScopes.get();
        return scopes == null ? Set.of() : scopes;
    }

    /// Whether a path names a secret or panel-private file, or null when it is
    /// safe to expose to the model. Shared with the read-only tools and search
    /// so none of them can leak a credential the file tool would refuse.
    public static @Nullable String secretMarker(@Nullable String path) {
        if (path == null || path.isBlank()) {
            return null;
        }
        String normalized = path.replace('\\', '/');
        String[] rawSegs = normalized.split("/+");
        java.util.List<String> segs = new java.util.ArrayList<>();
        for (String seg : rawSegs) {
            if (!seg.isEmpty()) segs.add(seg.toLowerCase(Locale.ROOT));
        }
        for (String seg : segs) {
            String fileSeg = stripBackupSuffix(seg);
            if ("id_rsa".equals(fileSeg) || "id_ed25519".equals(fileSeg) || "id_dsa".equals(fileSeg)
                    || "id_ecdsa".equals(fileSeg) || "chpasswd".equals(fileSeg)) {
                return seg;
            }
            if (seg.equals(".env") || seg.startsWith(".env.") || fileSeg.equals(".env")) {
                if (!isEnvExemption(seg) && !isEnvExemption(fileSeg)) return seg;
                continue;
            }
            if (PROTECTED_FILE_NAMES.contains(fileSeg)) {
                // shadow/passwd/sudoers only outside ordinary source/docs contexts when
                // unambiguously a system or credential file (path segment check keeps
                // `docs/shadow` and `src/.../passwd` prose/tests readable, while /etc/passwd,
                // auth/passwd or bare passwd are still blocked).
                boolean systemName = fileSeg.equals("shadow") || fileSeg.equals("gshadow")
                        || fileSeg.equals("sudoers") || fileSeg.equals("opasswd") || fileSeg.equals("passwd");
                if (!systemName || normalized.contains("/etc/") || segs.contains("auth")
                        || normalized.startsWith("etc/") || segs.size() == 1) {
                    return seg;
                }
            }
            if (fileSeg.endsWith(".pem") && !fileSeg.endsWith(".pub.pem")) {
                return seg;
            }
            if (seg.contains(".credentials")) {
                return seg;
            }
            if (fileSeg.contains("launcher-settings") && fileSeg.endsWith(".json")) {
                return seg;
            }
            // High-risk outbound exfiltration secrets (SSH upload / tool reads)
            if (fileSeg.equals(".netrc") || fileSeg.equals(".npmrc") || fileSeg.equals(".pypirc")
                    || fileSeg.equals(".pgpass") || fileSeg.equals("credentials") || fileSeg.equals(".git-credentials")
                    || fileSeg.endsWith(".ppk") || fileSeg.endsWith(".key") && !fileSeg.endsWith(".pub")
                    || fileSeg.equals("authorized_keys") || fileSeg.equals("kubeconfig")) {
                return seg;
            }
        }
        // Credential directory segments (`auth`, `certs`, `.ssh`): block when the
        // directory is a shallow store (`/data/auth`, `.ssh`) or holds credential
        // files on disk, NOT a deep Java package `.../web/auth/*.java`.
        String lowerSlash = normalized.toLowerCase(Locale.ROOT);
        for (int i = 0; i < segs.size(); i++) {
            String seg = segs.get(i);
            if (!CREDENTIAL_DIR_NAMES.contains(seg)) continue;
            if (seg.equals(".ssh")) return seg;
            // Build a candidate Path for isCredentialStorePath so relative paths
            // (like `auth/`) resolve against cwd to find credential files on disk.
            StringBuilder prefixBuilder = new StringBuilder();
            boolean abs = lowerSlash.startsWith("/");
            for (int j = 0; j <= i; j++) {
                if (j > 0 || abs) prefixBuilder.append('/');
                prefixBuilder.append(segs.get(j));
            }
            String pstr = prefixBuilder.toString();
            Path p;
            try { p = Path.of(pstr).toAbsolutePath().normalize(); }
            catch (RuntimeException e) { p = Path.of(pstr).normalize(); }
            // Shallow store like /data/auth, /auth, /opt/panel/data/auth (<= 4 segments)
            // is treated as credential store; deep package `.../main/java/.../web/auth`
            // is not, unless it holds credential files on disk.
            if (i <= 3 || holdsCredentialStore(p)) {
                // Depth guard: a deep package path `.../src/main/java/org/.../web/auth`
                // has i >= 7; only treat early segments (e.g. `/data/auth`, `/opt/auth`) as store.
                return seg + "/";
            }
        }
        return null;
    }

    /// Optional per-session external policy hook (installed only for external sessions;
    /// null for human sessions, so existing behavior is unchanged).
    @FunctionalInterface
    public interface ExternalPolicyHook {
        @Nullable String check(Tool tool, JsonObject args);
    }

    private volatile @Nullable ExternalPolicyHook externalPolicyHook;

    public void setExternalPolicyHook(@Nullable ExternalPolicyHook hook) {
        this.externalPolicyHook = hook;
    }

    /// The decision for one tool call.
    public Decision decide(Tool tool, JsonObject args) {
        // 1. Hard blocks first: nothing below can relax these.
        String block = hardBlock(tool, args);
        if (block != null) {
            return Decision.DENY;
        }
        ExternalPolicyHook extHook = externalPolicyHook;
        if (extHook != null) {
            String extBlock = extHook.check(tool, args);
            if (extBlock != null) {
                return Decision.DENY;
            }
        }
        return decideInner(tool, args);
    }

    /// Whether a call would be hard-blocked, need approval, or run free —
    /// without executing anything and without side effects. The answer for a
    /// model that wants to know if a command is safe to send before it burns
    /// a tool round on a refusal.
    public String preview(Tool tool, JsonObject args) {
        String block = hardBlock(tool, args);
        if (block != null) {
            return "blocked: " + block;
        }
        ExternalPolicyHook extHook0 = externalPolicyHook;
        if (extHook0 != null) {
            String extBlock = extHook0.check(tool, args);
            if (extBlock != null) return "blocked: " + extBlock;
        }
        String scope = requiredScope(tool, args);
        if (scope != null && !currentScopes().contains(scope)) {
            return "blocked: tool '" + tool.name() + "' requires the '" + scope
                    + "' developer scope; the user must elevate this session first";
        }
        if (uidIsolationBroken && (isMutatingCall(tool, args) || isRootTool(tool.name()))) {
            return "blocked: uid isolation is inactive, mutating tools are refused";
        }
        return switch (decideInner(tool, args)) {
            case ALLOW -> isMutatingCall(tool, args)
                    ? "allowed: mutating; will run without approval (" + mode.id() + " mode)"
                    : "allowed: read-only; runs free in every mode";
            case ASK -> "allowed, but approval will be requested (" + mode.id() + " mode)";
            case DENY -> "blocked: denied by the permission policy";
        };
    }

    /// The decision after hard blocks have already passed; the scope gates and
    /// the uid-isolation fail-closed check run here too so [decide] and
    /// [preview] can never disagree.
    private Decision decideInner(Tool tool, JsonObject args) {
        // 2. Scope gates: a tool that names a required scope refuses until the
        //    session carries it. The scopes are read live so a revocation or an
        //    expiry mid-turn takes effect on the next call.
        String requiredScope = requiredScope(tool, args);
        if (requiredScope != null && !currentScopes().contains(requiredScope)) {
            return Decision.DENY;
        }

        // 2b. Fail closed when the uid split is gone: the panel is root in a
        //     container but cannot drop children (no util-linux setpriv), so
        //     child processes and file tools run as root. Hard blocks and string
        //     matching cannot stand in for the kernel; only read-only tools run.
        if (uidIsolationBroken && (isMutatingCall(tool, args) || isRootTool(tool.name()))) {
            return Decision.DENY;
        }

        PermissionRules pr = permissionRules;
        PermissionRules.Rule matchedRule = pr != null ? pr.match(tool.name(), args) : null;

        // 2b2. SshSession disconnect ALWAYS requires a fresh human approval card,
        // even in YOLO mode and even if an allow rule matches. Deny rules still
        // refuse the call (as documented in the design: deny tightens, allow cannot waive).
        if ("SshSession".equals(tool.name()) && "disconnect".equals(stringArg(args, "action"))) {
            if (matchedRule != null && "deny".equals(matchedRule.decision())) {
                return Decision.DENY;
            }
            return Decision.ASK;
        }

        // 2c. Persistent allow/ask/deny rules: they can narrow (deny/ask) or widen
        //     (allow) what the mode below would do, but never relax hard blocks,
        //     developer scopes or uid-isolation fail-closed checked above.
        if (matchedRule != null) {
            return switch (matchedRule.decision()) {
                case "deny" -> Decision.DENY;
                case "ask" -> Decision.ASK;
                default -> Decision.ALLOW;
            };
        }

        // 3. The git-control-path guard (kimi code's git-control-path-access-ask):
        //    a file tool whose path names a `.git` directory still asks in
        //    Always Ask and Ask When Needed; only Never Ask approves it.
        if (mode != PermissionMode.YOLO && touchesGitControlPath(tool, args)) {
            return Decision.ASK;
        }

        // 4. Mode: read-only is always free; mutation follows the mode.
        if (!isMutatingCall(tool, args)) {
            return Decision.ALLOW;
        }
        // 3b. Managed runtimes (install/uninstall/cleanup): in YOLO (完全自动)
        //     they run, and the model must state what it is doing; in any other
        //     mode they wait on an explicit approval card (never covered by
        //     the git-worktree Write/Edit exemption).
        if (RuntimePolicy.TOOL_NAME.equals(tool.name()) && isMutatingCall(tool, args)) {
            return RuntimePolicy.mustAsk(args, mode) ? Decision.ASK : Decision.ALLOW;
        }

        return switch (mode) {
            case ASK -> gitWorkTreeWriteApproved(tool, args) ? Decision.ALLOW : Decision.ASK;
            // "Ask when needed", matching kimi code's Ask When Needed: ordinary
            // edits and commands run freely; only the built-in dangerous-command
            // guard (shutdown/reboot/rm -rf outside /tmp/mkfs/systemctl
            // poweroff/dd to a device …) still asks. Unanalyzable commands are
            // approved, as kimi code does in this mode.
            case AUTO_EDIT -> asksWhenNeeded(tool, args) ? Decision.ASK : Decision.ALLOW;
            case YOLO -> Decision.ALLOW;
        };
    }

    /// The dangerous-command guard: the one built-in policy that still asks in
    /// "ask when needed" mode (kimi code's dangerous-command-ask). Everything
    /// else — panel actions, the Git tool, Read/Write/Edit outside `.git` — runs
    /// freely. The root-only tools are the exception: changing system packages
    /// or root-owned files cannot be undone with git, so mutating `pkg` /
    /// `root_file` actions still ask in this mode.
    private static boolean asksWhenNeeded(Tool tool, JsonObject args) {
        String name = tool.name();
        if ("Bash".equals(name)) {
            return ShellDanger.isDangerousCommand(bashCommandOf(args));
        }
        if ("pkg".equals(name) || "root_file".equals(name)) {
            return RootPolicy.isMutating(name, args);
        }
        // Deleting files cannot be undone with git the way an edit can, even
        // when the files are caches: the user still sees the listing first.
        if ("panel_disk_cleanup".equals(name)) {
            return isMutatingCall(tool, args);
        }
        if (RuntimePolicy.TOOL_NAME.equals(name)) {
            return RuntimePolicy.mustAsk(args, PermissionMode.AUTO_EDIT);
        }
        // 模型代连（connect）在非完全自动模式下须经人确认（预览不含密码，YOLO 才直接代连）。
        if ("SshSession".equals(name)) {
            return "connect".equals(stringArg(args, "action"));
        }
        return false;
    }

    /// kimi code's git-cwd-write-approve: a Write/Edit whose target stays
    /// inside the workspace runs without a card when the workspace is a git
    /// working tree — git keeps the previous state, so the edit is reversible.
    private boolean gitWorkTreeWriteApproved(Tool tool, JsonObject args) {
        String name = tool.name();
        if (!"Write".equals(name) && !"Edit".equals(name)) {
            return false;
        }
        if (workspace == null) {
            return false;
        }
        String path = stringArg(args, "path");
        if (path == null || path.isBlank()) {
            return false;
        }
        Path target;
        try {
            Path raw = Path.of(path);
            target = (raw.isAbsolute() ? raw : workspace.resolve(raw)).normalize();
        } catch (RuntimeException e) {
            return false;
        }
        if (!target.startsWith(workspace)) {
            return false;
        }
        return insideGitWorkTree(workspace);
    }

    /// Whether `start` (or an ancestor) carries a `.git` directory or a
    /// `gitdir:` pointer file — a git working tree, the same probe kimi code
    /// uses (findGitWorkTree).
    private static boolean insideGitWorkTree(Path start) {
        Path dir = start.toAbsolutePath().normalize();
        while (dir != null) {
            Path dotGit = dir.resolve(".git");
            if (java.nio.file.Files.isDirectory(dotGit)
                    || java.nio.file.Files.isRegularFile(dotGit)) {
                return true;
            }
            dir = dir.getParent();
        }
        return false;
    }

    /// Whether a file tool's `path` names a `.git` control directory. The same
    /// rule kimi code applies to every file access (git-control-path-access-ask).
    private static boolean touchesGitControlPath(Tool tool, JsonObject args) {
        String name = tool.name();
        if (!"Read".equals(name) && !"Write".equals(name) && !"Edit".equals(name)
                && !"Glob".equals(name) && !"Grep".equals(name) && !"root_file".equals(name)) {
            return false;
        }
        String path = stringArg(args, "path");
        if (path == null || path.isBlank()) {
            return false;
        }
        for (String part : path.split("[/\\\\]+")) {
            if (".git".equalsIgnoreCase(part)) {
                return true;
            }
        }
        return false;
    }

    /// The command text a Bash call wants to run: `command`, or `script` in
    /// script mode (which is the same text to every policy that inspects it).
    private static @Nullable String bashCommandOf(JsonObject args) {
        return ShellPolicy.bashCommand(args);
    }

    /// Whether this specific call mutates state. Most tools answer statically
    /// ([Tool#mutates]); a multi-action tool like the `Git` tool mutates only
    /// for some actions (commit, checkout), which is decided from its arguments
    /// here so `status`/`diff`/`log` need no approval while `commit` does.
    static boolean isMutatingCall(Tool tool, JsonObject args) {
        if ("SshSession".equals(tool.name())) {
            String a = stringArg(args, "action");
            if ("list".equals(a) || "read".equals(a) || "sftp_ls".equals(a)) return false;
            if ("exec".equals(a)) {
                String cmd = stringArg(args, "command");
                return cmd == null || !ShellPolicy.isReadOnlyCommand(cmd);
            }
            return true;
        }
        if ("Bash".equals(tool.name())) {
            String command = bashCommandOf(args);
            if (command != null && ShellPolicy.isReadOnlyCommand(command)) {
                return false;
            }
            return true;
        }
        if ("Git".equals(tool.name())) {
            return GitPolicy.isMutating(args);
        }
        if ("pkg".equals(tool.name()) || "root_file".equals(tool.name())) {
            return RootPolicy.isMutating(tool.name(), args);
        }
        if ("http_request".equals(tool.name())) {
            String method = stringArg(args, "method");
            String m = method == null ? "" : method.trim().toUpperCase(Locale.ROOT);
            return !(m.equals("GET") || m.equals("HEAD") || m.equals("OPTIONS"));
        }
        if ("Archive".equals(tool.name())) {
            String action = stringArg(args, "action");
            return action == null || !"list".equalsIgnoreCase(action.trim());
        }
        if ("panel_instance_action".equals(tool.name())) {
            String action = stringArg(args, "action");
            return action == null || !"status".equalsIgnoreCase(action.trim());
        }
        if ("panel_mc_action".equals(tool.name())) {
            String action = stringArg(args, "action");
            String a = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
            return !("inspect".equals(a) || "players".equals(a));
        }
        if ("panel_mc_console".equals(tool.name())) {
            String action = stringArg(args, "action");
            String a = action == null || action.isBlank() ? "command" : action.trim().toLowerCase(Locale.ROOT);
            if ("logs".equals(a) || "properties".equals(a)) return false;
            if ("command".equals(a) && args != null && args.has("readOnly")
                    && args.get("readOnly").isJsonPrimitive() && args.get("readOnly").getAsBoolean()
                    && isReadOnlyMcConsoleCommand(stringArg(args, "command"))) {
                return false;
            }
            return true;
        }
        if (RuntimePolicy.TOOL_NAME.equals(tool.name())) {
            return RuntimePolicy.isMutating(args);
        }
        if ("transcode_inspect".equals(tool.name())) {
            return false;
        }
        if ("transcode_manage".equals(tool.name())) {
            String action = stringArg(args, "action");
            String a = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
            // ffmpeg_wait 只轮询安装进度（仍要求 transcode scope），其余动作均有副作用。
            return !a.isEmpty() && !"ffmpeg_wait".equals(a);
        }
        if ("AgentControl".equals(tool.name())) {
            return true;
        }
        // Checkpoint list only reads the backup directory; restore mutates.
        if ("Checkpoint".equals(tool.name())) {
            String action = stringArg(args, "action");
            return action != null && !action.isBlank() && !"list".equalsIgnoreCase(action.trim());
        }
        // A dry run only reads the disk; only a real deletion is a mutation.
        if ("panel_disk_cleanup".equals(tool.name())) {
            return args != null && args.has("dry_run") && args.get("dry_run").isJsonPrimitive()
                    && !args.get("dry_run").getAsBoolean();
        }
        return tool.mutates();
    }

    private static boolean isReadOnlyMcConsoleCommand(@Nullable String cmd) {
        if (cmd == null) return false;
        String s = cmd.strip().toLowerCase(java.util.Locale.ROOT);
        if (s.startsWith("/")) s = s.substring(1).stripLeading();
        return s.equals("list") || s.startsWith("list ") || s.equals("seed")
                || s.equals("tps") || s.equals("mspt") || s.equals("gc")
                || s.equals("help") || s.startsWith("help ") || s.equals("version")
                || s.startsWith("data get ") || s.startsWith("time query") || s.startsWith("worldborder get");
    }

    /// The refusal reason for a hard-blocked or scope-blocked call, or null.
    public @Nullable String refusalReason(Tool tool, JsonObject args) {
        String block = hardBlock(tool, args);
        if (block != null) {
            return block;
        }
        ExternalPolicyHook extHook = externalPolicyHook;
        if (extHook != null) {
            String extBlock = extHook.check(tool, args);
            if (extBlock != null) return extBlock;
        }
        String requiredScope = requiredScope(tool, args);
        if (requiredScope != null && !currentScopes().contains(requiredScope)) {
            return "tool '" + tool.name() + "' requires the '" + requiredScope
                    + "' developer scope; the user must elevate this session first";
        }
        if (uidIsolationBroken && (isMutatingCall(tool, args) || isRootTool(tool.name()))) {
            return "uid isolation is inactive (panel runs as root in a container but no util-linux "
                    + "setpriv is available), so child processes would run as root: mutating tools "
                    + "and root tools are refused until setpriv is installed";
        }
        PermissionRules pr = permissionRules;
        if (pr != null) {
            PermissionRules.Rule matched = pr.match(tool.name(), args);
            if (matched != null && matched.decision().equals("deny")) {
                return "denied by permission rule " + matched.pattern()
                        + (matched.reason() != null ? " (" + matched.reason() + ")" : "");
            }
        }
        return null;
    }

    /// Updates the active mode in place so a running turn picks up a mode
    /// switch at the next permission decision.
    public void setMode(PermissionMode next) {
        if (next != null) {
            this.mode = next;
        }
    }

    /// The current permission mode.
    public PermissionMode mode() {
        return mode;
    }

    /// Whether a call is hard-blocked (deny) vs merely needing a scope.
    public boolean isHardBlocked(Tool tool, JsonObject args) {
        return hardBlock(tool, args) != null;
    }

    private @Nullable String hardBlock(Tool tool, JsonObject args) {
        String name = tool.name();
        if ("Read".equals(name) || "Write".equals(name) || "Edit".equals(name)
                || "Patch".equals(name) || "JsonEdit".equals(name)) {
            String path = stringArg(args, "path");
            String secret = secretPath(path);
            if (secret != null) {
                return "access to '" + path + "' is blocked: it names a secret or panel-private file";
            }
            String jarBlock = jarPathBlock(path);
            if (jarBlock != null) {
                return jarBlock;
            }
        }
        if ("Download".equals(name)) {
            String tp = stringArg(args, "target");
            if (tp != null && !tp.isBlank()) {
                String secret = secretPath(tp);
                if (secret != null) {
                    return "Download target '" + tp + "' is blocked: it names a secret or panel-private file";
                }
                String jarBlock = jarPathBlock(tp);
                if (jarBlock != null) return jarBlock;
            }
        }
        if ("SshSession".equals(name)) {
            String lp = stringArg(args, "localPath");
            if (lp != null && !lp.isBlank()) {
                String secret = secretPath(lp);
                if (secret != null) return "localPath '" + lp + "' is blocked: it names a secret or panel-private file";
                String jarBlock = jarPathBlock(lp);
                if (jarBlock != null) return jarBlock;
            }
        }
        if ("Archive".equals(name) || "CopyDir".equals(name)) {
            for (String key : new String[]{"path", "archive", "dest", "source", "sources"}) {
                String p = stringArg(args, key);
                if (p == null || p.isBlank()) continue;
                for (String part : p.split(",")) {
                    String secret = secretPath(part.trim());
                    if (secret != null) {
                        return "access to '" + part.trim() + "' is blocked: it names a secret or panel-private file";
                    }
                    String jb = jarPathBlock(part.trim());
                    if (jb != null) return jb;
                }
            }
        }
        if ("Bash".equals(name)) {
            String command = bashCommandOf(args);
            String cmdBlock = commandBlock(command, stringArg(args, "cwd"));
            if (cmdBlock != null) {
                return cmdBlock;
            }
        }
        if ("Git".equals(name)) {
            // Same rule as the shell and the file tools: naming a secret path is
            // blocked in every mode — `diff`/`log` on it would read its content,
            // `add` would commit it. Calls that name no path (whole repository)
            // stay allowed.
            for (String raw : gitPaths(args)) {
                String secret = secretPath(raw);
                if (secret != null) {
                    return "access to '" + raw + "' is blocked: it names a secret or panel-private file";
                }
            }
        }
        if ("root_file".equals(name)) {
            // The root-only file tool obeys the same secret/jar/kernel-tree
            // rules as the ordinary file tools — root does not lift them.
            String path = stringArg(args, "path");
            if (path != null && !path.isBlank()) {
                boolean write = RootPolicy.isMutating(name, args);
                String reason = RootPolicy.pathBlockReason(path, write, panelJarPath);
                if (reason != null) {
                    return reason;
                }
            }
        }
        return null;
    }

    /// The paths a `Git` call names explicitly (`path`, `message_file`, any `paths`
    /// array, and the `from`/`to` of a rename).
    private static java.util.List<String> gitPaths(JsonObject args) {
        java.util.List<String> out = new java.util.ArrayList<>();
        String path = stringArg(args, "path");
        if (path != null && !path.isBlank()) {
            out.add(path);
        }
        String messageFile = stringArg(args, "message_file");
        if (messageFile != null && !messageFile.isBlank()) {
            out.add(messageFile);
        }
        for (String key : new String[]{"from", "to"}) {
            String value = stringArg(args, key);
            if (value != null && !value.isBlank()) {
                out.add(value);
            }
        }
        // `Git show ref=REV:path`（以及其它接受 REV:path 的动作）会从 blob 直接读
        // 仓库里的文件内容，必须把冒号后的仓库路径也纳入凭据路径检查。
        String ref = stringArg(args, "ref");
        if (ref != null && !ref.isBlank()) {
            int colon = ref.indexOf(':');
            if (colon >= 0 && colon + 1 < ref.length()) {
                out.add(ref.substring(colon + 1));
            }
        }
        if (args != null && args.has("paths") && args.get("paths").isJsonArray()) {
            for (com.google.gson.JsonElement el : args.getAsJsonArray("paths")) {
                if (el.isJsonPrimitive()) {
                    out.add(el.getAsString());
                }
            }
        }
        return out;
    }

    private @Nullable String secretPath(@Nullable String path) {
        if (path == null) {
            return null;
        }
        String direct = secretMarker(path);
        if (direct != null) {
            return direct;
        }
        // Relative paths (e.g. `auth/new-token` with no `users.json` inside the
        // workspace store): resolve against workspace and apply the same store check.
        if (workspace != null && !Path.of(path).isAbsolute()) {
            Path cand = workspace.resolve(path).normalize();
            if (isCredentialStorePath(cand)) {
                return "credential directory";
            }
        }
        // A symlink with an innocent name can point at a secret; check the
        // resolved target too, not only what the model wrote.
        try {
            Path raw = Path.of(path);
            Path candidate = raw.isAbsolute()
                    ? raw.normalize()
                    : workspace == null ? null : workspace.resolve(raw).normalize();
            if (candidate != null && java.nio.file.Files.exists(candidate)) {
                String real = candidate.toRealPath().toString();
                String marker = secretMarker(real);
                if (marker != null) {
                    return marker;
                }
                String realJar = jarPathBlock(real);
                if (realJar != null) {
                    return realJar;
                }
            } else if (candidate != null && java.nio.file.Files.isSymbolicLink(candidate)) {
                // Dangling link: check where it points anyway (a secret file
                // may be created between the check and the read).
                Path target = candidate.getParent() == null
                        ? java.nio.file.Files.readSymbolicLink(candidate)
                        : candidate.getParent().resolve(
                                java.nio.file.Files.readSymbolicLink(candidate)).normalize();
                String marker = secretMarker(target.toString());
                if (marker != null) {
                    return marker;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private @Nullable String jarPathBlock(@Nullable String path) {
        if (path == null || panelJarPath == null) {
            return null;
        }
        try {
            java.nio.file.Path target = java.nio.file.Path.of(path).toAbsolutePath().normalize();
            if (target.startsWith(panelJarPath.toAbsolutePath().normalize())) {
                return "modifying the panel's own running jar (" + target
                        + ") is forbidden: the agent lives inside it";
            }
            // The same jar reached through a symlink or a directory symlink.
            if (java.nio.file.Files.exists(target)
                    && target.toRealPath().startsWith(panelJarPath.toAbsolutePath().normalize())) {
                return "modifying the panel's own running jar (" + target
                        + ") is forbidden: the agent lives inside it";
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private @Nullable String commandBlock(@Nullable String command, @Nullable String cwdArg) {
        if (command == null || command.isBlank()) {
            return null;
        }
        Path baseDir = resolveBaseDir(cwdArg);
        String hitProtected = protectedTreeRmBlock(command, baseDir);
        if (hitProtected != null) return hitProtected;
        String expanded = expandShellWords(command);
        String hit = commandBlockParsed(command, command, baseDir);
        if (hit != null) return hit;
        if (!expanded.equals(command)) {
            hit = commandBlockParsed(expanded, expanded, baseDir);
            if (hit != null) return hit;
        }
        // `$(...)`、变量间接引用等展开词会被词法解析略去，再扫一遍命令文本里带 `/` 的
        // 路径 token（含引号/赋值/子命令括号内的片段），补齐硬阻断兜底的 fail-closed。
        hit = rawSecretPathTokenBlock(command);
        if (hit != null) return hit;
        return expanded.equals(command) ? null : rawSecretPathTokenBlock(expanded);
    }

    private @Nullable String commandBlockParsed(String command, String originalForRm, Path baseDir) {
        List<ShellDanger.ShellCommand> invocations = ShellDanger.extractCommands(command);

        // 1. Fork bomb literal (`:(){ :|:&`) and raw disk-device writes that only
        //    appear as a pipe/punctuation shape: keep the fork-bomb check on the
        //    punctuation signature, not on ordinary words like "mkfs".
        String compact = command.replaceAll("\\s+", "");
        if (compact.contains(":(){:|:")) {
            return "command is blocked as self-destructive: fork bomb";
        }

        for (ShellDanger.ShellCommand cmd : invocations) {
            String program = cmd.program().toLowerCase(Locale.ROOT);
            if (program.startsWith("mkfs") && (program.equals("mkfs") || program.startsWith("mkfs."))) {
                return "command is blocked as self-destructive: mkfs";
            }
            if (SHUTDOWN_PROGRAMS.contains(program)) {
                return "command is blocked as self-destructive: " + program;
            }
            // `dd` 裸块设备读写：既查输入设备（if=/dev/sd* 等），也查输出目标（of=/dev/...），
            // 但放行写往 /dev/null、/dev/zero、伪终端等无害字符设备。
            if ("dd".equals(program)) {
                if (cmd.hasUnresolved()) {
                    return "command is blocked as self-destructive: dd with unresolved operands";
                }
                for (String a : cmd.args()) {
                    if (a.startsWith("if=/dev/sd") || a.startsWith("if=/dev/nvme")
                            || a.startsWith("if=/dev/vd") || a.startsWith("if=/dev/xvd")
                            || a.startsWith("if=/dev/mmcblk") || a.startsWith("if=/dev/dm-")) {
                        return "command is blocked as self-destructive: raw device dd (" + a + ")";
                    }
                    if (a.startsWith("of=/dev/") && !isHarmlessCharacterDevice(a.substring(3))) {
                        return "command is blocked as self-destructive: raw device dd (" + a + ")";
                    }
                }
            }
            if (ACCOUNT_MUTATION_PROGRAMS.contains(program)) {
                return "command is blocked: it would modify system account/password files (" + program + ")";
            }
            if ("kill".equals(program) || "pkill".equals(program) || "killall".equals(program)) {
                if (targetsPanelProcess(cmd)) {
                    return "command is blocked: it would signal the panel's own process";
                }
            }
            if ("taskkill".equals(program) || "stop-process".equals(program)) {
                if (targetsPanelProcess(cmd)) {
                    return "command is blocked: it would terminate the panel's own process";
                }
            }
            if (WINDOWS_DISK_WIPE_PROGRAMS.contains(program)) {
                return "command is blocked as self-destructive: " + program;
            }

            // Secret / panel-private file access: check actual file targets
            // (file operands for non-search commands, path operands for grep,
            // and every redirection target) — never the search pattern itself.
            for (String r : cmd.redirects()) {
                String hit = protectedFileBlock(r, true);
                if (hit != null) return hit;
            }
            boolean writes = !cmd.redirects().isEmpty()
                    || (cmd.hasFileOperands() && cmd.canWriteFiles() && !isReadOnlyInspection(cmd));
            if (cmd.hasFileOperands()) {
                for (String operand : cmd.fileOperands()) {
                    String hit = protectedFileBlock(operand, writes);
                    if (hit != null) return hit;
                }
            }
            // Panel jar: only an actual write/modify targets it; reading (stat, unzip -l,
            // sha256sum, or ls args mentioning it) stays allowed.
            if (panelJarPath != null && writes) {
                String jarName = panelJarPath.getFileName().toString().toLowerCase(Locale.ROOT);
                for (String target : java.util.stream.Stream.concat(
                        cmd.redirects().stream(), cmd.fileOperands().stream()).toList()) {
                    String tl = target.toLowerCase(Locale.ROOT);
                    if (tl.contains(jarName) || tl.contains("hdsl-web.jar")) {
                        return "command is blocked: it would modify or remove the panel's running jar";
                    }
                }
            }
        }

        // Recursive rm / Remove-Item of a whole tree keeps its dedicated token-level check.
        String rmTarget = destructiveRmTarget(originalForRm);
        if (rmTarget != null) {
            return "command is blocked as self-destructive: removing " + rmTarget;
        }
        String winRm = destructiveWindowsRmTarget(originalForRm);
        if (winRm != null) {
            return "command is blocked as self-destructive: recursive Remove-Item of " + winRm;
        }
        String treeBlock = protectedTreeRmBlock(originalForRm, baseDir);
        if (treeBlock != null) return treeBlock;
        return null;
    }

    private static boolean isHarmlessCharacterDevice(String path) {
        return path.equals("/dev/null") || path.equals("/dev/zero") || path.equals("/dev/full")
                || path.equals("/dev/random") || path.equals("/dev/urandom") || path.equals("/dev/tty")
                || path.startsWith("/dev/pts/") || path.startsWith("/dev/fd/");
    }

    /// 轻量展开 shell 里的字面值变量赋值（`f=/x; cat "$f"`）和 `$PPID`（panel 子 shell 的父进程），
    /// 让后续的凭据/自杀进程判定看到字面路径，而不是被略去的 `unresolved` 词。
    private String expandShellWords(String command) {
        String s = panelPid > 0 ? command.replaceAll("\\$\\{PPID\\}|\\$PPID(?![A-Za-z0-9_])",
                java.util.regex.Matcher.quoteReplacement(String.valueOf(panelPid))) : command;
        java.util.Map<String, String> vars = new java.util.HashMap<>();
        java.util.regex.Pattern assign = java.util.regex.Pattern.compile(
                "(?:^|[\\s;])(?:export\\s+)?([A-Za-z_][A-Za-z0-9_]*)=(?:'([^'\\n]*)'|\"([^\"$`\\n]*)\"|([^\\s;|&$`\\\\]+))");
        java.util.regex.Matcher m = assign.matcher(s);
        int count = 0;
        while (m.find() && count++ < 32) {
            String value = m.group(2) != null ? m.group(2) : (m.group(3) != null ? m.group(3) : m.group(4));
            if (value != null && value.indexOf('$') < 0 && value.indexOf('`') < 0) {
                vars.put(m.group(1), value);
            }
        }
        for (int round = 0; round < 4 && !vars.isEmpty(); round++) {
            String next = s;
            for (java.util.Map.Entry<String, String> e : vars.entrySet()) {
                next = next.replaceAll("\\$\\{" + e.getKey() + "\\}|\\$" + e.getKey()
                        + "(?![A-Za-z0-9_])", java.util.regex.Matcher.quoteReplacement(e.getValue()));
            }
            if (next.equals(s) || next.length() > Math.max(8192, command.length() * 8 + 1024)) return s;
            s = next;
        }
        return s;
    }

    /// 扫描含未加引号 shell 展开（`$` / 反引号）片段里的路径形 token（带 `/`），兜住
    /// `cat $(echo /path/secret)` 这类词法器拿不到字面参数的形态。纯字面参数已由
    /// `ShellDanger` 区分文件操作数与搜索模式精确处理，不在这里重复扫，避免误伤
    /// `grep 'auth/' src/` 之类的搜索词或 echo 文本。
    private @Nullable String rawSecretPathTokenBlock(String text) {
        for (String segment : text.split("[\\n;|&]+")) {
            String unquoted = segment.replaceAll("'[^']*'", " ");
            if (!unquoted.contains("$") && !unquoted.contains("`")) continue;
            String trimmed = unquoted.trim();
            if (trimmed.startsWith("echo ") || trimmed.startsWith("printf ")) continue;
            String[] tokens = segment.split("[\\s\"'`<>|;&(){}=]+");
            for (String rawToken : tokens) {
                if (rawToken.isEmpty()) continue;
                String cleaned = stripOptionEquals(rawToken).trim();
                if (cleaned.startsWith("file://")) cleaned = cleaned.substring(7);
                if (cleaned.startsWith("http://") || cleaned.startsWith("https://")
                        || cleaned.startsWith("ssh://") || cleaned.startsWith("ftp://")) continue;
                int colon = cleaned.indexOf(':');
                if (colon >= 2 && !cleaned.startsWith("/") && !cleaned.contains("://")) {
                    cleaned = cleaned.substring(colon + 1);
                }
                cleaned = cleaned.replaceAll("[,;:]+$", "");
                if (!cleaned.contains("/")) continue;
                String hit = protectedFileBlock(cleaned, false);
                if (hit != null) return hit;
            }
        }
        return null;
    }

    private static String stripBackupSuffix(String name) {
        String s = name;
        if (s.endsWith("~") && s.length() > 1) s = s.substring(0, s.length() - 1);
        String[] suffixes = {".bak", ".old", ".orig", ".backup", ".save", ".swp", ".swo"};
        boolean changed = true;
        int rounds = 0;
        while (changed && rounds++ < 3) {
            changed = false;
            String lower = s.toLowerCase(Locale.ROOT);
            for (String suf : suffixes) {
                if (lower.length() > suf.length() + 1 && lower.endsWith(suf)) {
                    s = s.substring(0, s.length() - suf.length());
                    changed = true;
                    lower = s.toLowerCase(Locale.ROOT);
                }
            }
        }
        return s;
    }

    private boolean targetsPanelProcess(ShellDanger.ShellCommand cmd) {
        List<String> args = cmd.args();
        String joined = String.join(" ", args).toLowerCase(Locale.ROOT);
        if (panelPid > 0 && args.contains(String.valueOf(panelPid))) {
            return true;
        }
        // PowerShell: Stop-Process -Id 5788 -> args ['-Id', '5788'] (already covered by contains),
        // and case-insensitive PID match for `/PID 5788` / `-Id 5788`.
        if (panelPid > 0) {
            for (int i = 0; i < args.size(); i++) {
                String a = args.get(i);
                if ((a.equalsIgnoreCase("-id") || a.equalsIgnoreCase("/pid")) && i + 1 < args.size()
                        && args.get(i + 1).equals(String.valueOf(panelPid))) {
                    return true;
                }
            }
        }
        if (args.stream().anyMatch(a -> a.equals("$PPID") || a.equals("${PPID}"))) {
            return true;
        }
        if (joined.contains("java") || joined.contains("hdsl-web")) {
            return true;
        }
        if ("pkill".equals(cmd.program()) || "killall".equals(cmd.program())) {
            for (String a : args) {
                if (!a.startsWith("-") && (a.contains("java") || a.contains("hdsl"))) return true;
            }
        }
        return args.stream().anyMatch(a -> a.equals("1") || a.equals("1;") || a.equals("-9")
                && args.contains("1"));
    }

    /// Checks one candidate file path against the secret markers, real-path
    /// symlinks, `.env`, and the running panel jar (for writes). Uses resolved
    /// paths rather than raw substring matching, so a relative operand like
    /// `src/main/java/.../web/auth/Foo.java` is resolved under the workspace and
    /// only matches when it genuinely lands inside a protected directory.
    private static boolean isReadOnlyInspection(ShellDanger.ShellCommand cmd) {
        return switch (cmd.program()) {
            case "stat", "unzip", "readelf", "nm", "strings", "xxd", "hexdump", "ldd",
                 "sha256sum", "md5sum", "sha1sum", "jar" -> {
                if ("jar".equals(cmd.program())) yield false; // `jar xf`/`cf` can overwrite, but usually extraction target is cwd
                if ("unzip".equals(cmd.program())) {
                    boolean listing = cmd.args().stream().anyMatch(a ->
                            a.equals("-l") || a.equals("-t") || a.equals("-v") || a.equals("-p") || a.equals("-Z"));
                    yield listing;
                }
                yield true;
            }
            default -> false;
        };
    }

    private static final Set<String> PROTECTED_FILE_NAMES = Set.of(
            ".env", "server.yaml", "developer.json", "agent.json", "users.json",
            "launcher-settings.json", "credentials.yaml", "credentials.yml",
            "id_rsa", "id_ed25519", "id_dsa", "id_ecdsa",
            "shadow", "gshadow", "sudoers", "opasswd", "passwd");

    private static final Set<String> CREDENTIAL_DIR_NAMES = Set.of("auth", "certs", ".ssh");

    /// Checks one candidate file path by its resolved path segments and file
    /// name — never by raw substring of the command line. A path like
    /// `src/main/java/.../web/auth/Foo.java` therefore is NOT blocked by the
    /// mere appearance of `auth` in a package name.
    private @Nullable String protectedFileBlock(String rawOperand, boolean isWrite) {
        String cleaned = stripOptionEquals(rawOperand).trim();
        if (cleaned.isEmpty() || isDeviceOrFd(cleaned)) return null;
        if (cleaned.startsWith("http://") || cleaned.startsWith("https://") || cleaned.startsWith("ssh://")) {
            return null;
        }
        // Glob filename check runs on the raw operand BEFORE Path.of(...) because Windows
        // rejects '*' inside Path.of with InvalidPathException.
        String slashNormalized = cleaned.replace('\\', '/');
        int lastSlash = slashNormalized.lastIndexOf('/');
        String rawName = (lastSlash >= 0 ? slashNormalized.substring(lastSlash + 1) : slashNormalized)
                .toLowerCase(Locale.ROOT);
        if (rawName.contains("*") || rawName.contains("?")) {
            StringBuilder rx = new StringBuilder();
            for (int i = 0; i < rawName.length(); i++) {
                char ch = rawName.charAt(i);
                if (ch == '*') rx.append(".*");
                else if (ch == '?') rx.append('.');
                else rx.append(java.util.regex.Pattern.quote(String.valueOf(ch)));
            }
            for (String protectedName : PROTECTED_FILE_NAMES) {
                if (protectedName.matches(rx.toString())) {
                    return "command is blocked: glob may match protected file " + protectedName + " (" + cleaned + ")";
                }
            }
            if ("launcher-settings.json".matches(rx.toString())) {
                return "command is blocked: glob may match launcher-settings.json (" + cleaned + ")";
            }
        }
        Path candidate = toCandidatePath(cleaned);
        if (candidate == null) return null;
        Path norm = candidate.normalize();

        // Protected credential directories (auth/, certs/, .ssh/):
        // - direct file inside such a directory: block if that directory looks
        //   like a real credential store (exists on disk and holds credential
        //   files), OR when the command directly opens it via a mutating/read tool.
        // - inside the workspace source tree (a package folder named `auth` with
        //   no credential store on disk): do not block — the individual secret
        //   filenames below still protect users.json/server.yaml anywhere.
        if (isCredentialStorePath(norm)) {
            return "command is blocked: it accesses a protected credential directory (" + cleaned + ")";
        }

        String fn = norm.getFileName() == null ? "" : norm.getFileName().toString().toLowerCase(Locale.ROOT);
        String baseFn = stripBackupSuffix(fn);
        if (PROTECTED_FILE_NAMES.contains(baseFn)
                || baseFn.startsWith(".env.")
                || (baseFn.contains("launcher-settings") && baseFn.endsWith(".json"))
                || fn.contains(".credentials")
                || baseFn.endsWith(".credentials.yaml") || baseFn.endsWith(".credentials.yml")) {
            boolean envExample = baseFn.startsWith(".env.") && isEnvExemption(baseFn);
            boolean systemOnly = baseFn.equals("shadow") || baseFn.equals("gshadow") || baseFn.equals("passwd")
                    || baseFn.equals("sudoers") || baseFn.equals("opasswd");
            Path parent = norm.getParent();
            String par = parent == null ? "" : parent.toString();
            if (!envExample && (!systemOnly || par.equals("/etc") || par.endsWith("/etc"))) {
                return "command is blocked: it accesses protected file (" + cleaned + ")";
            }
        }
        if (baseFn.endsWith(".pem") && !baseFn.endsWith(".pub.pem")) {
            return "command is blocked: it accesses a PEM key/certificate file (" + cleaned + ")";
        }
        // Symlink resolution + panel jar write check for real filesystem targets.
        if (isWrite) {
            String jb = jarPathBlock(cleaned);
            if (jb != null) return jb;
        }
        // Resolve symlinks: a link named `innocent.txt` pointing at a protected
        // secret file must still be blocked. Do NOT call secretPath() here because
        // secretPath also returns the panel jar (which is fine to READ via Bash).
        try {
            if (java.nio.file.Files.exists(norm)) {
                Path real = norm.toRealPath();
                if (isCredentialStorePath(real)) {
                    return "command is blocked: symlink points into a protected credential directory (" + cleaned + ")";
                }
                if (!isSourceFileInsideWorkspace(real)) {
                    String realName = real.getFileName() == null ? "" : real.getFileName().toString().toLowerCase(Locale.ROOT);
                    if (PROTECTED_FILE_NAMES.contains(stripBackupSuffix(realName)) || realName.contains(".credentials")) {
                        return "command is blocked: symlink points to a protected file (" + cleaned + ")";
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private boolean isSourceFileInsideWorkspace(Path norm) {
        if (workspace == null || !norm.startsWith(workspace)) return false;
        String fn = norm.getFileName() == null ? "" : norm.getFileName().toString().toLowerCase(Locale.ROOT);
        return fn.endsWith(".java") || fn.endsWith(".kt") || fn.endsWith(".ts") || fn.endsWith(".tsx")
                || fn.endsWith(".py") || fn.endsWith(".md") || fn.endsWith(".js");
    }

    private static boolean isCredentialStorePath(Path norm) {
        for (int i = 0; i < norm.getNameCount(); i++) {
            String seg = norm.getName(i).toString().toLowerCase(Locale.ROOT);
            if (!CREDENTIAL_DIR_NAMES.contains(seg)) continue;
            Path prefix = norm.subpath(0, i + 1);
            Path absDir = norm.getRoot() != null ? norm.getRoot().resolve(prefix) : prefix;
            if (absDir.getNameCount() <= 3) {
                return true;
            }
            if (holdsCredentialStore(absDir)) {
                return true;
            }
        }
        return false;
    }

    private static boolean holdsCredentialStore(Path dir) {
        try {
            if (!java.nio.file.Files.isDirectory(dir)) return false;
            for (String markerFile : List.of("users.json", "developer.json", "agent.json", ".env")) {
                if (java.nio.file.Files.exists(dir.resolve(markerFile))) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static boolean isEnvExemption(String name) {
        return name.equals(".env.example") || name.equals(".env.sample") || name.equals(".env.template");
    }

    private @Nullable Path toCandidatePath(String cleaned) {
        try {
            String stripped = cleaned;
            if (stripped.length() >= 2 && (stripped.startsWith("'") || stripped.startsWith("\""))
                    && (stripped.endsWith("'") || stripped.endsWith("\""))) {
                stripped = stripped.substring(1, stripped.length() - 1);
            }
            if (stripped.startsWith("~/") || stripped.equals("~")) {
                String home = System.getProperty("user.home");
                if (home != null) stripped = home + stripped.substring(1);
            }
            Path p = Path.of(stripped);
            if (p.isAbsolute()) return p.toAbsolutePath();
            if (workspace != null) return workspace.resolve(p).toAbsolutePath();
            return p.toAbsolutePath();
        } catch (Exception e) {
            return null;
        }
    }

    private static String stripOptionEquals(String s) {
        int eq = s.indexOf('=');
        if (eq > 0 && !s.startsWith("/") && s.substring(0, eq).matches("[A-Za-z0-9_-]+")) {
            return s.substring(eq + 1);
        }
        return s;
    }

    private static boolean isDeviceOrFd(String value) {
        return value.equals("-") || value.startsWith("/dev/") || value.matches("^[0-9]*>&?[0-9-]*$");
    }

    /// The target of a recursive `rm` that would wipe the root, `$HOME`, or a
    /// whole top-level directory (`/data`, `/app`, `/etc`, `/data/*`), or null
    /// when the command has no such invocation. Subdirectories such as
    /// `/data/kimi-code` are ordinary mutations that go through approval.
    static @Nullable String destructiveRmTarget(@Nullable String command) {
        if (command == null || command.isBlank()) {
            return null;
        }
        for (String segment : ShellPolicy.splitSegments(command)) {
            String[] tokens = segment.trim().split("\\s+");
            int i = 0;
            while (i < tokens.length - 1 && isWrapperToken(tokens[i])) {
                i++;
            }
            if (i >= tokens.length) {
                continue;
            }
            String program = tokens[i];
            int slash = Math.max(program.lastIndexOf('/'), program.lastIndexOf('\\'));
            if (slash >= 0 && slash < program.length() - 1) {
                program = program.substring(slash + 1);
            }
            if (!"rm".equals(program)) {
                continue;
            }
            boolean recursive = false;
            List<String> targets = new java.util.ArrayList<>();
            for (int j = i + 1; j < tokens.length; j++) {
                String token = tokens[j];
                if (token.startsWith("--")) {
                    if (token.equals("--recursive")) {
                        recursive = true;
                    }
                    continue;
                }
                if (token.startsWith("-") && token.length() > 1) {
                    if (token.indexOf('r') >= 0 || token.indexOf('R') >= 0) {
                        recursive = true;
                    }
                    continue;
                }
                targets.add(token.replaceAll("^['\"]|['\"]$", ""));
            }
            if (!recursive) {
                continue;
            }
            for (String raw : targets) {
                if (isRootLikeTarget(raw)) {
                    return raw;
                }
            }
        }
        return null;
    }

    private static boolean isWrapperToken(String token) {
        return "sudo".equals(token) || "env".equals(token)
                || "command".equals(token) || "nice".equals(token)
                || token.matches("^[A-Za-z_][A-Za-z0-9_]*=.*");
    }

    private static boolean isRootLikeTarget(String raw) {
        String target = raw.replaceAll("/+$", "");
        if (target.isEmpty() && raw.startsWith("/")) {
            target = "/";
        }
        if (target.equals("/") || target.equals("/*") || target.equals("~") || target.equals("~/*")
                || target.equals("$HOME") || target.equals("${HOME}")) {
            return true;
        }
        // A whole top-level directory, or everything inside it.
        if (target.matches("^/[^/]+$") || target.matches("^/[^/]+/\\*$")) {
            return true;
        }
        // Windows drive root (C:\, C:/, C:\*).
        return target.matches("(?i)^[a-z]:[\\\\/]?$") || target.matches("(?i)^[a-z]:[\\\\/]\\*$");
    }

    private Path resolveBaseDir(@Nullable String cwdArg) {
        if (cwdArg == null || cwdArg.isBlank()) return workspace != null ? workspace : Path.of("").toAbsolutePath().normalize();
        try {
            Path p = Path.of(cwdArg);
            if (!p.isAbsolute()) {
                Path root = workspace != null ? workspace : Path.of("").toAbsolutePath().normalize();
                p = root.resolve(p);
            }
            return p.normalize();
        } catch (RuntimeException e) {
            return workspace != null ? workspace : Path.of("").toAbsolutePath().normalize();
        }
    }

    /// Path-depth-agnostic guard for recursive delete targets (`rm -rf`, `Remove-Item -Recurse`):
    /// tracks inline `cd` segments and resolves `.` / `..` / relative paths, then blocks if a
    /// target IS or IS AN ANCESTOR OF the workspace data root (which holds Checkpoint backups)
    /// or the running jar's parent directory (jar + data often share one Linux install root).
    private @Nullable String protectedTreeRmBlock(@Nullable String command, Path initialDir) {
        if (command == null || command.isBlank()) return null;
        Path cur = initialDir;
        List<String> segs = new ArrayList<>();
        StringBuilder buf = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (quote != 0) {
                buf.append(c);
                if (c == quote) quote = 0;
                continue;
            }
            if (c == '\'' || c == '"') { quote = c; buf.append(c); continue; }
            if (c == ';' || c == '|' || c == '&' || c == '\n') {
                segs.add(buf.toString()); buf.setLength(0);
                continue;
            }
            buf.append(c);
        }
        segs.add(buf.toString());

        for (String seg : segs) {
            String s = seg.trim();
            if (s.isEmpty()) continue;
            // Inline cd tracking: `cd path` updates cur for subsequent segments.
            if (s.matches("(?i)^(cd|Set-Location|sl|chdir)(\\s+/[a-zA-Z])?\\s+.*")) {
                String target = s.replaceFirst("(?i)^(cd|Set-Location|sl|chdir)(\\s+/[a-zA-Z])?\\s+", "").trim();
                if ((target.startsWith("\"") && target.endsWith("\"")) || (target.startsWith("'") && target.endsWith("'"))) {
                    target = target.substring(1, target.length() - 1);
                }
                cur = Path.of(resolvePathString(cur, target)).normalize();
                continue;
            }
            List<List<String>> calls = extractRmTargetsFromSegment(s);
            for (List<String> call : calls) {
                boolean recursive = false;
                List<String> targets = new ArrayList<>();
                for (int i = 1; i < call.size(); i++) {
                    String a = call.get(i);
                    String lower = a.toLowerCase(Locale.ROOT);
                    if (lower.startsWith("--")) {
                        if (lower.equals("--recursive")) recursive = true;
                        continue;
                    }
                    if (lower.startsWith("-") && lower.length() > 1) {
                        if (lower.charAt(1) == 'r' || lower.startsWith("-r")) recursive = true;
                        continue;
                    }
                    if (a.matches("/[a-zA-Z]{1,4}")) continue; // cmd flags
                    targets.add(a);
                }
                if (!recursive) continue;
                for (String t : targets) {
                    if (coversProtectedTree(cur, t)) return t;
                }
            }
        }
        return null;
    }

    private static String resolvePathString(Path cur, String target) {
        String clean = target.trim();
        if (clean.startsWith("$HOME")) clean = System.getProperty("user.home", "/root") + clean.substring(5);
        else if (clean.equals("~") || clean.startsWith("~/") || clean.startsWith("~\\")) {
            clean = System.getProperty("user.home", "/root") + clean.substring(1);
        }
        String norm = clean.replace('\\', '/');
        String curNorm = cur.toString().replace('\\', '/').replaceAll("/+$", "");
        String combined;
        if (norm.startsWith("/") || norm.matches("^[A-Za-z]:/.*")) {
            combined = norm;
        } else {
            combined = (curNorm.isEmpty() ? "/" : curNorm) + "/" + norm;
        }
        // Lexical normalization of `.` and `..` on slash-separated strings (works cross-OS).
        java.util.Deque<String> parts = new java.util.ArrayDeque<>();
        boolean absolute = combined.startsWith("/");
        for (String part : combined.split("/")) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.equals("..")) { if (!parts.isEmpty()) parts.pollLast(); continue; }
            parts.addLast(part);
        }
        String joined = (absolute ? "/" : "") + String.join("/", parts);
        return joined.isEmpty() ? "/" : joined;
    }

    private boolean coversProtectedTree(Path cur, String target) {
        String pStr = resolvePathString(cur, target).toLowerCase(Locale.ROOT).replaceAll("/+$", "");
        if (pStr.isEmpty()) pStr = "/";
        if (workspace != null) {
            String ws = workspace.toAbsolutePath().normalize().toString().replace('\\', '/')
                    .toLowerCase(Locale.ROOT).replaceAll("/+$", "");
            if (ws.equals(pStr) || ws.startsWith(pStr + "/")) return true;
        }
        if (panelJarPath != null && panelJarPath.getParent() != null) {
            String appDir = panelJarPath.getParent().toAbsolutePath().normalize().toString()
                    .replace('\\', '/').toLowerCase(Locale.ROOT).replaceAll("/+$", "");
            // Protects the running jar's directory AND its ancestors (covers jar+data shared install roots).
            if (appDir.equals(pStr) || appDir.startsWith(pStr + "/")) return true;
        }
        return false;
    }

    private static List<List<String>> extractRmTargetsFromSegment(String s) {
        List<String> tokens = new ArrayList<>();
        StringBuilder w = new StringBuilder();
        char q = 0;
        boolean started = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (q != 0) {
                if (c == q) q = 0; else w.append(c);
                started = true;
            } else if (c == '\'' || c == '"') {
                q = c; started = true;
            } else if (Character.isWhitespace(c)) {
                if (started) { tokens.add(w.toString()); w.setLength(0); started = false; }
            } else {
                w.append(c); started = true;
            }
        }
        if (started) tokens.add(w.toString());
        if (tokens.isEmpty()) return List.of();
        String first = tokens.get(0).toLowerCase(Locale.ROOT);
        int slash = Math.max(first.lastIndexOf('/'), first.lastIndexOf('\\'));
        if (slash >= 0) first = first.substring(slash + 1);
        if (first.endsWith(".exe")) first = first.substring(0, first.length() - 4);
        if (first.equals("ri") || first.equals("del") || first.equals("erase") || first.equals("rmdir") || first.equals("rd")) first = "remove-item";
        if (!first.equals("rm") && !first.equals("remove-item")) return List.of();
        List<String> cleaned = new ArrayList<>();
        for (String t : tokens) {
            if (t.equalsIgnoreCase("-Path") || t.equalsIgnoreCase("-LiteralPath")) continue;
            cleaned.add(t);
        }
        return List.of(cleaned);
    }

    private @Nullable String destructiveWindowsRmTarget(@Nullable String command) {
        if (command == null || command.isBlank()) return null;
        for (ShellDanger.ShellCommand cmd : ShellDanger.extractCommands(command)) {
            if (!"remove-item".equals(cmd.program())) continue;
            boolean recursive = false;
            List<String> targets = new java.util.ArrayList<>();
            for (String a : cmd.args()) {
                String lower = a.toLowerCase(Locale.ROOT);
                if (lower.startsWith("-")) {
                    if (lower.startsWith("-r")) recursive = true;
                    continue;
                }
                if (!a.matches("/[a-zA-Z]{1,4}")) targets.add(a);
            }
            if (!recursive) continue;
            for (String t : targets) {
                String norm = t.trim().replace('/', '\\');
                boolean driveRoot = norm.matches("(?i)^[a-z]:\\\\?(\\*)?$");
                boolean topLevel = norm.matches("(?i)^[a-z]:\\\\[^\\\\]+$") || norm.matches("(?i)^[a-z]:\\\\[^\\\\]+\\\\\\*$");
                boolean unixTop = norm.matches("^/[^/]+$") || norm.equals("/") || norm.equals("/*");
                boolean hasGlob = norm.contains("*") || norm.contains("?");
                if (driveRoot || topLevel || unixTop || hasGlob) return t;
                if (workspace != null) {
                    try {
                        Path p = Path.of(t);
                        if (!p.isAbsolute()) p = workspace.resolve(p);
                        Path normP = p.normalize();
                        if (normP.equals(workspace) || (normP.startsWith(workspace.resolve(".rescue").normalize())
                                && normP.getNameCount() <= workspace.resolve(".rescue").normalize().getNameCount() + 1)) {
                            return t;
                        }
                    } catch (RuntimeException ignored) { }
                }
            }
        }
        return null;
    }

    /// The developer scope a tool requires, or null for an ungated tool.
    ///
    /// `pkg` and `root_file` gate only their mutating actions: detecting the
    /// package manager or reading a root-owned config is a diagnostic, while
    /// installing packages or writing `/etc` needs `root:system`.
    private static @Nullable String requiredScope(Tool tool, JsonObject args) {
        return switch (tool.name()) {
            case "panel_instance_action" -> {
                String action = stringArg(args, "action");
                yield action != null && "status".equalsIgnoreCase(action.trim())
                        ? null : "instances:manage";
            }
            case "build_panel" -> "instances:manage";
            case "panel_mc_action" -> {
                String action = stringArg(args, "action");
                String a = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
                yield ("inspect".equals(a) || "players".equals(a)) ? null : "mc:admin";
            }
            case "panel_mc_console" -> {
                String action = stringArg(args, "action");
                String a = action == null || action.isBlank() ? "command" : action.trim().toLowerCase(Locale.ROOT);
                yield switch (a) {
                    case "logs", "properties" -> null;
                    case "command" -> args != null && args.has("readOnly") && args.get("readOnly").isJsonPrimitive()
                            && args.get("readOnly").getAsBoolean()
                            && isReadOnlyMcConsoleCommand(stringArg(args, "command")) ? null : "mc:admin";
                    default -> "mc:admin";
                };
            }
            case "panel_transcode_action" -> "transcode";
            case "transcode_manage" -> {
                String action = stringArg(args, "action");
                String a = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
                yield ("ffmpeg_install".equals(a) || "ffmpeg_select".equals(a)
                        || "ffmpeg_rollback".equals(a) || "ffmpeg_cancel_install".equals(a))
                        ? RootPolicy.ROOT_SCOPE : "transcode";
            }
            case RuntimePolicy.TOOL_NAME -> RuntimePolicy.requiredScope(args);
            case "pkg", "root_file" -> RootPolicy.isMutating(tool.name(), args)
                    ? RootPolicy.ROOT_SCOPE : null;
            default -> null;
        };
    }

    private static boolean isFileTool(Tool tool) {
        return switch (tool.name()) {
            case "Write", "Edit" -> true;
            default -> false;
        };
    }

    private static @Nullable String stringArg(JsonObject args, String key) {
        return args != null && args.has(key) && args.get(key).isJsonPrimitive()
                ? args.get(key).getAsString() : null;
    }
}
