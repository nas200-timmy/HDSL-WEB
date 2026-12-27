import test from "node:test";
import assert from "node:assert/strict";
import { loginRedirectTarget, safeLoginNext } from "../src/pages/loginRedirect.ts";

test("loginRedirectTarget 优先使用合法的 ?next= 参数", () => {
  assert.equal(loginRedirectTarget("?next=%2Fpi%2Fabc%3Fa%3D1", "/ignored"), "/pi/abc?a=1");
  assert.equal(loginRedirectTarget("?next=/instances", null), "/instances");
});

test("loginRedirectTarget 拒绝外部与双斜杠跳转并回退 from 或首页", () => {
  assert.equal(loginRedirectTarget("?next=%2F%2Fevil.example%2F", "/from"), "/from");
  assert.equal(loginRedirectTarget("?next=https%3A%2F%2Fevil.example", "/from"), "/from");
  assert.equal(loginRedirectTarget("?next=%2F%5Cevil.example", "/from"), "/from");
  assert.equal(loginRedirectTarget("?next=javascript%3Aalert(1)", null), "/");
  assert.equal(loginRedirectTarget("", null), "/");
  assert.equal(loginRedirectTarget("", "//evil"), "/");
});

test("safeLoginNext 只接受单斜杠相对站内路径", () => {
  assert.equal(safeLoginNext("/pi/1"), "/pi/1");
  assert.equal(safeLoginNext("//host"), null);
  assert.equal(safeLoginNext("pi/1"), null);
});
