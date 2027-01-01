import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs/promises";
import path from "node:path";
import os from "node:os";
import { WorkspaceFs } from "../server/filesystem";
import { editorText, lineEnding, diskText, previewBlocks } from "../src/file-text";

test("overlapping write requests from independent scopes cannot both commit the same revision", async (t) => {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), "web-file-test-"));
  t.after(() => fs.rm(dir, { recursive: true, force: true }));
  const first = new WorkspaceFs(dir);
  await first.init();
  const second = await first.scoped(dir);
  const file = await first.create("", "sample.txt");
  const writes = await Promise.allSettled([
    first.write("sample.txt", "first", file.revision),
    second.write("./sample.txt", "second", file.revision),
  ]);
  const success = writes.filter((result) => result.status === "fulfilled");
  const failed = writes.filter((result) => result.status === "rejected");
  assert.equal(success.length, 1);
  assert.equal(failed.length, 1);
  assert.match(failed[0].reason.message, /changed on disk/);
  const saved = success[0].value;
  assert.equal(saved.content, await fs.readFile(path.join(dir, "sample.txt"), "utf8"));
  await assert.rejects(first.write("sample.txt", "missing version"), /revision/);
  const next = await second.write("sample.txt", "next", saved.revision);
  assert.equal(next.content, "next");
  assert.deepEqual(await fs.readdir(dir), ["sample.txt"]);
});

test("invalid UTF-8 is not editable, valid text and its BOM round-trip", async (t) => {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), "web-file-test-"));
  t.after(() => fs.rm(dir, { recursive: true, force: true }));
  const scope = new WorkspaceFs(dir);
  await scope.init();
  const file = path.join(dir, "sample.txt");
  await fs.writeFile(file, Buffer.from([0x63, 0x61, 0x66, 0xe9]));
  const invalid = await scope.read("sample.txt");
  assert.equal(invalid.previewable, false);
  assert.match(invalid.reason || "", /UTF-8/);
  for (const separator of ["\n", "\r", "\r\n"]) {
    const initial = "\uFEFF你好" + separator + "café" + separator;
    await fs.writeFile(file, initial);
    const original = await scope.read("sample.txt");
    const draft = editorText(original.content!) + "end\n";
    const update = diskText(draft, lineEnding(original.content!));
    await scope.write("sample.txt", update, original.revision);
    assert.equal(await fs.readFile(file, "utf8"), initial + "end" + separator);
  }
  assert.throws(() => diskText("a\nb", lineEnding("a\r\nb\n")), /Mixed/);
  assert.throws(() => diskText("a\nb", lineEnding("a\rb\r\n")), /Mixed/);
});

test("preview budgets account for both file size and line count", () => {
  const text = "a\n".repeat(20_000);
  const blocks = previewBlocks(text, text.length)!;
  assert.equal(blocks.length, 201);
  assert.equal(blocks[1].first, 101);
  assert.equal(blocks.at(-1)?.numbers, "20001");
  assert.equal(blocks.map((block) => block.text).join("\n"), text);
  assert.equal(previewBlocks("a", 2_000_000), null);
  assert.equal(previewBlocks("\n".repeat(100_000), 100_000), null);
});
