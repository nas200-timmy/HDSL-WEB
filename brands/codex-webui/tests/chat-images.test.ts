import assert from "node:assert/strict";
import test from "node:test";
import { setImmediate as nextTick } from "node:timers/promises";
import { cachedImage, requestImage, storeImage } from "../src/chat-images";
import { loadPreview } from "../src/preview";

const file = "/api/files/raw?path=photo.png&scope=thread&threadId=aa";
const preview = file.replace("/raw?", "/preview?");
const image = new Blob(["png"], { type: "image/png" });

test("requests share a slot and cancel when the last visible instance leaves", async (t) => {
  const starts: string[] = [];
  const signals: AbortSignal[] = [];
  t.mock.method(globalThis, "fetch", (url: string, init: RequestInit) => {
    starts.push(url);
    signals.push(init.signal!);
    return new Promise((_resolve, reject) =>
      init.signal!.addEventListener("abort", () => reject(new Error("cancelled"))),
    );
  });
  const unexpected = () => assert.fail("cancelled callback");
  const a = requestImage("a", unexpected);
  const dup = requestImage("a", unexpected);
  const b = requestImage("b", unexpected);
  const c = requestImage("c", unexpected);
  const d = requestImage("d", unexpected);
  assert.deepEqual(starts, ["a", "b"]);
  a();
  c();
  assert.equal(signals[0].aborted, false);
  dup();
  await nextTick();
  assert.deepEqual(starts, ["a", "b", "d"]);
  b();
  d();
  await nextTick();
  assert.ok(signals.every((signal) => signal.aborted));
});

test("only a matching permission-checked image version is shared with the file drawer", async (t) => {
  storeImage(file, image, '"version"');
  assert.equal(cachedImage(file.replace("aa", "bb")), undefined);
  const fetch = t.mock.method(globalThis, "fetch", async (_url: string, init: RequestInit) => {
    assert.equal(new Headers(init.headers).get("If-None-Match"), '"version"');
    return new Response(null, { status: 304 });
  });
  const load = () =>
    loadPreview(
      "photo.png",
      preview,
      async () => assert.fail(),
      false,
      new AbortController().signal,
      () => {},
      false,
      {},
    );
  const result = await load();
  assert.equal(result.source, image);
  fetch.mock.mockImplementation(
    async () => new Response(JSON.stringify({ error: "Gone" }), { status: 404 }),
  );
  await assert.rejects(load(), /Gone/);
  fetch.mock.mockImplementation(
    async () =>
      new Response("new", {
        headers: {
          "X-Preview-Kind": "image",
          "X-Preview-Bytes": "3",
          "Content-Type": "image/png",
          ETag: '"changed"',
        },
      }),
  );
  await load();
  assert.equal(await cachedImage(file)?.blob.text(), "new");
  assert.equal(cachedImage(file)?.tag, '"changed"');
});

test("image cache is bounded by entry count and total bytes", () => {
  for (let i = 0; i < 25; i++) storeImage(String(i), image, "tag");
  assert.equal(cachedImage("0"), undefined);
  assert.equal(cachedImage("24")?.blob, image);
  const large = new Blob([new Uint8Array(7 * 1024 * 1024)]);
  storeImage("large1", large, "tag");
  storeImage("large2", large, "tag");
  assert.equal(cachedImage("large1"), undefined);
  assert.equal(cachedImage("large2")?.blob, large);
});
