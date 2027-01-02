import test from "node:test";
import assert from "node:assert/strict";
import {
  BRAND_CATEGORY_GROUPS,
  BRAND_CATEGORY_EN,
  BRAND_KEYS,
  INSTANCE_NAV_ORDER,
  MEDIA_ART_BRAND_KEYS,
  TUI_BRAND_KEYS,
  WORKBENCH_BRAND_KEYS,
  brandViewOf,
  brandsOfCategory,
  categoryOfBrand,
  isMediaArtBrand,
} from "../src/brandGroups.ts";

test("实例列表分组顺序：DSH → 第三方品牌 → 品牌 → 工作台 → TUI → 媒体/艺术 → MC 原版 → MC 第三方", () => {
  assert.deepEqual(
    INSTANCE_NAV_ORDER.map((group) => group.id),
    ["dsh", "brand", "workbench", "tui", "media", "mc", "mc-third"],
  );
  const headings = Object.fromEntries(
    INSTANCE_NAV_ORDER.filter((group) => group.heading).map((group) => [group.id, group.heading]),
  );
  assert.deepEqual(headings, { dsh: "dsh", brand: "third-party" });
  const workbench = INSTANCE_NAV_ORDER.findIndex((group) => group.id === "workbench");
  const tui = INSTANCE_NAV_ORDER.findIndex((group) => group.id === "tui");
  const media = INSTANCE_NAV_ORDER.findIndex((group) => group.id === "media");
  assert.equal(workbench, INSTANCE_NAV_ORDER.findIndex((group) => group.id === "brand") + 1);
  assert.equal(tui, workbench + 1);
  assert.equal(media, tui + 1);
  assert.equal(media, INSTANCE_NAV_ORDER.findIndex((group) => group.id === "mc") - 1);
});

test("Studio / ComfyUI / Infinite Canvas / MoeKoe 归入媒体 / 艺术实例，组内顺序固定", () => {
  assert.deepEqual(
    BRAND_CATEGORY_GROUPS.map((group) => group.id),
    ["brand", "workbench", "tui", "media-art"],
  );
  assert.deepEqual(MEDIA_ART_BRAND_KEYS, ["studio", "comfy", "infinite-canvas", "moekoe"]);
  assert.equal(categoryOfBrand("studio"), "media-art");
  assert.equal(categoryOfBrand("comfy"), "media-art");
  assert.equal(categoryOfBrand("infinite-canvas"), "media-art");
  assert.equal(categoryOfBrand("moekoe"), "media-art");
  assert.equal(isMediaArtBrand("studio"), true);
  assert.equal(isMediaArtBrand("comfy"), true);
  assert.equal(isMediaArtBrand("infinite-canvas"), true);
  assert.equal(isMediaArtBrand("moekoe"), true);
  assert.equal(isMediaArtBrand("kimi"), false);
  assert.equal(BRAND_CATEGORY_EN["media-art"], "Media / Art");
  assert.deepEqual(brandsOfCategory("media-art"), ["studio", "comfy", "infinite-canvas", "moekoe"]);

  const media = BRAND_CATEGORY_GROUPS.find((group) => group.id === "media-art");
  assert.deepEqual(media?.brands, ["studio", "comfy", "infinite-canvas", "moekoe"]);
});

test("品牌实例、TUI 实例与工作台实例的成员与边界", () => {
  assert.deepEqual(BRAND_KEYS, [
    "zcode",
    "kimi",
    "opencode",
    "claude-web",
    "octop",
    "hermes",
  ]);
  assert.equal((BRAND_KEYS as readonly string[]).includes("studio"), false);
  assert.equal((BRAND_KEYS as readonly string[]).includes("comfy"), false);
  assert.deepEqual(TUI_BRAND_KEYS, ["qwen", "mimo", "grok"]);
  assert.deepEqual(WORKBENCH_BRAND_KEYS, ["codex", "minimax", "pi-web"]);
  assert.deepEqual(brandsOfCategory("brand"), BRAND_KEYS);
  assert.deepEqual(brandsOfCategory("tui"), TUI_BRAND_KEYS);
  assert.deepEqual(brandsOfCategory("workbench"), WORKBENCH_BRAND_KEYS);
  assert.equal(BRAND_CATEGORY_EN.workbench, "Workbench");

  // 每个品牌恰好属于一个分类：拆分没有把谁落下，也没有把谁复制进两组。
  const all = BRAND_CATEGORY_GROUPS.flatMap((group) => group.brands);
  assert.equal(new Set(all).size, all.length);
  for (const brand of ["kimi", "opencode", "claude-web", "octop", "hermes", "zcode"] as const) {
    assert.equal(categoryOfBrand(brand), "brand", brand);
  }
  for (const brand of ["qwen", "mimo", "grok"] as const) {
    assert.equal(categoryOfBrand(brand), "tui", brand);
  }
  for (const brand of ["codex", "minimax", "pi-web"] as const) {
    assert.equal(categoryOfBrand(brand), "workbench", brand);
  }
});

test("深链 / 实例管理入口落到正确的视图", () => {
  assert.equal(brandViewOf("kimi"), "brands");
  assert.equal(brandViewOf("zcode"), "brands");
  assert.equal(brandViewOf("claude-web"), "brands");
  assert.equal(brandViewOf("qwen"), "tui");
  assert.equal(brandViewOf("grok"), "tui");
  assert.equal(brandViewOf("codex"), "workbench");
  assert.equal(brandViewOf("minimax"), "workbench");
  assert.equal(brandViewOf("pi-web"), "workbench");
  assert.equal(brandViewOf("studio"), "media");
  assert.equal(brandViewOf("comfy"), "media");
});
