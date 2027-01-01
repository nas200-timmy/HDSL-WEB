import test from "node:test";
import assert from "node:assert/strict";
import {
  DEFAULT_MINIMAX_APPEARANCE,
  buildMinimaxTokens,
  hexToRgba,
  normalizeMinimaxAppearance,
} from "../src/minimax/appearance.ts";

test("默认外观是官方中性蓝与纯表面（壁纸默认关闭）", () => {
  const a = normalizeMinimaxAppearance(null);
  assert.equal(a.accent, "#0094FC");
  assert.equal(a.wallpaper, false);
  assert.equal(a.mode, "system");
  assert.equal(a.surfaceOpacity, DEFAULT_MINIMAX_APPEARANCE.surfaceOpacity);

  const light = buildMinimaxTokens(a, false, "https://example.test/w.jpg");
  assert.equal(light.wallpaperActive, false);
  assert.equal(light.vars["--mm-bg"], "#FFFFFF");
  assert.equal(light.vars["--mm-bg-sidebar"], "#F5F5F5");
  assert.equal(light.vars["--mm-primary"], "#171717");
  assert.equal(light.vars["--mm-on-primary"], "#FFFFFF");
  assert.equal(light.vars["--mm-surface-blur"], "0px");

  const dark = buildMinimaxTokens(a, true, "");
  assert.equal(dark.vars["--mm-bg"], "#171717");
  assert.equal(dark.vars["--mm-primary"], "#FFFFFF");
  assert.equal(dark.vars["--mm-on-primary"], "#171717");

  // 绝不引用面板 Monet 变量
  for (const v of Object.values(light.vars)) {
    assert.equal(v.includes("--monet"), false);
  }
});

test("壁纸开启时表面变为半透明且模糊生效，壁纸地址为空时不误开壁纸", () => {
  const a = normalizeMinimaxAppearance({ wallpaper: true, surfaceOpacity: 80, wallpaperBlur: 10, wallpaperOpacity: 35, accent: "#008e94" });
  const t = buildMinimaxTokens(a, false, "https://example.test/wall.png");
  assert.equal(t.wallpaperActive, true);
  assert.equal(t.vars["--mm-surface-blur"], "10px");
  assert.ok(t.vars["--mm-bg"].startsWith("rgba("));
  assert.equal(t.vars["--mm-accent"], "#008E94");

  const noUrl = buildMinimaxTokens(a, false, "");
  assert.equal(noUrl.wallpaperActive, false);
  assert.equal(noUrl.vars["--mm-bg"], "#FFFFFF");
});

test("外观数值归一化收敛越界值与非法色值", () => {
  const n = normalizeMinimaxAppearance({ accent: "red", surfaceOpacity: 999, wallpaperBlur: -5, wallpaperOpacity: 100, mode: "pink" });
  assert.equal(n.accent, "#0094FC");
  assert.equal(n.surfaceOpacity, 100);
  assert.equal(n.wallpaperBlur, 0);
  assert.equal(n.wallpaperOpacity, 80);
  assert.equal(n.mode, "system");
  assert.equal(hexToRgba("#0094FC", 0.5), "rgba(0,148,252,0.500)");
});
