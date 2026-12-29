import test from "node:test";
import assert from "node:assert/strict";
import {
  runningTranscodeCount,
  transcodeFileName,
  transcodePresetLabel,
  transcodeProgressPercent,
  type TranscodeQueueJob,
} from "../src/rescue/transcodeQueue.ts";

const job = (state: string, extra: Partial<TranscodeQueueJob> = {}): TranscodeQueueJob => ({
  id: state, input: "/in/a.mp4", output: "/out/b.mp4", state, ...extra,
});

test("runningTranscodeCount 大小写不敏感且处理空队列", () => {
  assert.equal(runningTranscodeCount(null), 0);
  assert.equal(runningTranscodeCount({ jobs: [] }), 0);
  assert.equal(runningTranscodeCount({ jobs: [job("running"), job("RUNNING"), job("done"), job("paused")] }), 2);
});

test("transcodeProgressPercent 处理空值、负数、四舍五入与上限", () => {
  assert.equal(transcodeProgressPercent(job("running")), null);
  assert.equal(transcodeProgressPercent(job("running", { fraction: -1 })), null);
  assert.equal(transcodeProgressPercent(job("running", { fraction: Number.NaN })), null);
  assert.equal(transcodeProgressPercent(job("running", { fraction: 0.456 })), 46);
  assert.equal(transcodeProgressPercent(job("running", { fraction: 1.5 })), 100);
});

test("预设标签与文件名兜底（修掉原重复 presetName 判断）", () => {
  assert.equal(transcodePresetLabel(job("done")), "—");
  assert.equal(transcodePresetLabel(job("done", { tool: "ffmpeg", presetName: "h265" })), "h265");
  assert.equal(transcodePresetLabel(job("done", { tool: "ffmpeg" })), "ffmpeg");
  assert.equal(transcodeFileName("/a/b/clip.mp4", "x"), "clip.mp4");
});
