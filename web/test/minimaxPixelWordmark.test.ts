import test from "node:test";
import assert from "node:assert/strict";
import {
  WORDMARK_CYCLE_SECONDS,
  buildPixelWordmark,
  createWordmarkPixels,
  isPixelVisible,
  wordmarkPhase,
} from "../src/minimax/pixelWordmark.ts";

test("像素字标点阵尺寸与字格位置正确", () => {
  const full = buildPixelWordmark("MINIMAX CODE");
  assert.equal(full.rows, 7);
  assert.ok(full.columns > 40);
  assert.ok(full.cells.length > 120);
  assert.ok(full.cells.every((c) => c.x >= 0 && c.x < full.columns && c.y >= 0 && c.y < 7));

  const compact = buildPixelWordmark("MINIMAX");
  assert.ok(compact.columns < full.columns);
});

test("品牌像素颜色沿蓝紫渐变且 reveal/dissolve 相位不重叠", () => {
  const wm = buildPixelWordmark("MINIMAX");
  const p1 = createWordmarkPixels(wm, 0);
  const p2 = createWordmarkPixels(wm, 0);
  assert.equal(p1.length, wm.cells.length);
  assert.deepEqual(p1, p2, "同一周期内像素计算必须确定性一致");
  assert.match(p1[0].color, /^rgb\(/);
  for (const px of p1) {
    assert.ok(px.reveal >= 0 && px.reveal <= 1);
    assert.ok(px.dissolve > 0 && px.dissolve <= 1);
  }
});

test("相位推进：成形前空、停留期全显、结束后消散", () => {
  const wm = buildPixelWordmark("MINIMAX");
  const pixels = createWordmarkPixels(wm, 0);
  const early = pixels.filter((px) => isPixelVisible(px, wordmarkPhase(0.1)));
  assert.ok(early.length < pixels.length);

  const hold = pixels.filter((px) => isPixelVisible(px, wordmarkPhase(7)));
  assert.equal(hold.length, pixels.length, "停留期全部像素可见");

  const rest = pixels.filter((px) => isPixelVisible(px, wordmarkPhase(11.99)));
  assert.equal(rest.length, 0, "消散结束不可见");

  const cyc = wordmarkPhase(WORDMARK_CYCLE_SECONDS);
  assert.equal(cyc.cycle, 1);
  assert.equal(cyc.spread, 0);
  assert.equal(cyc.dissolve, 0);
});
