import test from "node:test";
import assert from "node:assert/strict";
import {
  OPENCODE_VERSION_LINES,
  opencodeVersionLine,
  splitOpencodeVersions,
  visibleOpencodeVersions,
  versionMajor,
} from "../src/opencodeVersions.ts";

test("2.6+ / 2.0–2.5 / 1.x 按顺序分组，组内保持新→旧顺序", () => {
  assert.deepEqual(OPENCODE_VERSION_LINES, ["2.6+", "2.0-2.5", "1.x"]);
  const lines = splitOpencodeVersions([
    "2.6.7", "2.6.0", "2.5.1", "2.4.4", "2.3.0", "2.0.10", "1.19.6", "0.5.1",
  ]);
  assert.deepEqual(lines["2.6+"], ["2.6.7", "2.6.0"]);
  assert.deepEqual(lines["2.0-2.5"], ["2.5.1", "2.4.4", "2.3.0", "2.0.10"]);
  assert.deepEqual(lines["1.x"], ["1.19.6", "0.5.1"]);
});

test("版本线归类：>=2.6 是内置 Web 线，2.x<2.6 是源码构建线，其余是 1.x", () => {
  assert.equal(opencodeVersionLine("2.6.6"), "2.6+");
  assert.equal(opencodeVersionLine("3.0.0"), "2.6+");
  assert.equal(opencodeVersionLine("2.5.1"), "2.0-2.5");
  assert.equal(opencodeVersionLine("2.4.0"), "2.0-2.5");
  assert.equal(opencodeVersionLine("1.19.6"), "1.x");
  assert.equal(opencodeVersionLine("not-a-version"), "1.x");
  assert.equal(versionMajor("2.6.6"), 2);
});

test("隐藏一条线只影响该组，另一组顺序不变", () => {
  const all = ["2.6.6", "2.4.4", "2.0.10", "1.19.6"];
  assert.deepEqual(visibleOpencodeVersions(all, new Set(["1.x"])), ["2.6.6", "2.4.4", "2.0.10"]);
  assert.deepEqual(visibleOpencodeVersions(all, new Set(["2.6+", "2.0-2.5"])), ["1.19.6"]);
  assert.deepEqual(visibleOpencodeVersions(all, new Set()), all);
  assert.deepEqual(
    visibleOpencodeVersions(all, new Set(["2.6+", "2.0-2.5", "1.x"])),
    [],
  );
});
