import test from "node:test";
import assert from "node:assert/strict";
import { demoFiles } from "../src/demo-files";

test("demo file edits persist across reads with byte counts and stay local to the project", () => {
  const root = "one";
  const path = "src/server/users.ts";
  const read = { type: "fs.read", path, scope: "workspace" as const };
  const contents = demoFiles(read, root).file?.content;
  assert.match(contents || "", /z.object/);
  const content = "你好\n";
  const saved = demoFiles({ ...read, type: "fs.write", content }, root);
  assert.equal(saved.file?.size, 7);
  assert.equal(demoFiles(read, root).file?.content, content);
  assert.equal(demoFiles(read, "two").file?.content, contents);
  assert.equal(demoFiles({ ...read, scope: "thread" }, root).error, "File not found");
});

test("demo list, case-insensitive search and delete share the same session files", () => {
  const root = "a";
  const create = { type: "fs.create", scope: "thread" as const, name: "new.ts" };
  assert.equal(demoFiles(create, root).file?.path, "new.ts");
  assert.match(demoFiles(create, root).error || "", /exists/);
  const find = { ...create, type: "fs.search", query: "NEW.TS" };
  assert.deepEqual(demoFiles(find, root).entries, [
    { name: "new.ts", type: "file", path: "new.ts" },
  ]);
  assert.deepEqual(demoFiles(find, "b").entries, []);
  const list = { ...create, type: "fs.list" };
  assert.equal(demoFiles(list, root).entries?.length, 2);
  demoFiles({ ...create, type: "fs.delete", path: "new.ts" }, root);
  assert.deepEqual(demoFiles(find, root).entries, []);
  assert.equal(demoFiles(list, root).entries?.length, 1);
});

test("demo expands each folder once and keeps directory names reserved", () => {
  const list = { type: "fs.list", scope: "workspace" as const, path: "src" };
  assert.deepEqual(demoFiles(list, "project").entries, [
    { name: "server", path: "src/server", type: "directory" },
  ]);
  const create = { type: "fs.create", scope: "workspace" as const, name: "src" };
  assert.match(demoFiles(create, "project").error || "", /exists/);
  assert.match(demoFiles({ ...create, name: "../name" }, "project").error || "", /Invalid/);
});
