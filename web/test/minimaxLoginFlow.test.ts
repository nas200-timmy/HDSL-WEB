import test from "node:test";
import assert from "node:assert/strict";
import { extractLoginDescriptor } from "../src/minimax/loginFlow.ts";

test("解析官方 app-server account/login/start 真实平铺返回（驼峰字段）", () => {
  // 来自本地官方 @minimax-ai/code@0.8.9 实测返回结构
  const real = {
    state: "authorizing",
    loginId: "6da1386c-0fa4-46ec-9272-a600d14ee417",
    verificationUri: "https://account.minimax.cn/oauth-auth?user_code=S9B8-MJZD",
    verificationUriComplete: "https://account.minimax.cn/oauth-authorize?code=abc",
    userCode: "S9B8-MJZD",
    expiresAtMs: 1798814491313,
  };
  const d = extractLoginDescriptor(real);
  assert.ok(d);
  assert.equal(d.state, "authorizing");
  assert.equal(d.url, "https://account.minimax.cn/oauth-authorize?code=abc", "优先使用完整免手输授权链接");
  assert.equal(d.userCode, "S9B8-MJZD");
  assert.equal(d.loginId, real.loginId);
  assert.equal(d.expiresAtMs, 1798814491313);
});

test("支持 account/read 快照嵌套 pendingLogin 与下划线字段回退", () => {
  const snapshot = {
    state: "authorizing",
    pendingLogin: {
      loginId: "lg-2",
      verification_uri: "https://account.minimax.io/verify",
      user_code: "ABCD-EFGH",
      expires_at_ms: 1798814500000,
    },
  };
  const d = extractLoginDescriptor(snapshot);
  assert.ok(d);
  assert.equal(d.state, "authorizing");
  assert.equal(d.url, "https://account.minimax.io/verify");
  assert.equal(d.userCode, "ABCD-EFGH");
  assert.equal(d.loginId, "lg-2");
  assert.equal(d.expiresAtMs, 1798814500000);

  assert.equal(extractLoginDescriptor(null), null);
  assert.equal(extractLoginDescriptor({}), null);
  const auth = extractLoginDescriptor({ state: "authenticated", generation: 3 });
  assert.ok(auth);
  assert.equal(auth.state, "authenticated");
  assert.equal(auth.url, "");
});
