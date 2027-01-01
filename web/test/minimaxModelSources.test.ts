import test from "node:test";
import assert from "node:assert/strict";
import {
  buildModelSourceTree,
  filterSourceTree,
  isOfficialAccountSource,
  locateModel,
  matchPanelAccount,
  sourceShortLabel,
} from "../src/minimax/modelSources.ts";
import type { ModelInfo, ModelProviderRef, PanelAccountOption } from "../src/minimax/types.ts";

function model(providerId: string, modelId: string, extra: Partial<ModelInfo> = {}): ModelInfo {
  return {
    providerId,
    modelId,
    displayName: modelId,
    providerName: providerId,
    providerKind: "",
    providerSource: "",
    configurationSource: "",
    selected: false,
    variant: "",
    supportedVariants: [],
    effortOptions: [],
    thinkingMode: "",
    contextLimit: 0,
    maxOutputTokens: 0,
    contextWindowOptions: [],
    contextWindowOptionHints: {},
    contextWindowOptionBadges: {},
    contextWindowOptionTooltips: {},
    defaultContextLimit: 0,
    advisorRecommended: false,
    imageInput: false,
    enabled: true,
    ...extra,
  };
}

function provider(providerId: string, extra: Partial<ModelProviderRef> = {}): ModelProviderRef {
  return { providerId, name: providerId, source: "", kind: "", baseUrl: "", enabled: true, ...extra };
}

function account(key: string, label: string, baseUrl: string, models: string[]): PanelAccountOption {
  return { key, label, vendor: "custom", protocol: "openai-completions", baseUrl, maskedKey: "sk-***", models, defaultModel: models[0] ?? "" };
}

test("官方账号、面板账号与 TUI 供应商分成三个分区", () => {
  const sections = buildModelSourceTree({
    models: [
      model("minimax", "MiniMax-M4", { providerSource: "provider", providerKind: "minimax-managed", providerName: "MiniMax" }),
      model("minimax_api", "MiniMax-M4", { providerSource: "minimax_api", providerKind: "minimax-api-key", providerName: "MiniMax API Key" }),
      model("custom_provider:abc", "deepseek-chat", { providerSource: "custom_provider", providerKind: "custom", providerName: "DeepSeek 面板号" }),
      model("custom_provider:xyz", "gpt-5", { providerSource: "custom_provider", providerKind: "custom", providerName: "我的 OpenAI" }),
      model("openrouter", "qwen3-max", { providerSource: "provider", providerKind: "custom", providerName: "OpenRouter" }),
    ],
    providers: [
      provider("minimax", { name: "MiniMax", source: "provider", kind: "minimax-managed" }),
      provider("minimax_api", { name: "MiniMax API Key", source: "minimax_api", kind: "minimax-api-key" }),
      provider("custom_provider:abc", { name: "DeepSeek 面板号", source: "custom_provider", kind: "custom", baseUrl: "https://api.deepseek.com/v1" }),
      provider("custom_provider:xyz", { name: "我的 OpenAI", source: "custom_provider", kind: "custom", baseUrl: "https://api.openai.com/v1" }),
      provider("openrouter", { name: "OpenRouter", source: "provider", kind: "custom", baseUrl: "https://openrouter.ai/api/v1" }),
    ],
    panelAccounts: [account("acct-1", "DeepSeek 面板号", "https://api.deepseek.com/v1", ["deepseek-chat", "deepseek-reasoner"])],
    accountLoggedIn: true,
  });

  assert.deepEqual(sections.map((s) => s.kind), ["account", "panel", "tui"]);
  const [accountSection, panelSection, tuiSection] = sections;

  // 官方账号：登录账号排在 API Key 前面。
  assert.deepEqual(accountSection.sources.map((s) => s.badge), ["登录账号", "API Key"]);
  assert.equal(accountSection.count, 2);

  // 面板账号：按名称 + 接口地址认出已接入的供应商。
  assert.equal(panelSection.sources.length, 1);
  const panel = panelSection.sources[0];
  assert.equal(panel.id, "acct-1");
  assert.equal(panel.linked, true);
  assert.equal(panel.badge, "已接入");
  assert.deepEqual(panel.families.flatMap((f) => f.models.map((m) => m.modelId)), ["deepseek-chat"]);

  // 其余自建 / config.yaml 供应商都归 TUI。
  assert.deepEqual(tuiSection.sources.map((s) => s.id).sort(), ["custom_provider:xyz", "openrouter"]);
});

test("未接入的面板账号用面板模型清单，点模型即接入", () => {
  const sections = buildModelSourceTree({
    models: [],
    panelAccounts: [account("acct-2", "阿里云百炼", "https://dashscope.aliyuncs.com/compatible-mode/v1", ["qwen3-max", "qwen3.5-plus"])],
  });
  const source = sections[1].sources[0];
  assert.equal(source.linked, false);
  assert.equal(source.badge, "未接入");
  assert.equal(source.count, 2);
  assert.deepEqual(source.families.map((f) => f.name), ["Qwen"]);
  assert.equal(source.families[0].models[0].runtime, null);
  assert.equal(source.families[0].models[0].panelAccountKey, "acct-2");
});

test("接入时记住的 provider_id 优先于名称匹配，供应商已不存在则忽略", () => {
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
  // 同名但接口地址不同：留给 TUI 分组。
  assert.equal(matchPanelAccount({ ...probe, baseUrl: "https://b.example.com/v1" }, accounts), null);
});

test("未登录时官方登录账号标为不可用，账号状态未知时不标", () => {
  const models = [model("minimax", "MiniMax-M4", { providerSource: "provider", providerKind: "minimax-managed" })];
  const loggedOut = buildModelSourceTree({ models, accountLoggedIn: false });
  assert.equal(loggedOut[0].sources[0].unavailable, "尚未登录 MiniMax 账号");
  const unknown = buildModelSourceTree({ models, accountLoggedIn: null });
  assert.equal(unknown[0].sources[0].unavailable, "");
  // API Key 路由不依赖登录态。
  const apiKey = buildModelSourceTree({
    models: [model("minimax_api", "MiniMax-M4", { providerSource: "minimax_api", providerKind: "minimax-api-key" })],
    accountLoggedIn: false,
  });
  assert.equal(apiKey[0].sources[0].unavailable, "");
});

test("供应商列表拿不到时退回模型自带字段与 id 判定", () => {
  assert.equal(isOfficialAccountSource({ providerId: "minimax", source: "provider", kind: "" }), true);
  assert.equal(isOfficialAccountSource({ providerId: "minimax", source: "provider", kind: "custom" }), false);
  const sections = buildModelSourceTree({
    models: [
      model("minimax", "MiniMax-M4", { providerSource: "provider", providerKind: "" }),
      model("custom_provider:abc", "deepseek-chat", { providerSource: "custom_provider", providerKind: "", providerName: "DeepSeek 面板号" }),
    ],
    panelAccounts: [account("acct-4", "DeepSeek 面板号", "https://api.deepseek.com/v1", ["deepseek-chat"])],
  });
  assert.equal(sections[0].sources[0].id, "minimax");
  assert.equal(sections[1].sources[0].id, "acct-4");
  assert.equal(sections[2].sources.length, 0);
});

test("搜索：来源名命中保留全部模型，模型命中只保留该模型", () => {
  const sections = buildModelSourceTree({
    models: [
      model("custom_provider:abc", "deepseek-chat", { providerSource: "custom_provider", providerKind: "custom", providerName: "DeepSeek" }),
      model("custom_provider:abc", "deepseek-reasoner", { providerSource: "custom_provider", providerKind: "custom", providerName: "DeepSeek" }),
      model("custom_provider:xyz", "gpt-5", { providerSource: "custom_provider", providerKind: "custom", providerName: "OpenAI" }),
    ],
  });
  const bySource = filterSourceTree(sections, "deepseek");
  assert.equal(bySource[2].sources.length, 1);
  assert.equal(bySource[2].sources[0].count, 2);

  const byModel = filterSourceTree(sections, "gpt-5");
  assert.equal(byModel[2].sources.length, 1);
  assert.deepEqual(byModel[2].sources[0].families.flatMap((f) => f.models.map((m) => m.modelId)), ["gpt-5"]);

  const bySection = filterSourceTree(sections, "供应商");
  assert.equal(bySection[2].sources.length, 2);
  assert.equal(filterSourceTree(sections, "  "), sections);
});

test("locateModel 按 provider 区分同名模型，并给出触发按钮短标签", () => {
  const sections = buildModelSourceTree({
    models: [
      model("minimax", "MiniMax-M4", { providerSource: "provider", providerKind: "minimax-managed" }),
      model("custom_provider:abc", "MiniMax-M4", { providerSource: "custom_provider", providerKind: "custom", providerName: "中转" }),
    ],
  });
  const official = locateModel(sections, "minimax", "MiniMax-M4");
  assert.equal(official?.section.kind, "account");
  const relay = locateModel(sections, "custom_provider:abc", "MiniMax-M4");
  assert.equal(relay?.section.kind, "tui");
  assert.equal(locateModel(sections, "custom_provider:abc", "nope"), null);
  assert.deepEqual([sourceShortLabel("account"), sourceShortLabel("panel"), sourceShortLabel("tui")], ["账号", "面板", "TUI"]);
});
