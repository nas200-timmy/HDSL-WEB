import test from "node:test";
import assert from "node:assert/strict";
import {
  DEFAULT_RESCUE_APPEARANCE,
  clampWallpaperOpacity,
  decorateResolvedVars,
  hexToRgba,
  normalizeAppearance,
} from "../src/rescue/rescueAppearance.ts";

test("默认外观与原 Rescue 一致（默认靛蓝 + 跟随面板 + 无壁纸 + 无磨砂）", () => {
  assert.equal(DEFAULT_RESCUE_APPEARANCE.palette, "default");
  assert.equal(DEFAULT_RESCUE_APPEARANCE.mode, "panel");
  assert.equal(DEFAULT_RESCUE_APPEARANCE.wallpaper, false);
  assert.equal(DEFAULT_RESCUE_APPEARANCE.frost, false);
  const norm = normalizeAppearance({ palette: "unknown", mode: "weird", wallpaperOpacity: 999 });
  assert.equal(norm.palette, "default");
  assert.equal(norm.mode, "panel");
  assert.equal(norm.wallpaperOpacity, 60);
  assert.equal(clampWallpaperOpacity(0), 5);
});

test("hexToRgba 生成 Chrome 109 兼容 rgba，不走 color-mix", () => {
  assert.equal(hexToRgba("#FF8000", 0.8), "rgba(255,128,0,0.800)");
  assert.equal(hexToRgba("bad", 0.5), "bad");
});

test("OLED 纯黑覆盖与气泡/蒙版透明度计算", () => {
  const base = { "--monet-surface": "#101010", "--monet-surface-container-lowest": "#1A1A1A", "--monet-primary-container": "#3344AA" };
  const normal = decorateResolvedVars(DEFAULT_RESCUE_APPEARANCE, true, base);
  assert.equal(normal.vars["--monet-surface"], "#101010");

  const oled = decorateResolvedVars({ ...DEFAULT_RESCUE_APPEARANCE, palette: "oled", mode: "dark" }, true, base);
  assert.equal(oled.vars["--monet-surface"], "#000000");
  assert.equal(oled.vars["--monet-on-surface"], "#F5F5FA");

  const wp = decorateResolvedVars({ ...DEFAULT_RESCUE_APPEARANCE, wallpaperOpacity: 20 }, true, base);
  assert.equal(wp.scrimBg, "rgba(16,16,16,0.800)");
});

test("纸质护眼预设：浅色米纸暖墨、深色暖炭纸背景与暖杏主色", () => {
  const light = decorateResolvedVars({ ...DEFAULT_RESCUE_APPEARANCE, palette: "paper" }, false, {});
  assert.equal(light.vars["--monet-surface"], "#F4F1EA");
  assert.equal(light.vars["--monet-on-surface"], "#2D2A26");
  assert.equal(light.vars["--monet-primary"], "#8C5B3F");

  const dark = decorateResolvedVars({ ...DEFAULT_RESCUE_APPEARANCE, palette: "paper", mode: "dark" }, true, {});
  assert.equal(dark.vars["--monet-surface"], "#24211C");
  assert.equal(dark.vars["--monet-primary"], "#D4A373");
});
