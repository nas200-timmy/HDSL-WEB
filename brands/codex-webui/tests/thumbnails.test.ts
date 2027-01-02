import assert from "node:assert/strict";
import test from "node:test";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { ThumbnailCache } from "../server/thumbnails";
import { readTasks, startTask } from "../src/background";

test("thumbnails serialize, reuse the cache, invalidate versions and leave originals intact", async (t) => {
  const sharp = await import("sharp").then((m) => m.default).catch(() => null);
  if (!sharp) return t.skip("Optional Sharp renderer unavailable");
  const root = await fs.mkdtemp(path.join(os.tmpdir(), "web-thumb-"));
  t.after(() => fs.rm(root, { force: true, recursive: true }));
  const data = await sharp({
    create: { width: 1024, height: 768, channels: 3, background: "#865411" },
  })
    .png({ compressionLevel: 0 })
    .toBuffer();
  const file = path.join(root, "input.png");
  await fs.writeFile(file, data);
  const source = { path: file, size: data.length, mime: "image/png", previewTag: "1" };
  const dir = path.join(root, "cache");
  const cache = new ThumbnailCache(dir);
  const phases: string[] = [];
  const get = () =>
    cache.get(
      source,
      (phase) => phases.push(phase),
      () => false,
    );
  const [first, second] = await Promise.all([get(), get()]);
  assert.deepEqual(phases, ["queued", "generating"]);
  assert.equal(first?.status, "generated");
  assert.equal(second?.status, "hit");
  assert.deepEqual(first?.data, second?.data);
  const image = await sharp(first!.data).metadata();
  assert.equal(image.format, "webp");
  assert.equal(image.width, 840);
  assert.equal(image.height, 630);
  const small = new ThumbnailCache(dir, first!.data.length);
  source.previewTag = "2";
  assert.equal(
    (
      await small.get(
        source,
        () => {},
        () => false,
      )
    )?.status,
    "generated",
  );
  assert.equal((await fs.readdir(dir)).length, 1);
  assert.deepEqual(await fs.readFile(file), data);
  assert.equal(
    await small.get(
      source,
      () => {},
      () => true,
    ),
    undefined,
  );
  assert.equal(
    await small.get(
      { ...source, size: 24 },
      () => {},
      () => false,
    ),
    undefined,
  );
  assert.equal(
    await small.get(
      { ...source, mime: "image/gif" },
      () => {},
      () => false,
    ),
    undefined,
  );
  await fs.writeFile(file, Buffer.alloc(data.length));
  source.previewTag = "3";
  assert.equal(await get(), undefined);
});

test("live progress is bounded and cannot revive a cancelled transfer", () => {
  const task = startTask({
    name: "doc.pdf",
    kind: "download",
    stage: "Receiving",
    cancel: () => {},
  });
  task.update({ loaded: 10, total: 100 });
  assert.equal(readTasks()[0].loaded, 10);
  task.finish("cancelled");
  task.update({ loaded: 99 });
  task.finish("done");
  assert.equal(readTasks()[0].outcome, "cancelled");
  assert.equal(readTasks()[0].loaded, 10);
  assert.equal(readTasks()[0].cancel, undefined);
  for (let i = 0; i < 10; i++)
    startTask({ name: String(i), stage: "Preview", kind: "preview" }).finish();
  assert.equal(readTasks().length, 6);
});
