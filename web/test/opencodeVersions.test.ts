import test from "node:test";
import assert from "node:assert/strict";
import {
  OPENCODE_VERSION_LINES,
  opencodeVersionLine,
  splitOpencodeVersions,
  visibleOpencodeVersions,
  versionMajor,
} from "../src/opencodeVersions.ts";

test("2.x 排在 1.x / 0.x 前面，组内保持目录的新→旧顺序", () => {
  assert.deepEqual(OPENCODE_VERSION_LINES, ["2.x", "1.x"]);
  const lines = splitOpencodeVersions(["2.4.4", "2.4.3", "2.0.10", "1.19.6", "1.19.5", "0.5.1"]);
  assert.deepEqual(lines["2.x"], ["2.4.4", "2.4.3", "2.0.10"]);
  // 1.x 和更早的 0.x 都属于 opencode-ai 线，顺序不变。
  assert.deepEqual(lines["1.x"], ["1.19.6", "1.19.5", "0.5.1"]);
});

test("版本线归类：>=2 是 2.x，其余是 1.x（含 0.x）", () => {
  assert.equal(opencodeVersionLine("2.4.4"), "2.x");
  assert.equal(opencodeVersionLine("2.0.0"), "2.x");
  assert.equal(opencodeVersionLine("1.19.6"), "1.x");
  assert.equal(opencodeVersionLine("0.5.1"), "1.x");
  assert.equal(versionMajor("2.4.4"), 2);
  assert.equal(versionMajor("not-a-version"), 0);
});

test("隐藏一条线只影响该组，另一组顺序不变", () => {
  const all = ["2.4.4", "2.0.10", "1.19.6", "0.5.1"];
  assert.deepEqual(visibleOpencodeVersions(all, new Set(["1.x"])), ["2.4.4", "2.0.10"]);
  assert.deepEqual(visibleOpencodeVersions(all, new Set(["2.x"])), ["1.19.6", "0.5.1"]);
  assert.deepEqual(visibleOpencodeVersions(all, new Set()), all);
  assert.deepEqual(visibleOpencodeVersions(all, new Set(["1.x", "2.x"])), []);
});
