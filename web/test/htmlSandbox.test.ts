import test from "node:test";
import assert from "node:assert/strict";
import { isSafeRelativeAssetRef, INTERACTIVE_PREVIEW_CSP, STATIC_PREVIEW_CSP } from "../src/rescue/htmlSandbox.ts";

test("本地相对 .js/.css 路径白名单：拒绝绝对 URL、盘符、反斜杠和目录穿越", () => {
  assert.equal(isSafeRelativeAssetRef("style.css"), true);
  assert.equal(isSafeRelativeAssetRef("./js/app.js?v=1"), true);
  assert.equal(isSafeRelativeAssetRef("assets/lib/app.js"), true);
  assert.equal(isSafeRelativeAssetRef("https://evil.example/x.js"), false);
  assert.equal(isSafeRelativeAssetRef("//evil.example/x.js"), false);
  assert.equal(isSafeRelativeAssetRef("/etc/passwd"), false);
  assert.equal(isSafeRelativeAssetRef("C:\\x.js"), false);
  assert.equal(isSafeRelativeAssetRef("../outside.js"), false);
  assert.equal(isSafeRelativeAssetRef("a/../../outside.js"), false);
});

test("CSP 策略禁网且静态档禁脚本、交互档不携带同源凭据权限", () => {
  assert.ok(STATIC_PREVIEW_CSP.includes("script-src 'none'"));
  assert.ok(STATIC_PREVIEW_CSP.includes("connect-src 'none'"));
  assert.ok(INTERACTIVE_PREVIEW_CSP.includes("connect-src 'none'"));
});
