import test from "node:test";
import assert from "node:assert/strict";
import { isOfficialAccountSource, matchPanelAccount, officialAccountBadge } from "../src/minimax/modelSources.ts";
import type { PanelAccountOption } from "../src/minimax/types.ts";

function account(key: string, label: string, baseUrl: string, models: string[]): PanelAccountOption {
  return { key, label, vendor: "custom", protocol: "openai-completions", baseUrl, maskedKey: "sk-***", models, defaultModel: models[0] ?? "" };
}

test("官方账号来源：登录账号与官方 API Key 路由", () => {
  assert.equal(isOfficialAccountSource({ providerId: "minimax", source: "provider", kind: "minimax-managed" }), true);
  assert.equal(isOfficialAccountSource({ providerId: "minimax_api", source: "minimax_api", kind: "minimax-api-key" }), true);
  assert.equal(isOfficialAccountSource({ providerId: "minimax_api", source: "", kind: "" }), true);
  // 用户自己在 config.yaml 里配的 minimax 供应商不是官方账号。
  assert.equal(isOfficialAccountSource({ providerId: "minimax", source: "provider", kind: "custom" }), false);
  assert.equal(isOfficialAccountSource({ providerId: "openrouter", source: "provider", kind: "custom" }), false);
  assert.deepEqual(
    [officialAccountBadge("minimax-managed", "provider"), officialAccountBadge("minimax-api-key", "minimax_api"), officialAccountBadge("custom", "custom_provider")],
    ["登录账号", "API Key", "官方"],
  );
});

test("面板账号匹配：记住的 provider_id 优先，缺失时按名称 + 接口地址", () => {
  const accounts = [account("acct-3", "同名", "https://a.example.com/v1", ["m1"])];
  const probe = { providerId: "custom_provider:keep", name: "同名", baseUrl: "https://a.example.com/v1", source: "custom_provider" };
  assert.equal(matchPanelAccount(probe, accounts, { "acct-3": "custom_provider:keep" })?.key, "acct-3");
  // 记住的 provider 已经不在运行时列表里：这条线索作废，退回名称 + 接口地址匹配。
  assert.equal(
    matchPanelAccount(probe, accounts, { "acct-3": "custom_provider:gone" }, new Set(["custom_provider:keep"]))?.key,
    "acct-3",
  );
  // 线索作废且名称 / 地址都对不上：不认。
  assert.equal(
    matchPanelAccount({ ...probe, name: "别的名字" }, accounts, { "acct-3": "custom_provider:gone" }, new Set(["custom_provider:keep"])),
    null,
  );
  // config.yaml 里的供应商即使同名同地址也不算面板账号。
  assert.equal(matchPanelAccount({ ...probe, source: "provider" }, accounts), null);
  // 同名但接口地址不同：留给本地供应商。
  assert.equal(matchPanelAccount({ ...probe, baseUrl: "https://b.example.com/v1" }, accounts), null);
  // 同名多个且没有地址：无法区分，不认。
  const two = [account("a", "同名", "https://a.example.com/v1", []), account("b", "同名", "https://b.example.com/v1", [])];
  assert.equal(matchPanelAccount({ providerId: "custom_provider:x", name: "同名", baseUrl: "", source: "custom_provider" }, two), null);
  // 尾斜杠与大小写不影响匹配。
  assert.equal(matchPanelAccount({ ...probe, baseUrl: "https://A.example.com/v1/" }, accounts)?.key, "acct-3");
});
