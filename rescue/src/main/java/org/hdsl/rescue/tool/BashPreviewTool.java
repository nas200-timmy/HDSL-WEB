/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.tool;

import com.google.gson.JsonObject;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.NotNullByDefault;

/// Pre-flights a shell command (or script) against the permission policy
/// without running it: hard blocks (secrets, the running jar, destructive
/// fragments, panel-process signals), required developer scopes, and the
/// approval expectation of the current mode, with the reason spelled out.
///
/// The point is to stop burning tool rounds on refusals: a model that is
/// about to run a command it is not sure about asks first, gets the exact
/// block reason (or "runs free"), and only then decides what to send.
@NotNullByDefault
public final class BashPreviewTool implements Tool {

    /// The max bytes of command text accepted for preview.
    private static final int MAX_COMMAND_CHARS = 8000;

    @Override
    public String name() {
        return "BashPreview";
    }

    @Override
    public String description() {
        return "Pre-flight a shell command or script against the permission policy WITHOUT running it: "
                + "returns whether it would be hard-blocked (with the exact reason: secret path, "
                + "the panel's running jar, destructive fragment, signaling the panel process), "
                + "need approval in the current mode, or run free. Read-only and side-effect free. "
                + "Use it before a command you are unsure about — especially anything that touches "
                + "panel paths, uses kill/pkill, or pipes from the jar — so a refusal costs one cheap "
                + "preview instead of a failed tool round. It shares every rule with Bash, including "
                + "script-mode text, so its answer is the answer Bash itself would get.";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        props.add("command", ToolSupport.prop("string",
                "The shell command to pre-flight (same text you would pass to Bash)"));
        props.add("script", ToolSupport.prop("string",
                "The script-mode text to pre-flight (same text you would pass to Bash script mode)"));
        return ToolSupport.objectSchema(props, (String[]) null);
    }

    @Override
    public boolean mutates() {
        return false;
    }

    @Override
    public String execute(JsonObject args, org.hdsl.rescue.core.ToolContext ctx) throws Exception {
        String command = blankToNull(ToolSupport.str(args, "command"));
        String script = blankToNull(ToolSupport.str(args, "script"));
        if (command == null && script == null) {
            throw new ToolException("command or script is required");
        }
        if (command != null && script != null) {
            throw new ToolException("command and script are mutually exclusive: pass one");
        }
        String text = command != null ? command : script;
        if (text.length() > MAX_COMMAND_CHARS) {
            throw new ToolException("command too long to preview (" + text.length()
                    + " chars, max " + MAX_COMMAND_CHARS + ")");
        }

        // ShellDanger (the dangerous-command guard) is what turns an ordinary
        // command into an approval card in ask-when-needed mode; reporting it
        // directly tells the model which fragment triggered it.
        org.hdsl.rescue.core.ShellDanger.Verdict verdict = org.hdsl.rescue.core.ShellDanger.verdict(text);
        JsonObject out = new JsonObject();
        out.addProperty("previewed", text.length() > 200 ? text.substring(0, 200) + "…" : text);
        out.addProperty("readOnlyCommand", org.hdsl.rescue.core.ShellPolicy.isReadOnlyCommand(text));
        switch (verdict.kind()) {
            case DANGEROUS -> out.addProperty("dangerousFragment",
                    verdict.label() == null ? "dangerous command" : verdict.label());
            case UNANALYZABLE -> out.addProperty("dangerousFragment",
                    "unanalyzable (unbalanced quotes or $ substitution): falls through to approval in ask mode");
            case SAFE -> {
            }
        }
        // The answer straight from the gate the Bash call itself would pass
        // through; null means the host wired no gate (bare context).
        org.hdsl.rescue.core.PermissionGate gate = ctx.previewGate();
        if (gate == null) {
            out.addProperty("hardBlock", "(no gate in this context: only the shell danger analysis applies)");
        } else {
            JsonObject bashArgs = new JsonObject();
            if (command != null) {
                bashArgs.addProperty("command", command);
            } else {
                bashArgs.addProperty("script", script);
            }
            out.addProperty("policy", gate.preview(
                    new org.hdsl.rescue.tool.RunCommandTool(), bashArgs));
        }
        // Script mode is POSIX-only: previewing a script on Windows must say
        // so instead of "allowed", or the model would send a call that fails.
        if (script != null && System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT)
                .startsWith("windows")) {
            out.addProperty("scriptMode", "not available on Windows: pass `command` instead");
        }
        return ToolSupportGson.GSON.toJson(out);
    }

    /// Local Gson holder so this class keeps a tiny dependency surface.
    private static final class ToolSupportGson {
        static final com.google.gson.Gson GSON = new com.google.gson.Gson();
    }

    private static @org.jetbrains.annotations.Nullable String blankToNull(@org.jetbrains.annotations.Nullable String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
