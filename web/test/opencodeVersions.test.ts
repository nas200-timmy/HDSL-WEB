import test from "node:test";
import assert from "node:assert/strict";
import {
  OPENCODE_VERSION_LINES,
  opencodeVersionLine,
  splitOpencodeVersions,
  visibleOpencodeVersions,
} from "../src/opencodeVersions.ts";

test("只分 2.6+ 和 1.x 两组，2.0–2.5 彻底不出现在目录中", () => {
  assert.deepEqual(OPENCODE_VERSION_LINES, ["2.6+", "1.x"]);
  const lines = splitOpencodeVersions([
    "2.6.7", "2.6.0", "2.5.1", "2.4.4", "2.0.0", "1.19.6", "1.19.0",
  ]);
  assert.deepEqual(lines["2.6+"], ["2.6.7", "2.6.0"]);
  assert.deepEqual(lines["1.x"], ["1.19.6", "1.19.0"]);
});

test("版本归类与隐藏过滤一致", () => {
  assert.equal(opencodeVersionLine("2.6.0"), "2.6+");
  assert.equal(opencodeVersionLine("3.0.0"), "2.6+");
  assert.equal(opencodeVersionLine("2.5.1"), "1.x"); // legacy 2.x filtered out by split/visible
  assert.equal(opencodeVersionLine("1.19.6"), "1.x");
  const all = ["2.6.6", "2.5.1", "1.19.6"];
  assert.deepEqual(visibleOpencodeVersions(all, new Set()), ["2.6.6", "1.19.6"]);
  assert.deepEqual(visibleOpencodeVersions(all, new Set(["2.6+"])), ["1.19.6"]);
  assert.deepEqual(visibleOpencodeVersions(all, new Set(["2.6+", "1.x"])), []);
});
