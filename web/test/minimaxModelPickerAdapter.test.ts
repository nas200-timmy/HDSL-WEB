import test from "node:test";
import assert from "node:assert/strict";
import {
  isManagedAccountModel,
  toPickerEntry,
} from "../src/minimax/modelPickerAdapter.ts";
import { currentEffortValue, effortScaleFor } from "../src/minimax/webui/projection/effort-scale.ts";
import { resolveEffortOptions } from "../src/minimax/webui/projection/thinking-control.ts";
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

test("本地记住的思考强度挂在条目上", () => {
  const m = model("minimax", "MiniMax-M4", { providerKind: "minimax-managed" });
  assert.equal(toPickerEntry(m, { accountLoggedIn: true }).thinking, undefined);
  assert.deepEqual(toPickerEntry(m, { accountLoggedIn: true, effortFor: () => "high" }).thinking, { effort: "high" });
});

test("不支持思考的自定义模型不会得到假开关，补了档位的模型显示多档滑杆", () => {
  const noThinking = toPickerEntry(
    model("custom_provider:x", "plain-model", { providerSource: "custom_provider", reasoning: false }),
    { accountLoggedIn: true },
  );
  assert.deepEqual(noThinking.thinkingConfig, { mode: "forced_off" });
  assert.deepEqual(effortScaleFor(noThinking).stops, []);
  assert.equal(effortScaleFor(noThinking).disabled, true);

  const multi = toPickerEntry(
    model("custom_provider:x", "effort-model", {
      providerSource: "custom_provider", thinkingMode: "forced_on", effortOptions: ["low", "medium", "high"],
    }),
    { accountLoggedIn: true },
  );
  assert.deepEqual(effortScaleFor(multi).stops.map((s) => s.value), ["default", "low", "medium", "high"]);
  assert.equal(effortScaleFor(multi).disabled, false);
  assert.ok(!resolveEffortOptions(multi).includes("on"));
});

test("开关模型运行时未给 variant（空串）时回退到 default_value，不默认显示关闭", () => {
  const sw = toPickerEntry(
    model("custom_provider:q", "qwen-x", {
      providerSource: "custom_provider", thinkingMode: "switchable", thinkingDefaultValue: "true", variant: "", reasoning: true,
    }),
    { accountLoggedIn: true },
  );
  assert.equal(sw.variant, undefined);
  assert.deepEqual(effortScaleFor(sw).stops.map((s) => s.value), ["off", "on"]);
  assert.equal(currentEffortValue(sw, {}), "on");
});
