import test from "node:test";
import assert from "node:assert/strict";
import {
  activePanelSelection,
  buildPanelPickerGroups,
  linkedProviderIdMap,
} from "../src/minimax/panelModelGroups.ts";
import type { ChatAccountProfile, ChatModelCapabilities } from "../src/types.ts";
import type { ModelProviderRef, PanelAccountOption } from "../src/minimax/types.ts";

const caps: ChatModelCapabilities = {
  vision: true, files: false, reasoning: true, tools: true,
  maxContext: 128000, maxOutput: 8192, source: "probe",
};

const usable: PanelAccountOption[] = [
  { key: "ds", label: "deepseek", vendor: "deepseek", protocol: "openai-completions", baseUrl: "https://api.deepseek.com", maskedKey: "sk-2•••", models: ["ds-chat", "ds-reasoner"], defaultModel: "ds-chat" },
  { key: "ali", label: "百炼", vendor: "aliyun", protocol: "openai-completions", baseUrl: "https://dashscope.aliyuncs.com", maskedKey: "sk-4•••", models: ["qwen-max"], defaultModel: "qwen-max" },
];

test("ModelGroup 只包含 MiniMax 可用账户，优先合并 chat 接口的能力数据并过滤到账户模型集合", () => {
  const profiles: ChatAccountProfile[] = [
    {
      name: "ds", vendor: "deepseek", label: "deepseek", endpoint: "https://api.deepseek.com", protocol: "openai",
      modelList: [
        { id: "ds-chat", capabilities: caps },
        { id: "ds-removed", capabilities: caps },
      ],
    },
  ];
  const groups = buildPanelPickerGroups(usable, profiles);
  assert.equal(groups.length, 2);
  assert.equal(groups[0].name, "ds");
  assert.equal(groups[0].label, "deepseek");
  assert.deepEqual(groups[0].models.map((m) => m.id), ["ds-chat", "ds-reasoner"]);
  assert.equal(groups[0].models[0].capabilities.vision, true);
  assert.equal(groups[0].models[1].capabilities.source, "unknown");
  assert.equal(groups[1].name, "ali");
  assert.deepEqual(groups[1].models.map((m) => m.id), ["qwen-max"]);

  assert.equal(buildPanelPickerGroups([], profiles).length, 0);
  assert.equal(buildPanelPickerGroups([{ ...usable[0], models: [] }], profiles).length, 0);
});

test("已接入映射与当前面板选中项反查", () => {
  const providers: ModelProviderRef[] = [
    { providerId: "custom_provider:ds", name: "deepseek", source: "custom_provider", kind: "openai", baseUrl: "https://api.deepseek.com", enabled: true },
  ];
  const links = { ds: "custom_provider:ds" };
  const map = linkedProviderIdMap(usable, providers, links);
  assert.equal(map.ds, "custom_provider:ds");

  const groups = buildPanelPickerGroups(usable, []);
  assert.deepEqual(activePanelSelection(groups, "custom_provider:ds", "ds-chat", map), { groupName: "ds", modelId: "ds-chat" });
  // 非面板来源或不在该账户模型列表里时不误标
  assert.equal(activePanelSelection(groups, "minimax", "ds-chat", map), null);
  assert.equal(activePanelSelection(groups, "custom_provider:ds", "not-in-list", map), null);
});
