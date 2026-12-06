import { test } from "node:test";
import assert from "node:assert/strict";
import {
  readSelectMode,
  shouldBlockForContextMenu,
  shouldReplayAsSelection,
  shouldHoldOutput,
  shouldScrollLocally,
  shouldTakeOverRightClick,
  writeSelectMode,
  type MouseLike,
  type SelectState,
} from "../src/components/terminalSelect.ts";

const down = (over: Partial<MouseLike> = {}): MouseLike => ({
  type: "mousedown", button: 0, buttons: 1, shiftKey: false, altKey: false, ...over,
});
const move = (over: Partial<MouseLike> = {}): MouseLike => ({
  type: "mousemove", button: 0, buttons: 1, shiftKey: false, altKey: false, ...over,
});
const state = (over: Partial<SelectState> = {}): SelectState => ({
  selectMode: true, tracking: true, replaying: false, ...over,
});

test("选择模式 + 程序开了鼠标上报：左键按下与拖动都改造成框选", () => {
  assert.equal(shouldReplayAsSelection(down(), state()), true);
  assert.equal(shouldReplayAsSelection(move(), state()), true);
});

test("程序没开鼠标上报时不插手：那时补 shiftKey 会变成「扩展选区」", () => {
  // xterm 的 SelectionService 这时是活的，而它只在 _enabled && shiftKey 时走
  // _handleIncrementalClick——改造反而让每次拖动都往旧选区上追加。
  assert.equal(shouldReplayAsSelection(down(), state({ tracking: false })), false);
  assert.equal(shouldScrollLocally(state({ tracking: false })), false);
});

test("鼠标模式（默认）完全不动鼠标事件", () => {
  assert.equal(shouldReplayAsSelection(down(), state({ selectMode: false })), false);
  // 备用缓冲区里滚轮也照旧给程序（那是 TUI 自己的翻页）。
  assert.equal(shouldScrollLocally(state({ selectMode: false }), true), false);
});

test("用户自己按着修饰键时让开：xterm 本来就认 Shift / Alt", () => {
  assert.equal(shouldReplayAsSelection(down({ shiftKey: true }), state()), false);
  assert.equal(shouldReplayAsSelection(down({ altKey: true }), state()), false);
});

test("只接管左键：右键与中键留给程序", () => {
  assert.equal(shouldReplayAsSelection(down({ button: 2, buttons: 2 }), state()), false);
  assert.equal(shouldReplayAsSelection(down({ button: 1, buttons: 4 }), state()), false);
});

test("掠过（没按键的 mousemove）不算框选", () => {
  assert.equal(shouldReplayAsSelection(move({ buttons: 0 }), state()), false);
});

test("mouseup 不重放：拖动由 SelectionService 挂在 document 上的监听收尾", () => {
  assert.equal(
    shouldReplayAsSelection(down({ type: "mouseup", buttons: 0 }), state()),
    false,
  );
});

test("重放中的事件不再拦第二次", () => {
  assert.equal(shouldReplayAsSelection(down(), state({ replaying: true })), false);
});

test("滚轮：备用缓冲区交给程序，终端自己的回滚区归本地", () => {
  // 程序没开上报：xterm 自己滚得最好（有灵敏度与惯性），别插手。
  assert.equal(shouldScrollLocally(state({ tracking: false }), false), false);
  assert.equal(shouldScrollLocally(state({ tracking: false }), true), false);
  // 备用缓冲区（TUI 全屏、自己控制缓冲区）：滚轮是它的翻页手段，必须给程序，
  // 拦下来等于把滚轮弄没——那里根本没有回滚区可滚。
  assert.equal(shouldScrollLocally(state({ selectMode: false }), true), false);
  // 普通缓冲区 + 开了上报：终端自己的输出区还在这儿，滚轮归本地，
  // 不该被程序吃掉（Windows Terminal 里滚轮滚的就是这一段）。
  assert.equal(shouldScrollLocally(state({ selectMode: false }), false), true);
  // 选择模式承诺过「事件不发给程序」，滚轮也不破例。
  assert.equal(shouldScrollLocally(state(), true), true);
  assert.equal(shouldScrollLocally(state(), false), true);
});

test("模式记忆：存不了也不能炸（隐私模式 / 禁用存储）", async () => {
  const store = new Map<string, string>();
  const original = globalThis.window;
  // 没有 window 时（服务端渲染 / 测试环境）读写都要安静退回默认值。
  // @ts-expect-error 故意拆掉 window
  delete globalThis.window;
  try {
    assert.equal(readSelectMode(), false);
    writeSelectMode(true); // 不抛就行
  } finally {
    globalThis.window = original;
  }
  // 有 window 时正常往返。
  globalThis.window = {
    localStorage: {
      getItem: (key: string) => store.get(key) ?? null,
      setItem: (key: string, value: string) => void store.set(key, value),
    },
  } as unknown as Window & typeof globalThis;
  try {
    assert.equal(readSelectMode(), false);
    writeSelectMode(true);
    assert.equal(readSelectMode(), true);
    writeSelectMode(false);
    assert.equal(readSelectMode(), false);
  } finally {
    globalThis.window = original;
  }
});

test("选择模式下右键只挡转发、不挡浏览器菜单", () => {
  const rightDown = down({ button: 2, buttons: 2 });
  // 选择模式：右键的 mousedown 不能转发给程序（它一重绘选区就没了）。
  assert.equal(shouldBlockForContextMenu(rightDown, state(), false), true);
  // 鼠标模式 + 手上没选区：右键照常给程序（有的 TUI 用右键）。
  assert.equal(shouldBlockForContextMenu(rightDown, state({ selectMode: false }), false), false);
  // 鼠标模式下还留着 Shift 框选出来的选区：照样拦，否则 TUI 一重绘内容就没了。
  assert.equal(shouldBlockForContextMenu(rightDown, state({ selectMode: false }), true), true);
  // 只拦右键的 mousedown：左键走框选重放，move/up 不拦。
  assert.equal(shouldBlockForContextMenu(down(), state(), false), false);
  assert.equal(
    shouldBlockForContextMenu(down({ type: "mouseup", button: 2, buttons: 0 }), state(), false),
    false,
  );
  assert.equal(shouldBlockForContextMenu(rightDown, state({ replaying: true }), true), false);
});

test("右键交给浏览器菜单：选择模式或有选区时接管，鼠标模式下还给程序", () => {
  // 选择模式：右键归浏览器菜单（复制 / 搜索 / 粘贴）。
  assert.equal(shouldTakeOverRightClick(state(), false), true);
  // 鼠标模式下还留着 Shift 框选出来的选区：也接管，否则菜单里没有可复制的选区。
  assert.equal(shouldTakeOverRightClick(state({ selectMode: false }), true), true);
  // 鼠标模式 + 没选区：右键是程序的东西，别抢。
  assert.equal(shouldTakeOverRightClick(state({ selectMode: false }), false), false);
  // 程序有没有接管鼠标不影响这一条：选择模式照样接管。
  assert.equal(shouldTakeOverRightClick(state({ tracking: false }), false), true);
  // 自己重放事件期间不接管，免得框选时每一下都去动选区。
  assert.equal(shouldTakeOverRightClick(state({ replaying: true }), true), false);
});

test("框选期间按住输出：只在程序接管鼠标时才按", () => {
  // 程序接管鼠标 + 正在拖：按住，否则 TUI 下一帧的滚动就把选区冲掉了。
  assert.equal(shouldHoldOutput(state(), false, true), true);
  // 已经框住内容：继续按住，等用户复制完。
  assert.equal(shouldHoldOutput(state(), true, false), true);
  // 既没拖也没选：不按住。
  assert.equal(shouldHoldOutput(state(), false, false), false);
  // 关键回归点：程序**没**接管鼠标时（普通命令行、不抢鼠标的 TUI）一律不按——
  // 那种场景 xterm 的选区行为跟本地终端一样，用户习惯了趁刷新间隙框选，
  // 把流式输出停住反而是打扰（code-server 里的体验）。
  assert.equal(shouldHoldOutput(state({ tracking: false }), true, false), false);
  assert.equal(shouldHoldOutput(state({ tracking: false }), false, true), false);
  // 鼠标模式：从来不为框选按住。
  assert.equal(shouldHoldOutput(state({ selectMode: false }), true, true), false);
});
