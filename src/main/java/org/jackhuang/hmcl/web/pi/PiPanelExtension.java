/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.jackhuang.hmcl.web.pi;

import org.jackhuang.hmcl.util.platform.Privileges;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// The small Pi extension the native page relies on for behaviour RPC does
/// not expose.
///
/// RPC has no "navigate the session tree" command. Pi's extension API does
/// (`ctx.navigateTree`), and extension commands are callable through the
/// normal `prompt` command, so the page sends `/undo` and this handler moves
/// the active leaf to just before the last user message. The same file is
/// loaded by the TUI, so `/undo` works there too.
@NotNullByDefault
public final class PiPanelExtension {

    private static final String FILE = "hdsl-panel.ts";
    private static final String SOURCE = """
            // Managed by the HDSL panel. Rewritten on every native start.
            import type { ExtensionAPI } from "@earendil-works/pi-coding-agent";

            export default function (pi: ExtensionAPI) {
              pi.registerCommand("undo", {
                description: "撤回上一条用户消息；继续输入会从该点形成新分支",
                handler: async (_args, ctx) => {
                  if (!ctx.isIdle()) {
                    ctx.ui.notify("等当前回复结束后再撤回。", "warning");
                    return;
                  }
                  const branch = ctx.sessionManager.getBranch();
                  let lastUser: (typeof branch)[number] | undefined;
                  for (let i = branch.length - 1; i >= 0; i--) {
                    const entry = branch[i];
                    if (entry.type === "message" && entry.message.role === "user") {
                      lastUser = entry;
                      break;
                    }
                  }
                  if (lastUser === undefined) {
                    ctx.ui.notify("没有可撤回的用户消息。", "warning");
                    return;
                  }
                  if (lastUser.parentId === null) {
                    ctx.ui.notify("这是第一条消息，无法再撤回。", "warning");
                    return;
                  }
                  const result = await ctx.navigateTree(lastUser.parentId, { summarize: false });
                  if (result.cancelled) {
                    ctx.ui.notify("撤回已取消。", "warning");
                    return;
                  }
                  ctx.ui.notify("已撤回上一条消息；继续输入会从这里产生新分支。", "info");
                },
              });
            }
            """;

    private PiPanelExtension() {
    }

    public static void install(Path home) {
        Path directory = home.resolve(".pi").resolve("agent").resolve("extensions");
        Path file = directory.resolve(FILE);
        try {
            Privileges.prepareAgentDirectory(directory, Privileges.AGENT_SHARED_DIRECTORY);
            if (!Files.isRegularFile(file)
                    || !Files.readString(file, StandardCharsets.UTF_8).equals(SOURCE)) {
                Files.writeString(file, SOURCE, StandardCharsets.UTF_8);
            }
            Privileges.handToAgent(file, Privileges.AGENT_SHARED_FILE);
        } catch (IOException e) {
            LOG.warning("Could not install the HDSL Pi extension in " + home, e);
        }
    }
}
