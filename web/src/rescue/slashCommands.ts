// 应急工作台斜杠命令注册表（纯逻辑、不 import React/store/fetch，可直接 node --test 单测）。
// 新增命令只需在 COMMAND_SPECS 加一条元数据并在 HANDLERS 加同名 handler（末尾有不变量测试守护）。

import type { RescueSession } from "./rescueApi";
import type { ChatAttachment } from "../types";

export interface SlashCommandMeta {
  cmd: string;
  desc: string;
  alias?: string;
}

export const COMPOSER_SLASH_COMMANDS: SlashCommandMeta[] = [
  { cmd: "/new", desc: "创建新会话", alias: "/clear" },
  { cmd: "/sessions", desc: "打开会话列表切换会话", alias: "/resume" },
  { cmd: "/title", desc: "查看或设置会话标题（/title 新标题）", alias: "/rename" },
  { cmd: "/plan", desc: "切换计划模式 开/关" },
  { cmd: "/compact", desc: "压缩会话历史" },
  { cmd: "/undo", desc: "选择要撤回的轮次，或 /undo N 撤最近 N 条" },
  { cmd: "/fork", desc: "分叉会话" },
  { cmd: "/export", desc: "导出会话为 Markdown" },
  { cmd: "/model", desc: "打开模型设置" },
  { cmd: "/status", desc: "显示当前会话状态" },
  { cmd: "/help", desc: "查看全部命令" },
];

export interface SlashSessionSummary {
  id: string;
  title: string;
  model?: string;
  permissionMode?: string;
  workspace?: string;
}

export type SlashUndoResult = RescueSession & {
  undoPrompt?: string;
  undoAttachments?: ChatAttachment[];
};

export interface SlashCommandContext {
  current: () => SlashSessionSummary | null;
  planMode: () => boolean;
  workspaceFallback: () => string;
  running: () => boolean;
  hasUndoablePrompt: () => boolean;
  notify: (kind: "info" | "success" | "error", text: string) => void;
  pushNotice: (text: string) => void;

  createNewSession: () => Promise<void>;
  refreshSessionList: () => void;
  openSidebar: () => void;
  onSessionRenamed: (id: string, title: string) => void;
  applySession: (session: RescueSession, opts?: { keepPanels?: boolean }) => void;
  setPlanMode: (id: string, on: boolean) => Promise<void>;
  onPlanModeChanged: (on: boolean) => void;
  setAttachments: (files: ChatAttachment[]) => void;
  setComposerValue: (value: string) => void;
  openUndoPicker: () => void;
  openSettings: (tab: "models" | "settings" | "appearance") => void;
  onSessionForked: (session: RescueSession) => void;
  ensureStream: (id: string) => Promise<void>;
  downloadMarkdown: (filename: string, markdown: string) => void;

  api: {
    renameSession: (id: string, title: string) => Promise<unknown>;
    compact: (id: string, instruction?: string) => Promise<RescueSession>;
    undo: (id: string, opts: { count: number }) => Promise<SlashUndoResult>;
    fork: (id: string) => Promise<RescueSession>;
    exportMd: (id: string) => Promise<{ markdown: string }>;
  };
}

type SlashHandler = (arg: string, ctx: SlashCommandContext) => Promise<true | "keep">;

const HANDLERS: Record<string, SlashHandler> = {
  "/new": async (_arg, ctx) => {
    await ctx.createNewSession();
    return true;
  },
  "/sessions": async (_arg, ctx) => {
    ctx.refreshSessionList();
    ctx.openSidebar();
    return true;
  },
  "/title": async (arg, ctx) => {
    const cur = ctx.current();
    if (!cur) {
      ctx.notify("info", "当前还没有打开的会话");
      return true;
    }
    if (!arg.trim()) {
      ctx.notify("info", `当前会话标题：${cur.title}`);
      return true;
    }
    try {
      await ctx.api.renameSession(cur.id, arg.trim());
      ctx.onSessionRenamed(cur.id, arg.trim());
      ctx.notify("success", `已修改标题为「${arg.trim()}」`);
    } catch (e) {
      ctx.notify("error", e instanceof Error ? e.message : "修改标题失败");
    }
    return true;
  },
  "/status": async (_arg, ctx) => {
    const cur = ctx.current();
    ctx.pushNotice(
      `模型：${cur?.model ?? "—"} · 权限模式：${cur?.permissionMode ?? "—"}`
      + ` · Plan：${ctx.planMode() ? "开" : "关"} · 工作区：${cur?.workspace ?? ctx.workspaceFallback()}`,
    );
    return true;
  },
  "/help": async (_arg, ctx) => {
    ctx.pushNotice(COMPOSER_SLASH_COMMANDS.map((s) => `${s.cmd} ${s.desc}`).join(" · "));
    return true;
  },
  "/plan": async (arg, ctx) => {
    const cur = ctx.current();
    if (!cur) return true;
    const next = arg === "on" ? true : arg === "off" ? false : !ctx.planMode();
    await ctx.setPlanMode(cur.id, next);
    ctx.onPlanModeChanged(next);
    return true;
  },
  "/compact": async (arg, ctx) => {
    const cur = ctx.current();
    if (!cur) return true;
    const updated = await ctx.api.compact(cur.id, arg || undefined);
    ctx.applySession(updated);
    return true;
  },
  "/undo": async (arg, ctx) => {
    const cur = ctx.current();
    if (!cur) return true;
    if (!arg.trim()) {
      if (!ctx.hasUndoablePrompt()) ctx.notify("info", "没有可撤回的用户提问");
      else ctx.openUndoPicker();
      return true;
    }
    const count = Number(arg.trim());
    if (!/^[1-9]\d*$/.test(arg.trim()) || !Number.isSafeInteger(count)) {
      ctx.notify("error", "用法：/undo [正整数]，例如 /undo 2 撤回最近 2 轮");
      return true;
    }
    try {
      const updated = await ctx.api.undo(cur.id, { count });
      ctx.applySession(updated, { keepPanels: true });
      ctx.setAttachments(updated.undoAttachments ?? []);
      ctx.setComposerValue(updated.undoPrompt ?? "");
      ctx.notify("success", "已撤销，原文已放回输入框");
      return "keep";
    } catch (e) {
      ctx.notify("error", e instanceof Error ? e.message : "撤销失败");
      return true;
    }
  },
  "/fork": async (_arg, ctx) => {
    const cur = ctx.current();
    if (!cur) return true;
    const fork = await ctx.api.fork(cur.id);
    ctx.onSessionForked(fork);
    ctx.applySession(fork);
    if (ctx.running()) await ctx.ensureStream(fork.id);
    return true;
  },
  "/export": async (_arg, ctx) => {
    const cur = ctx.current();
    if (!cur) return true;
    const { markdown } = await ctx.api.exportMd(cur.id);
    ctx.downloadMarkdown(`${cur.title || "rescue"}.md`, markdown);
    return true;
  },
  "/model": async (_arg, ctx) => {
    ctx.openSettings("models");
    return true;
  },
};

const ALIAS_TO_CANONICAL: Record<string, string> = (() => {
  const map: Record<string, string> = {};
  for (const meta of COMPOSER_SLASH_COMMANDS) {
    map[meta.cmd] = meta.cmd;
    if (meta.alias) map[meta.alias] = meta.cmd;
  }
  return map;
})();

/** 解析用户输入的斜杠命令（返回规范命令名与拼接参数；非斜杠或未知命令返回 null）。 */
export function parseSlashCommand(raw: string): { name: string; arg: string } | null {
  const text = raw.trim();
  if (!text.startsWith("/")) return null;
  const parts = text.split(/\s+/);
  const canonical = ALIAS_TO_CANONICAL[parts[0]];
  if (!canonical || !HANDLERS[canonical]) return null;
  return { name: canonical, arg: parts.slice(1).join(" ") };
}

/** 执行斜杠命令：处理完返回 true（清空输入）或 "keep"（已回填原文，保留输入）；不是命令返回 false。 */
export async function runSlashCommand(raw: string, ctx: SlashCommandContext): Promise<boolean | "keep"> {
  const parsed = parseSlashCommand(raw);
  if (!parsed) return false;
  return HANDLERS[parsed.name](parsed.arg, ctx);
}
