import test from "node:test";
import assert from "node:assert/strict";
import { activitySteps, describeBatch, groupItems, type ActivityItem } from "../src/activity";
import type { UiItem } from "../src/types";

const command = (
  id: string,
  text: string,
  status: "done" | "running" | "error" = "done",
): ActivityItem => ({
  type: "command",
  id,
  command: text,
  status,
  output: "",
  turnId: "turn",
});
const note: ActivityItem = {
  type: "assistant_message",
  id: "comment",
  turnId: "turn",
  phase: "commentary",
  streaming: false,
  text: "Checking files.",
};

test("timeline keeps updates in order and separates live, completed and failed operations", () => {
  const steps = activitySteps(
    [
      note,
      command("r", "cat src/index.ts"),
      command("s", "rg 'schema' src"),
      command("ls", "ls -l"),
      command("test", "npm test", "error"),
      { ...note, id: "next" },
      command("edit", "npm run build"),
      command("live", "npm test", "running"),
    ],
    true,
  );
  assert.deepEqual(
    steps.map((step) => step.id),
    ["comment", "r", "next", "edit", "live"],
  );
  const batches = steps.filter((step) => step.type === "tools").map(describeBatch);
  assert.deepEqual(
    batches.map((b) => b.label),
    [
      "Read a file, searched files, listed files, ran a command",
      "Ran a command",
      "Running a command",
    ],
  );
  assert.equal(batches[0].failures, 1);
});

test("images stay visible without duplicating work or mixing turns", () => {
  const image: UiItem = {
    type: "generated_image",
    id: "p1",
    src: "test.png",
    alt: "image",
    turnId: "turn",
  };
  const segments = groupItems([
    note,
    command("c1", "echo one"),
    image,
    command("c2", "echo two"),
    { ...image, id: "p2" },
    { ...note, phase: "final_answer", id: "final" },
    { ...command("c3", "echo three"), turnId: "next" },
  ]);
  assert.deepEqual(
    segments.map((s) => s.type),
    ["images", "activity", "item", "activity"],
  );
  const [images, work] = segments;
  assert.ok(images.type === "images" && work.type === "activity");
  assert.deepEqual(
    images.items.map((i) => i.id),
    ["p1", "p2"],
  );
  assert.deepEqual(
    work.items.map((i) => i.id),
    ["comment", "c1", "c2"],
  );
});

test("separate groups around a user interaction show the full duration only once", () => {
  const groups = groupItems([
    note,
    { type: "user_message", id: "u", turnId: "turn", text: "go on" },
    command("later", "npm test"),
  ]).filter((s) => s.type === "activity");
  assert.deepEqual(
    groups.map((group) => !!group.hideDuration),
    [true, false],
  );
});

test("context compaction stays within the timeline but warnings stay visible", () => {
  const status: UiItem = {
    type: "status",
    id: "compaction-turn",
    turnId: "turn",
    title: "Compacting context…",
    tone: "info",
  };
  const [work, warning] = groupItems([
    note,
    status,
    command("web", "Web search · examples"),
    { ...status, id: "warning", tone: "warning" },
  ]);
  assert.ok(work.type === "activity" && warning.type === "item");
  const steps = activitySteps(work.items, true);
  assert.deepEqual(
    steps.map((step) => step.type),
    ["assistant_message", "status", "tools"],
  );
  assert.ok(steps[2].type === "tools");
  assert.equal(describeBatch(steps[2]).label, "Searched the web");
});
