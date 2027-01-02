import test from "node:test";
import assert from "node:assert/strict";
import {
  draftToSelectExtra,
  findModelForEntry,
  isManagedAccountModel,
  pickerSourceContext,
  toPickerEntries,
  toPickerEntry,
} from "../src/minimax/modelPickerAdapter.ts";
import type { ModelInfo } from "../src/minimax/types.ts";

function model(providerId: string, modelId: string, extra: Partial<ModelInfo> = {}): ModelInfo {
  return {
    providerId, modelId, displayName: modelId, providerName: providerId, providerKind: "", providerSource: "",
    configurationSource: "", selected: false, variant: "", supportedVariants: [], effortOptions: [],
    thinkingMode: "", thinkingDefaultValue: "", defaultEffort: "", contextLimit: 0, maxOutputTokens: 0,
    contextWindowOptions: [], contextWindowOptionHints: {}, contextWindowOptionBadges: {},
    contextWindowOptionTooltips: {}, defaultContextLimit: 0, advisorRecommended: false, imageInput: false,
    enabled: true, ...extra,
  };
}

test("官方登录账号行映射成 follow-active，未登录时标成不可用", () => {
  const m = model("minimax", "MiniMax-M4", {
    providerSource: "provider", providerKind: "minimax-managed", providerName: "MiniMax",
    effortOptions: ["low", "high"], contextWindowOptions: [400000, 1000000], contextLimit: 1000000,
    thinkingMode: "forced_on",
  });
  assert.equal(isManagedAccountModel(m), true);
  const entry = toPickerEntry(m, { accountLoggedIn: true });
  assert.deepEqual(entry.modelSource, { kind: "follow-active" });
  assert.equal(entry.accountLabel, "MiniMax 账号");
  assert.equal(entry.resolvedAccountRef, "minimax");
  assert.equal(entry.available, undefined);
  assert.deepEqual(entry.contextWindowOptions, [400000, 1000000]);
  assert.equal(entry.thinkingConfig?.mode, "forced_on");

  const loggedOut = toPickerEntry(m, { accountLoggedIn: false });
  assert.equal(loggedOut.available, false);
  const unknown = toPickerEntry(m, { accountLoggedIn: null });
  assert.equal(unknown.available, undefined);
  assert.equal(pickerSourceContext(false).accounts[0].status, "reauth");
  assert.equal(pickerSourceContext(true).accounts[0].status, "ready");
});

test("自有 API Key、自建供应商与面板账号同步出来的供应商都是 provider-owned", () => {
  const apiKey = model("minimax_api", "MiniMax-M4", { providerSource: "minimax_api", providerKind: "minimax-api-key" });
  const custom = model("custom_provider:abc", "deepseek-chat", { providerSource: "custom_provider", providerKind: "custom", providerName: "DeepSeek 面板号" });
  const config = model("openrouter", "qwen3-max", { providerSource: "provider", providerKind: "custom", providerName: "OpenRouter" });
  for (const m of [apiKey, custom, config]) {
    assert.equal(isManagedAccountModel(m), false, m.providerId);
    assert.deepEqual(toPickerEntry(m, { accountLoggedIn: true }).modelSource, { kind: "provider-owned" });
  }
  // 上下文窗口档位只有官方接口能写，别的供应商不给出档位。
  const withOptions = toPickerEntry({ ...custom, contextWindowOptions: [128000, 256000] }, { accountLoggedIn: true });
  assert.equal(withOptions.contextWindowOptions, undefined);
  // 思考开关的默认值按运行时原样带过去。
  const sw = toPickerEntry({ ...custom, thinkingMode: "switchable", thinkingDefaultValue: "true", supportedVariants: ["", "thinking"] }, { accountLoggedIn: true });
  assert.deepEqual(sw.thinkingConfig, { mode: "switchable", default_value: "true" });
});

test("目录只收启用的模型，本地记住的思考强度挂在条目上", () => {
  const models = [
    model("minimax", "MiniMax-M4", { providerKind: "minimax-managed" }),
    model("minimax", "MiniMax-M3", { providerKind: "minimax-managed", enabled: false }),
  ];
  const entries = toPickerEntries(models, { accountLoggedIn: true, effortFor: (p, id) => (id === "MiniMax-M4" ? "high" : undefined) });
  assert.equal(entries.length, 1);
  assert.deepEqual(entries[0].thinking, { effort: "high" });
});

test("草稿 → 选模型请求的附加字段，条目能按 provider / model / variant 找回来", () => {
  assert.deepEqual(draftToSelectExtra({}), {});
  assert.deepEqual(draftToSelectExtra({ variant: "" }), { variant: "" });
  assert.deepEqual(draftToSelectExtra({ thinkingEffort: "high" }), { thinking: { effort: "high" } });
  // null 是「不覆盖，交给引擎」，对运行时来说就是默认档。
  assert.deepEqual(draftToSelectExtra({ thinkingEffort: null }), { thinking: { effort: "default" } });
  assert.deepEqual(draftToSelectExtra({ variant: "thinking", thinkingEffort: "low" }), { variant: "thinking", thinking: { effort: "low" } });

  const models = [
    model("minimax", "MiniMax-M4", { variant: "" }),
    model("minimax", "MiniMax-M4", { variant: "thinking" }),
  ];
  const entries = toPickerEntries(models, { accountLoggedIn: true });
  assert.equal(findModelForEntry(models, entries[1])?.variant, "thinking");
  assert.equal(findModelForEntry(models, { ...entries[0], variant: "nope" }), null);
});
