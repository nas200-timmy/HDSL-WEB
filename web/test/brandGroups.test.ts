import test from "node:test";
import assert from "node:assert/strict";
import {
  BRAND_CATEGORY_GROUPS,
  BRAND_CATEGORY_EN,
  BRAND_KEYS,
  INSTANCE_NAV_ORDER,
  MEDIA_ART_BRAND_KEYS,
  TUI_BRAND_KEYS,
  brandViewOf,
  brandsOfCategory,
  categoryOfBrand,
  isMediaArtBrand,
} from "../src/brandGroups.ts";

test("实例列表分组顺序：DSH → 第三方品牌 → 品牌 → TUI → 媒体/艺术 → MC 原版 → MC 第三方", () => {
  assert.deepEqual(
    INSTANCE_NAV_ORDER.map((group) => group.id),
    ["dsh", "brand", "tui", "media", "mc", "mc-third"],
  );
  const headings = Object.fromEntries(
    INSTANCE_NAV_ORDER.filter((group) => group.heading).map((group) => [group.id, group.heading]),
  );
  assert.deepEqual(headings, { dsh: "dsh", brand: "third-party" });
  // 媒体 / 艺术实例必须排在 TUI 之后、MC 之前，不能混回品牌实例。
  const media = INSTANCE_NAV_ORDER.findIndex((group) => group.id === "media");
  assert.equal(media, INSTANCE_NAV_ORDER.findIndex((group) => group.id === "tui") + 1);
  assert.equal(media, INSTANCE_NAV_ORDER.findIndex((group) => group.id === "mc") - 1);
});

test("Studio / ComfyUI / Infinite Canvas / MoeKoe 归入媒体 / 艺术实例，组内顺序固定", () => {
  // 新建实例页与品牌页签按这个分类顺序分段，媒体 / 艺术实例排在最后、独立一段。
  assert.deepEqual(
    BRAND_CATEGORY_GROUPS.map((group) => group.id),
    ["brand", "tui", "media-art"],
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

test("其他品牌不受影响：品牌实例 / TUI 的成员与顺序保持原样", () => {
  assert.deepEqual(BRAND_KEYS, [
    "zcode",
    "kimi",
    "opencode",
    "claude-web",
    "octop",
    "hermes",
    "pi-web",
    "codex",
  ]);
  assert.equal((BRAND_KEYS as readonly string[]).includes("studio"), false);
  assert.equal((BRAND_KEYS as readonly string[]).includes("comfy"), false);
  assert.deepEqual(TUI_BRAND_KEYS, ["qwen", "mimo", "minimax", "grok"]);
  assert.deepEqual(brandsOfCategory("brand"), BRAND_KEYS);
  assert.deepEqual(brandsOfCategory("tui"), TUI_BRAND_KEYS);

  // 每个品牌恰好属于一个分类：拆分没有把谁落下，也没有把谁复制进两组。
  const all = BRAND_CATEGORY_GROUPS.flatMap((group) => group.brands);
  assert.equal(new Set(all).size, all.length);
  for (const brand of ["kimi", "opencode", "claude-web", "octop", "hermes", "pi-web", "codex", "zcode"] as const) {
    assert.equal(categoryOfBrand(brand), "brand", brand);
  }
  for (const brand of ["qwen", "mimo", "minimax", "grok"] as const) {
    assert.equal(categoryOfBrand(brand), "tui", brand);
  }
});

test("深链 / 实例管理入口落到正确的视图", () => {
  assert.equal(brandViewOf("kimi"), "brands");
  assert.equal(brandViewOf("zcode"), "brands");
  assert.equal(brandViewOf("qwen"), "tui");
  assert.equal(brandViewOf("grok"), "tui");
  assert.equal(brandViewOf("studio"), "media");
  assert.equal(brandViewOf("comfy"), "media");
});
