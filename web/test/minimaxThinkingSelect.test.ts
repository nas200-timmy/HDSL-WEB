import test from "node:test";
import assert from "node:assert/strict";
import {
  buildProviderModelsUpdateBody,
  effortSelectExtra,
  mcodeEffortsFromMode,
  modelThinkingPatchForMode,
  selectionThinkingBody,
  thinkingPatchAlreadyApplied,
} from "../src/minimax/thinkingSelect.ts";
import type { ModelInfo } from "../src/minimax/types.ts";
import type { ChatReasoningMode } from "../src/types.ts";

function model(providerId: string, modelId: string, extra: Partial<ModelInfo> = {}): ModelInfo {
  return {
    providerId, modelId, displayName: modelId, providerName: providerId, providerKind: "", providerSource: "custom_provider",
    configurationSource: "", selected: false, variant: "", supportedVariants: [], effortOptions: [],
    thinkingMode: "", thinkingDefaultValue: "", defaultEffort: "", contextLimit: 0, maxOutputTokens: 0,
    contextWindowOptions: [], contextWindowOptionHints: {}, contextWindowOptionBadges: {},
    contextWindowOptionTooltips: {}, defaultContextLimit: 0, advisorRecommended: false, imageInput: false,
    enabled: true, ...extra,
  };
}

function mode(extra: Partial<ChatReasoningMode> & Pick<ChatReasoningMode, "kind">): ChatReasoningMode {
  return { canDisable: false, efforts: [], minBudget: 0, maxBudget: 0, source: "builtin", ...extra };
}

test("内置表 effort/budget 映射成 mcode effort_options 纯档位（过滤 none/off/default）", () => {
  assert.deepEqual(mcodeEffortsFromMode(mode({ kind: "effort", efforts: ["none", "low", "medium", "high", "none"] })), ["low", "medium", "high"]);
  assert.deepEqual(mcodeEffortsFromMode(mode({ kind: "budget", efforts: [] })), ["low", "medium", "high", "xhigh"]);
  assert.deepEqual(mcodeEffortsFromMode(mode({ kind: "budget", maxBudget: 8192, efforts: [] })), ["low", "medium", "high"]);
});

test("modelThinkingPatchForMode 按 kind 和 canDisable 产出 wire 思考配置", () => {
  const canDisableEffort = modelThinkingPatchForMode(mode({ kind: "effort", canDisable: true, efforts: ["low", "high"] }));
  assert.deepEqual(canDisableEffort, {
    reasoning: true,
    effort_options: ["low", "high"],
    thinking_config: { mode: "switchable", default_value: "true" },
  });

  const noDisableEffort = modelThinkingPatchForMode(mode({ kind: "effort", canDisable: false, efforts: ["low", "medium", "high"] }));
  assert.equal((noDisableEffort.thinking_config as { mode: string }).mode, "forced_on");
  assert.deepEqual(noDisableEffort.effort_options, ["low", "medium", "high"]);

  assert.deepEqual(modelThinkingPatchForMode(mode({ kind: "toggle", canDisable: true })), {
    reasoning: true,
    thinking_config: { mode: "switchable", default_value: "true" },
  });
  assert.deepEqual(modelThinkingPatchForMode(mode({ kind: "none" })), { reasoning: false });
});

test("thinkingPatchAlreadyApplied：视图层 mode 显示为 forced_on 也不会误判成未生效而反复重写", () => {
  const patch = modelThinkingPatchForMode(mode({ kind: "effort", canDisable: true, efforts: ["low", "medium", "high"] }));
  // mcode F0l 对有 effortOptions 的 custom_provider 在视图层返回 thinking_config.mode = forced_on。
  const synced = model("custom_provider:ds", "deepseek-x", { effortOptions: ["low", "medium", "high"], thinkingMode: "forced_on", reasoning: true });
  assert.equal(thinkingPatchAlreadyApplied(synced, patch), true);

  const unsynced = model("custom_provider:ds", "deepseek-x", { effortOptions: [], thinkingMode: "switchable", reasoning: true });
  assert.equal(thinkingPatchAlreadyApplied(unsynced, patch), false);

  const togglePatch = modelThinkingPatchForMode(mode({ kind: "toggle", canDisable: true }));
  assert.equal(thinkingPatchAlreadyApplied(model("custom_provider:a", "m", { thinkingMode: "switchable" }), togglePatch), true);
  assert.equal(thinkingPatchAlreadyApplied(model("custom_provider:a", "m", { thinkingMode: "", effortOptions: [] }), togglePatch), false);
});

test("buildProviderModelsUpdateBody 保留其它模型与旧思考配置，不丢供应商下其它模型", () => {
  const existing = [
    model("p", "a", { effortOptions: ["low", "high"], thinkingMode: "forced_on", reasoning: true, thinkingDefaultValue: "" }),
    model("p", "b", { thinkingMode: "switchable", thinkingDefaultValue: "true" }),
  ];
  const patch = modelThinkingPatchForMode(mode({ kind: "effort", canDisable: true, efforts: ["minimal", "low", "high"] }));
  const body = buildProviderModelsUpdateBody(existing, "b", patch);
  assert.equal(body.length, 2);
  // 模型 a 原样保留 effort_options
  assert.deepEqual(body[0].effort_options, ["low", "high"]);
  // 模型 b 被打上补丁
  assert.deepEqual(body[1].effort_options, ["minimal", "low", "high"]);

  // 从多档模型改成纯开关：删掉旧 effort_options
  const toToggle = modelThinkingPatchForMode(mode({ kind: "toggle", canDisable: true }));
  const afterToggle = buildProviderModelsUpdateBody(existing, "a", toToggle);
  assert.equal("effort_options" in afterToggle[0], false);
  assert.equal((afterToggle[0].thinking_config as { mode: string }).mode, "switchable");
});

test("effortSelectExtra：多档只发 thinking.effort 不带 variant，纯开关带合法 variant", () => {
  const multiForced = model("custom_provider:x", "m", { effortOptions: ["low", "medium", "high"], thinkingMode: "forced_on" });
  assert.deepEqual(effortSelectExtra(multiForced, "high"), { thinking: { effort: "high" } });
  assert.deepEqual(effortSelectExtra(multiForced, "default"), { thinking: { effort: "default" } });
  assert.equal("variant" in effortSelectExtra(multiForced, "high"), false);

  const multiSwitch = model("custom_provider:x", "m", { effortOptions: ["low", "high"], thinkingMode: "switchable" });
  assert.deepEqual(effortSelectExtra(multiSwitch, "low"), { thinking: { effort: "low" } });

  const toggle = model("custom_provider:x", "m", { thinkingMode: "switchable", thinkingDefaultValue: "true" });
  assert.deepEqual(effortSelectExtra(toggle, "off"), { variant: "", thinking: { effort: "off" } });
  assert.deepEqual(effortSelectExtra(toggle, "on"), { variant: "thinking", thinking: {} });
});

test("selectionThinkingBody：发送体带上本地记住的思考档位，无记录时回退非空 variant", () => {
  const mem = new Map<string, string>();
  const prev = (globalThis as { localStorage?: Storage }).localStorage;
  (globalThis as { localStorage: unknown }).localStorage = {
    getItem: (k: string) => (mem.has(k) ? mem.get(k)! : null),
    setItem: (k: string, v: string) => { mem.set(k, v); },
    removeItem: (k: string) => { mem.delete(k); },
  };
  try {
    const m = model("custom_provider:ds", "m1", { effortOptions: ["low", "high"], thinkingMode: "forced_on" });
    assert.deepEqual(selectionThinkingBody(m), {});

    mem.set("mm.effort.custom_provider:ds/m1", "high");
    assert.deepEqual(selectionThinkingBody(m), { thinking: { effort: "high" } });

    const offToggle = model("custom_provider:ds", "m2", { thinkingMode: "switchable" });
    mem.set("mm.effort.custom_provider:ds/m2", "off");
    assert.deepEqual(selectionThinkingBody(offToggle), { thinking: { effort: "off" } });

    const plain = model("minimax", "m3", { variant: "thinking" });
    assert.deepEqual(selectionThinkingBody(plain), { variant: "thinking" });
  } finally {
    if (prev) (globalThis as { localStorage: unknown }).localStorage = prev;
    else delete (globalThis as { localStorage?: unknown }).localStorage;
  }
});
