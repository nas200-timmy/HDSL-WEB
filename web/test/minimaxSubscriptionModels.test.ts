import test from "node:test";
import assert from "node:assert/strict";
import {
  buildSubscriptionGroup,
  SUBSCRIPTION_LABEL,
  SUBSCRIPTION_SOURCE,
} from "../src/minimax/subscriptionModels.ts";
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

const official = (modelId: string, extra: Partial<ModelInfo> = {}) =>
  model("minimax", modelId, { providerSource: "provider", providerKind: "minimax-managed", providerName: "MiniMax", ...extra });

test("只收订阅账号模型：面板账号、自建、官方 API Key 与停用模型都不进来", () => {
  const { group, byId } = buildSubscriptionGroup([
    official("M4", { contextLimit: 1000000, imageInput: true }),
    official("M3.1-Flash"),
    model("minimax", "M4-api", { providerSource: "minimax_api" }),
    model("custom_provider:ds", "ds-chat", { providerSource: "custom_provider" }),
    model("custom_provider:kimi", "kimi-k3", { providerSource: "provider" }),
    official("M4-off", { enabled: false }),
  ], null);

  assert.equal(group.name, SUBSCRIPTION_SOURCE);
  assert.equal(group.label, SUBSCRIPTION_LABEL);
  assert.deepEqual(group.models.map((m) => m.id), ["M4", "M3.1-Flash"]);
  assert.deepEqual([...byId.keys()], ["M4", "M3.1-Flash"]);
  // 能力只声明运行时真正给出的：图片输入与窗口大小，不编造工具/文件。
  assert.equal(group.models[0].capabilities.vision, true);
  assert.equal(group.models[0].capabilities.maxContext, 1000000);
  assert.equal(group.models[0].capabilities.tools, false);
  assert.equal(group.models[0].capabilities.files, false);
  assert.equal(group.models[1].capabilities.reasoning, false);
  assert.equal(group.models[1].capabilities.source, "unknown");
});

test("同一模型 id 的多条 variant 只留一条：当前正在用的优先，其次无 variant", () => {
  const current = official("M4", { variant: "thinking" });
  const { group, byId } = buildSubscriptionGroup([
    official("M4"),
    official("M4", { variant: "thinking" }),
    official("M4", { variant: "other" }),
  ], current);
  assert.equal(group.models.length, 1);
  assert.equal(byId.get("M4")?.variant, "thinking");

  const noCurrent = buildSubscriptionGroup([official("M4", { variant: "thinking" }), official("M4")], null);
  assert.equal(noCurrent.byId.get("M4")?.variant, "");
});

test("思考能力按运行时的声明判断：给了档位或思考开关就算会思考", () => {
  const { group } = buildSubscriptionGroup([
    official("a", { effortOptions: ["low", "high"] }),
    official("b", { thinkingMode: "forced_on" }),
    official("c", { thinkingMode: "switchable" }),
    official("d", { thinkingMode: "unknown-mode" }),
  ], null);
  assert.deepEqual(group.models.map((m) => m.capabilities.reasoning), [true, true, true, false]);
});
