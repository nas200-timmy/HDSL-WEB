import test from "node:test";
import assert from "node:assert/strict";
import { tryCopyClipboardText } from "../src/rescue/clipboard.ts";

test("clipboard API 可用且成功时直接返回 true，不走降级", async () => {
  let execCalled = 0;
  const ok = await tryCopyClipboardText("hello", {
    clipboardWrite: async () => { /* ok */ },
    execCommandCopy: () => { execCalled++; return true; },
  });
  assert.equal(ok, true);
  assert.equal(execCalled, 0);
});

test("clipboard API 抛错时降级 execCommand", async () => {
  let seen = "";
  const ok = await tryCopyClipboardText("fallback", {
    clipboardWrite: async () => { throw new Error("denied"); },
    execCommandCopy: (text) => { seen = text; return true; },
  });
  assert.equal(ok, true);
  assert.equal(seen, "fallback");
});

test("execCommand 返回 false（未抛错）也判失败，由上层弹手动复制框", async () => {
  const ok = await tryCopyClipboardText("fail", {
    clipboardWrite: async () => { throw new Error("denied"); },
    execCommandCopy: () => false,
  });
  assert.equal(ok, false);
});

test("空字符串不写入，直接返回 false", async () => {
  let called = false;
  const ok = await tryCopyClipboardText("", {
    clipboardWrite: async () => { called = true; },
    execCommandCopy: () => { called = true; return true; },
  });
  assert.equal(ok, false);
  assert.equal(called, false);
});
