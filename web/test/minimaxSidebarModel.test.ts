import test from "node:test";
import assert from "node:assert/strict";
import { buildSidebarSections, formatSidebarTime, workspaceShortName } from "../src/minimax/sidebarModel.ts";
import type { SessionItem } from "../src/minimax/types.ts";

function sess(id: string, patch: Partial<SessionItem> = {}): SessionItem {
  return {
    sessionId: id,
    agentName: "mavis",
    title: id,
    workspaceDir: "/data/proj-a",
    archived: false,
    createdAt: 1000,
    updatedAt: 2000,
    lastActiveAt: 2000,
    running: false,
    pinned: false,
    statusType: 0,
    interactionMode: 0,
    effectiveModel: "",
    effectiveModelVariant: "",
    canFork: true,
    canRewind: true,
    ...patch,
  };
}

test("侧栏分区：置顶单独成组、非置顶按工作区分组、归档单列且组间按活跃度排序", () => {
  const s = buildSidebarSections([
    sess("p1", { pinned: true, lastActiveAt: 100 }),
    sess("a1", { workspaceDir: "/data/alpha", lastActiveAt: 5000 }),
    sess("b1", { workspaceDir: "/data/beta", lastActiveAt: 9000 }),
    sess("a2", { workspaceDir: "/data/alpha", lastActiveAt: 6000 }),
    sess("arch", { archived: true, lastActiveAt: 99999 }),
  ], "");
  assert.deepEqual(s.pinned.map((x) => x.sessionId), ["p1"]);
  assert.deepEqual(s.projects.map((g) => g.label), ["beta", "alpha"]);
  assert.deepEqual(s.projects[1].items.map((x) => x.sessionId), ["a2", "a1"]);
  assert.deepEqual(s.recent.map((x) => x.sessionId), ["b1", "a2", "a1"]);
  assert.deepEqual(s.archived.map((x) => x.sessionId), ["arch"]);
});

test("侧栏搜索匹配标题与工作目录且不含已归档未显示项", () => {
  const s = buildSidebarSections([
    sess("fix-bug", { title: "修复登录 bug" }),
    sess("docs", { title: "文档整理", workspaceDir: "/data/docs" }),
    sess("arch-fix", { title: "修复旧问题", archived: true }),
  ], "修复");
  assert.deepEqual(s.recent.map((x) => x.sessionId), ["fix-bug"]);
  assert.deepEqual(s.archived.map((x) => x.sessionId), ["arch-fix"]);
  assert.equal(s.projects.length, 1);
});

test("目录短名与时间格式稳定", () => {
  assert.equal(workspaceShortName("/data/work/proj/"), "proj");
  assert.equal(workspaceShortName("C:\\Users\\me\\proj"), "proj");
  assert.equal(workspaceShortName(""), "未指定目录");
  const noon = new Date(2027, 0, 1, 15, 4).getTime();
  assert.equal(formatSidebarTime(new Date(2027, 0, 1, 9, 5).getTime(), noon), "09:05");
  assert.equal(formatSidebarTime(new Date(2026, 11, 31, 20, 0).getTime(), noon), "昨天");
  assert.equal(formatSidebarTime(new Date(2026, 11, 20).getTime(), noon), "12-20");
});

test("同名工作区目录在侧栏分组里自动带上父目录区分", () => {
  const s = buildSidebarSections([
    sess("1", { workspaceDir: "/data/proj-a/workspace" }),
    sess("2", { workspaceDir: "/data/proj-b/workspace" }),
    sess("3", { workspaceDir: "/data/unique-dir" }),
  ], "");
  const labels = s.projects.map((g) => g.label).sort();
  assert.deepEqual(labels, ["proj-a/workspace", "proj-b/workspace", "unique-dir"]);
});
