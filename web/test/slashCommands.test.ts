import test from "node:test";
import assert from "node:assert/strict";
import {
  COMPOSER_SLASH_COMMANDS,
  parseSlashCommand,
  runSlashCommand,
  type SlashCommandContext,
  type SlashUndoResult,
} from "../src/rescue/slashCommands.ts";
import type { RescueSession } from "../src/rescue/rescueApi.ts";

function makeMock(opts?: { cur?: boolean; running?: boolean; undoable?: boolean; undoError?: boolean }) {
  const events: Array<[string, unknown]> = [];
  const baseSession = { id: "s1", title: "我的会话", model: "m1", permissionMode: "yolo", workspace: "/w" } as unknown as RescueSession;
  let cur: { id: string; title: string; model?: string; permissionMode?: string; workspace?: string } | null =
    opts?.cur === false ? null : baseSession;
  const planModeRef = { value: false };

  const ctx: SlashCommandContext = {
    current: () => cur,
    planMode: () => planModeRef.value,
    workspaceFallback: () => "/fallback-ws",
    running: () => !!opts?.running,
    hasUndoablePrompt: () => !!opts?.undoable,
    notify: (kind, text) => { events.push(["toast", `${kind}:${text}`]); },
    pushNotice: (text) => { events.push(["notice", text]); },
    createNewSession: async () => { events.push(["create"]); },
    refreshSessionList: () => { events.push(["refreshList"]); },
    openSidebar: () => { events.push(["sidebar"]); },
    onSessionRenamed: (id, title) => { events.push(["renamed", `${id}:${title}`]); },
    applySession: (_s, o) => { events.push(["apply", JSON.stringify(o ?? null)]); },
    setPlanMode: async (id, on) => { events.push(["planApi", `${id}:${on}`]); },
    onPlanModeChanged: (on) => { planModeRef.value = on; events.push(["planState", on]); },
    setAttachments: (files) => { events.push(["attachments", files.length]); },
    setComposerValue: (value) => { events.push(["composer", value]); },
    openUndoPicker: () => { events.push(["undoPicker"]); },
    openSettings: (tab) => { events.push(["settings", tab]); },
    onSessionForked: (s) => { events.push(["forked", s.id]); },
    ensureStream: async (id) => { events.push(["stream", id]); },
    downloadMarkdown: (filename, markdown) => { events.push(["download", `${filename}|${markdown.length}`]); },
    api: {
      renameSession: async (id, title) => { events.push(["renameApi", `${id}:${title}`]); return baseSession; },
      compact: async (id, instruction) => { events.push(["compactApi", `${id}:${instruction ?? ""}`]); return baseSession; },
      undo: async (id, o) => {
        events.push(["undoApi", `${id}:${o.count}`]);
        if (opts?.undoError) throw new Error("undo boom");
        return { ...baseSession, undoPrompt: "撤回原文", undoAttachments: [] } as SlashUndoResult;
      },
      fork: async (id) => { events.push(["forkApi", id]); return { ...baseSession, id: "fork-1" } as RescueSession; },
      exportMd: async (id) => { events.push(["exportApi", id]); return { markdown: "# hi" }; },
    },
  };
  return { ctx, events, cur };
}

test("注册表不变量：每条命令与别名都能解析到处理器，/model 也在菜单表中", () => {
  for (const meta of COMPOSER_SLASH_COMMANDS) {
    assert.equal(parseSlashCommand(meta.cmd)?.name, meta.cmd);
    if (meta.alias) assert.equal(parseSlashCommand(`${meta.alias} x`)?.name, meta.cmd);
  }
  assert.ok(COMPOSER_SLASH_COMMANDS.some((s) => s.cmd === "/model"));
});

test("非斜杠或未知命令返回 false 且不触发副作用", async () => {
  const { ctx, events } = makeMock();
  assert.equal(await runSlashCommand("hello", ctx), false);
  assert.equal(await runSlashCommand("/not-a-command", ctx), false);
  assert.equal(events.length, 0);
});

test("别名、会话创建与侧边栏打开", async () => {
  const { ctx, events } = makeMock();
  assert.equal(await runSlashCommand("/clear", ctx), true);
  assert.equal(await runSlashCommand("/resume", ctx), true);
  assert.deepEqual(events, [["create"], ["refreshList"], ["sidebar"]]);
});

test("/title 无会话、查询与改名（含别名）", async () => {
  const none = makeMock({ cur: false });
  assert.equal(await runSlashCommand("/title x", none.ctx), true);
  assert.equal(none.events[0][0], "toast");

  const m = makeMock();
  await runSlashCommand("/title", m.ctx);
  assert.deepEqual(m.events[0], ["toast", "info:当前会话标题：我的会话"]);
  await runSlashCommand("/rename  新  标题 ", m.ctx);
  assert.ok(m.events.some(([k, v]) => k === "renameApi" && v === "s1:新 标题"));
  assert.ok(m.events.some(([k, v]) => k === "renamed" && v === "s1:新 标题"));
});

test("/undo 参数校验、选择器与 keep 回填契约", async () => {
  const picker = makeMock({ undoable: true });
  assert.equal(await runSlashCommand("/undo", picker.ctx), true);
  assert.deepEqual(picker.events, [["undoPicker"]]);

  const noPrompt = makeMock({ undoable: false });
  await runSlashCommand("/undo", noPrompt.ctx);
  assert.equal(noPrompt.events.length, 1);

  const bad = makeMock();
  for (const arg of ["0", "-1", "abc", "1.5", "999999999999999999999"]) {
    assert.equal(await runSlashCommand(`/undo ${arg}`, bad.ctx), true);
  }
  assert.equal(bad.events.length, 5, "非法参数全部在发请求前拦截");
  assert.equal(bad.events[0][0], "toast");

  const ok = makeMock();
  assert.equal(await runSlashCommand("/undo 2", ok.ctx), "keep");
  assert.ok(ok.events.some(([k, v]) => k === "composer" && v === "撤回原文"));
  assert.ok(ok.events.some(([k, v]) => k === "apply" && String(v).includes("keepPanels")));

  const fail = makeMock({ undoError: true });
  assert.equal(await runSlashCommand("/undo 1", fail.ctx), true);
});

test("/plan /compact /fork /export /model /status /help 行为保持", async () => {
  const m = makeMock({ running: true });
  await runSlashCommand("/plan on", m.ctx);
  await runSlashCommand("/plan off", m.ctx);
  await runSlashCommand("/plan", m.ctx);
  assert.deepEqual(m.events.filter(([k]) => k === "planApi").map(([, v]) => v), ["s1:true", "s1:false", "s1:true"]);

  await runSlashCommand("/compact 保留计划", m.ctx);
  assert.ok(m.events.some(([k, v]) => k === "compactApi" && v === "s1:保留计划"));

  await runSlashCommand("/fork", m.ctx);
  assert.ok(m.events.some(([k, v]) => k === "forked" && v === "fork-1"));
  assert.ok(m.events.some(([k, v]) => k === "stream" && v === "fork-1"));

  await runSlashCommand("/export", m.ctx);
  assert.ok(m.events.some(([k, v]) => k === "download" && v === "我的会话.md|4"));

  await runSlashCommand("/model", m.ctx);
  assert.ok(m.events.some(([k, v]) => k === "settings" && v === "models"));

  await runSlashCommand("/status", m.ctx);
  assert.ok(m.events.some(([k, v]) => k === "notice" && String(v).includes("Plan：开") && String(v).includes("工作区：/w")));

  await runSlashCommand("/help", m.ctx);
  const help = m.events[m.events.length - 1][1] as string;
  for (const meta of COMPOSER_SLASH_COMMANDS) assert.ok(help.includes(meta.cmd), help);
});
