import { test } from "node:test";
import assert from "node:assert/strict";
import {
  shouldReplayAsSelection,
  shouldScrollLocally,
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
