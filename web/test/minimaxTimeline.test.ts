import test from "node:test";
import assert from "node:assert/strict";
import {
  applyCompleteMessage,
  applyStreamChunk,
  interpretSseData,
  mergeServerMessages,
} from "../src/minimax/timeline.ts";
import {
  normalizeMessage,
  normalizeModel,
  normalizePermission,
  normalizeQuestionnaire,
  normalizeSession,
  isAccountLoggedIn,
} from "../src/minimax/normalize.ts";

test("上游 snake_case wire 字段正确归一化", () => {
  const model = normalizeModel({
    provider_id: "minimax",
    model_id: "MiniMax-M4",
    display_name: "M4",
    selected: true,
    context_limit: 400000,
    effort_options: ["low", "high"],
    modalities: { input: ["text", "image"] },
    thinking_config: { mode: "forced_on" },
  });
  assert.equal(model.providerId, "minimax");
  assert.equal(model.modelId, "MiniMax-M4");
  assert.equal(model.displayName, "M4");
  assert.equal(model.contextLimit, 400000);
  assert.deepEqual(model.effortOptions, ["low", "high"]);
  assert.equal(model.imageInput, true);
  assert.equal(model.thinkingMode, "forced_on");

  const session = normalizeSession({
    session_id: "mvs_1",
    title: "测试",
    workspace_dir: "/data/work",
    status: { status_type: 1 },
    conversation_capabilities: { fork: true, rewind: false },
  });
  assert.equal(session.sessionId, "mvs_1");
  assert.equal(session.workspaceDir, "/data/work");
  assert.equal(session.running, true);
  assert.equal(session.canRewind, false);

  const perm = normalizePermission({
    request_id: "p1",
    tool_name: "bash",
    tool_input: "{\"command\":\"ls\"}",
    allow_always_supported: false,
    session_id: "mvs_1",
  });
  assert.equal(perm.requestId, "p1");
  assert.equal(perm.allowAlways, false);
  assert.equal(perm.sessionId, "mvs_1");

  const q = normalizeQuestionnaire({
    schema_version: 2,
    id: "q1",
    requester: { session_id: "mvs_1", agent_name: "mavis" },
    steps: [
      {
        id: "s1",
        question: "选技术栈？",
        selection_mode: "multiple",
        allow_other: true,
        options: [{ id: "ts", label: "TypeScript" }],
      },
    ],
  });
  assert.equal(q.schemaVersion, 2);
  assert.equal(q.sessionId, "mvs_1");
  assert.equal(q.steps[0].selectionMode, 1);
  assert.equal(q.steps[0].allowOther, true);
  assert.equal(q.steps[0].options[0].label, "TypeScript");
});

test("流式增量按 msg_id 聚合且不重复拼接完整帧", () => {
  let list: ReturnType<typeof applyStreamChunk> = [];
  list = applyStreamChunk(list, { msg_id: "a1", msg_content: "你好", thinking_content: "想", timestamp: 10 });
  list = applyStreamChunk(list, { msg_id: "a1", msg_content: "世界", thinking_content: "一", chunk_index: 1 });
  assert.equal(list.length, 1);
  assert.equal(list[0].text, "你好世界");
  assert.equal(list[0].thinking, "想一");

  // 工具参数增量拼接与结果覆盖
  list = applyStreamChunk(list, {
    msg_id: "a1",
    tool_calls: [{ tool_call_id: "t1", tool_name: "bash", tool_call_status: 4, tool_call_args_delta: "{\"co" }],
  });
  list = applyStreamChunk(list, {
    msg_id: "a1",
    tool_calls: [{ tool_call_id: "t1", tool_name: "bash", tool_call_status: 1, tool_call_args_delta: "mmand\":\"ls\"}" }],
  });
  list = applyStreamChunk(list, {
    msg_id: "a1",
    tool_calls: [{ tool_call_id: "t1", tool_name: "bash", tool_call_status: 2, tool_call_result_data: "ok" }],
  });
  assert.equal(list[0].toolCalls.length, 1);
  assert.equal(list[0].toolCalls[0].args, "{\"command\":\"ls\"}");
  assert.equal(list[0].toolCalls[0].status, 2);
  assert.equal(list[0].toolCalls[0].result, "ok");

  // 完整消息落库帧覆盖正文但不丢思考
  list = applyCompleteMessage(list, {
    msg_id: "a1",
    role: "assistant",
    msg_content: "你好世界",
    thinking_content: "想一",
    finish_reason: "stop",
  });
  assert.equal(list.length, 1);
  assert.equal(list[0].text, "你好世界");
  assert.equal(list[0].finishReason, "stop");
});

test("服务端旧快照不会冲掉尚未落库的流式文本，结束后以服务端为准", () => {
  const server = [normalizeMessage({ msg_id: "a1", role: "assistant", msg_content: "你好" })];
  const live = [
    normalizeMessage({ msg_id: "u1", role: "user", msg_content: "问" }),
    normalizeMessage({ msg_id: "a1", role: "assistant", msg_content: "你好，世界正在生长" }),
    normalizeMessage({ msg_id: "a2", role: "assistant", msg_content: "第二段草稿" }),
  ];
  const merged = mergeServerMessages(server, live, true);
  // a1 采用更长的流式草稿，不产生重复气泡；a2 排在最后一条已知消息之后，作为未落库草稿保留。
  // u1 排在第一条已知消息之前：它已经滑出服务端窗口，不能再被搬到末尾。
  assert.equal(merged.length, 2);
  assert.equal(merged[0].id, "a1");
  assert.equal(merged[0].text, "你好，世界正在生长");
  assert.equal(merged[1].id, "a2");
  const finalItems = mergeServerMessages(server, live, false);
  assert.equal(finalItems.length, 1);
});

test("滑出窗口的旧缓存不会倒挂到新消息下面", () => {
  // 服务端只返回最新一页：窗口往前滑之后，旧缓存必须丢弃，而不是被当成草稿追加到末尾。
  const server = [
    normalizeMessage({ msg_id: "n1", role: "assistant", msg_content: "新一" }),
    normalizeMessage({ msg_id: "n2", role: "assistant", msg_content: "新二" }),
  ];
  const live = [
    normalizeMessage({ msg_id: "old1", role: "user", msg_content: "很久以前的问题" }),
    normalizeMessage({ msg_id: "old2", role: "assistant", msg_content: "很久以前的回答" }),
    normalizeMessage({ msg_id: "n1", role: "assistant", msg_content: "新一" }),
    normalizeMessage({ msg_id: "n2", role: "assistant", msg_content: "新二" }),
  ];
  const merged = mergeServerMessages(server, live, true);
  assert.deepEqual(merged.map((m) => m.id), ["n1", "n2"]);
});

test("主动加载过的更早历史在刷新快照后仍然保留", () => {
  const server = [normalizeMessage({ msg_id: "n1", role: "assistant", msg_content: "新一" })];
  const live = [
    normalizeMessage({ msg_id: "h1", role: "user", msg_content: "更早的问题" }),
    normalizeMessage({ msg_id: "n1", role: "assistant", msg_content: "新一" }),
  ];
  const merged = mergeServerMessages(server, live, false, { keepHead: true });
  assert.deepEqual(merged.map((m) => m.id), ["h1", "n1"]);
});

test("乐观插入的用户消息：服务端未落库时保留，落库后由服务端那条取代", () => {
  const pending = {
    ...normalizeMessage({ msg_id: "local-1", role: "user", msg_content: "插话一句" }),
    pending: true,
    pendingAt: Date.now(),
  };
  const serverBefore = [normalizeMessage({ msg_id: "a1", role: "assistant", msg_content: "回答" })];
  const live = [...serverBefore, pending];
  assert.deepEqual(mergeServerMessages(serverBefore, live, true).map((m) => m.id), ["a1", "local-1"]);

  const serverAfter = [
    normalizeMessage({ msg_id: "a1", role: "assistant", msg_content: "回答" }),
    normalizeMessage({ msg_id: "u9", role: "user", msg_content: "插话一句", timestamp: Date.now() }),
  ];
  assert.deepEqual(mergeServerMessages(serverAfter, live, true).map((m) => m.id), ["a1", "u9"]);
});

test("官方上下文窗口档位字段归一化", () => {
  const m = normalizeModel({
    provider_id: "minimax",
    model_id: "MiniMax-M4",
    display_name: "M4",
    context_limit: 1000000,
    max_output_tokens: 128000,
    context_window_options: [400000, 1000000],
    context_window_option_hints: { "1000000": "higher_usage" },
    context_window_option_badges: {
      "400000": {
        label: { en: "Recommended", "zh-Hans": "推荐" },
        style: 1,
        tooltip: { en: "Uses less quota in daily tasks", "zh-Hans": "日常使用更省额度" },
      },
      "1000000": { label: { en: "Higher usage", "zh-Hans": "用量较高" }, style: 2 },
    },
    default_context_limit: 1000000,
  });
  assert.equal(m.contextLimit, 1000000);
  assert.equal(m.maxOutputTokens, 128000);
  assert.deepEqual(m.contextWindowOptions, [400000, 1000000]);
  assert.equal(m.contextWindowOptionHints["1000000"], "higher_usage");
  // 官方 i18n 键是 zh-Hans / en：必须取中文，不能因为只认 zh-CN 而落到英文。
  assert.equal(m.contextWindowOptionBadges["400000"], "推荐");
  assert.equal(m.contextWindowOptionBadges["1000000"], "用量较高");
  assert.equal(m.contextWindowOptionTooltips["400000"], "日常使用更省额度");
  assert.equal(m.contextWindowOptionTooltips["1000000"], undefined);
  assert.equal(m.defaultContextLimit, 1000000);
});

test("SSE 帧解析识别流式块、完整消息、[DONE] 与终态", () => {
  const chunkFrame = JSON.stringify({
    data_json: JSON.stringify({ type: 6, agent_message_chunk: { msg_id: "a1", msg_content: "x" } }),
  });
  const a1 = interpretSseData(chunkFrame);
  assert.equal(a1.kind, "chunk");

  const done = interpretSseData(JSON.stringify({ data_json: "[DONE]" }));
  assert.equal(done.kind, "done");
  assert.equal(interpretSseData("[DONE]").kind, "done");

  const fin = interpretSseData(JSON.stringify({ data_json: JSON.stringify({ type: "session_status", session_status: { type: "finished" } }) }));
  assert.deepEqual(fin, { kind: "status", running: false });

  const heartbeat = interpretSseData(JSON.stringify({ data_json: JSON.stringify({ type: 10 }) }));
  assert.equal(heartbeat.kind, "noop");
});

test("MiniMax OAuth 账号状态严格按官方 state 判定（reauthentication_required 不算已登录）", () => {
  assert.equal(isAccountLoggedIn({ state: "authenticated", generation: 1 }), true);
  assert.equal(isAccountLoggedIn({ state: "login_required", generation: 0 }), false);
  assert.equal(isAccountLoggedIn({ state: "authorizing", generation: 1 }), false);
  assert.equal(isAccountLoggedIn({ state: "reauthentication_required", generation: 1 }), false);
  assert.equal(isAccountLoggedIn({ state: "temporarily_unavailable", generation: 1 }), false);
  assert.equal(isAccountLoggedIn(null), false);
});
