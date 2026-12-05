import { test } from "node:test";
import assert from "node:assert/strict";
import {
  readSelectMode,
  shouldBlockForContextMenu,
  shouldReplayAsSelection,
  shouldScrollLocally,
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
  assert.equal(shouldScrollLocally(state({ selectMode: false })), false);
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

test("滚轮：只有「选择模式 + 程序开了上报」才拦下来自己滚", () => {
  assert.equal(shouldScrollLocally(state()), true);
  assert.equal(shouldScrollLocally(state({ selectMode: false })), false);
  assert.equal(shouldScrollLocally(state({ tracking: false })), false);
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
  // 选择模式 + 程序接管鼠标：右键的 mousedown 不能转发给程序（它一重绘选区就没了），
  // 但 contextmenu 要走 xterm 自己的 rightClickHandler，浏览器「复制」才拿得到选区。
  assert.equal(shouldBlockForContextMenu(rightDown, state()), true);
  // 鼠标模式：右键照常给程序（有的 TUI 用右键）。
  assert.equal(shouldBlockForContextMenu(rightDown, state({ selectMode: false })), false);
  // 程序没接管鼠标时本来就没有转发，不用拦。
  assert.equal(shouldBlockForContextMenu(rightDown, state({ tracking: false })), false);
  // 只拦右键的 mousedown：左键走框选重放，move/up 不拦。
  assert.equal(shouldBlockForContextMenu(down(), state()), false);
  assert.equal(
    shouldBlockForContextMenu(down({ type: "mouseup", button: 2, buttons: 0 }), state()),
    false,
  );
  assert.equal(shouldBlockForContextMenu(rightDown, state({ replaying: true })), false);
});
