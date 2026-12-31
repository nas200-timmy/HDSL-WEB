import test from "node:test";
import assert from "node:assert/strict";
import {
  DEFAULT_RESCUE_APPEARANCE,
  RESCUE_PALETTE_PRESETS,
  clampWallpaperOpacity,
  decorateResolvedVars,
  hexToRgba,
  normalizeAppearance,
  presetById,
} from "../src/rescue/rescueAppearance.ts";

test("默认外观跟随面板种子色，旧版已下线的预设安全回落 panel", () => {
  assert.equal(DEFAULT_RESCUE_APPEARANCE.palette, "panel");
  assert.equal(DEFAULT_RESCUE_APPEARANCE.mode, "panel");
  assert.equal(DEFAULT_RESCUE_APPEARANCE.wallpaper, true);
  assert.equal(DEFAULT_RESCUE_APPEARANCE.frost, false);
  assert.equal(DEFAULT_RESCUE_APPEARANCE.bubbleOpacity, 92);
  const norm = normalizeAppearance({ palette: "unknown", mode: "weird", wallpaperOpacity: 999 });
  assert.equal(norm.palette, "panel");
  assert.equal(norm.mode, "panel");
  assert.equal(norm.wallpaperOpacity, 100);
  assert.equal(norm.wallpaper, true);
  assert.equal(clampWallpaperOpacity(0), 5);
  for (const legacy of ["rose", "paper", "oled"]) {
    assert.equal(normalizeAppearance({ palette: legacy }).palette, "panel");
  }
  assert.equal(RESCUE_PALETTE_PRESETS.length, 6);
});

test("hexToRgba 生成 Chrome 109 兼容 rgba，不走 color-mix", () => {
  assert.equal(hexToRgba("#FF8000", 0.8), "rgba(255,128,0,0.800)");
  assert.equal(hexToRgba("bad", 0.5), "bad");
});

test("壁纸蒙版与气泡衬底浓度计算：无壁纸时用实色表面", () => {
  const base = {
    "--monet-surface": "#101010",
    "--monet-surface-container-lowest": "#1A1A1A",
    "--monet-surface-container-low": "#202024",
    "--monet-surface-container-high": "#2A2A32",
    "--monet-primary-container": "#3344AA",
  };
  const normal = decorateResolvedVars(DEFAULT_RESCUE_APPEARANCE, true, base);
  assert.equal(normal.vars["--monet-surface"], "#101010");
  assert.equal(normal.bubbleBg, "rgba(26,26,26,0.920)");
  assert.equal(normal.scrimBg, "rgba(16,16,16,0.800)");

  const solid = decorateResolvedVars({ ...DEFAULT_RESCUE_APPEARANCE, wallpaper: false }, true, base);
  assert.equal(solid.bubbleBg, "#1A1A1A");
  assert.equal(solid.thinkBg, "#202024");
});

test("自定义种子色校验与对比度兜底", () => {
  assert.equal(normalizeAppearance({ palette: "custom", customSeed: "bad" }).customSeed, "#0B57D0");
  assert.equal(normalizeAppearance({ palette: "custom", customSeed: "#abcdef" }).customSeed, "#ABCDEF");
  assert.equal(presetById("custom", "#123456").seed, "#123456");
  const out = decorateResolvedVars({ ...DEFAULT_RESCUE_APPEARANCE, palette: "amber" }, false, {
    "--monet-primary": "#FFEE00",
    "--monet-on-primary": "#F8F8F8",
  });
  assert.equal(out.vars["--monet-on-primary"], "#121318");
});
