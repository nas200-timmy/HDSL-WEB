import { test } from "node:test";
import assert from "node:assert/strict";
import {
  cellFromPoint,
  linearRange,
  readSelectMode,
  shouldBlockForContextMenu,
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









test("滚轮：鼠标模式给程序，选择模式归本地；Shift+滚轮永远是本地（见组件）", () => {
  // 鼠标模式：程序开了上报就把滚轮给它——它可能自己实现了滚动。
  // 反例教训：Qwen Code 的 VP 模式走普通缓冲区却也开 ?1002h 自己处理滚轮
  // （qwen-code#6149），所以「普通缓冲区 = 终端自己的滚动条」这个推断不成立。
  assert.equal(shouldScrollLocally(state({ selectMode: false })), false);
  // 选择模式承诺过「事件不发给程序」，滚轮也归本地（滚终端自己的回滚区）。
  assert.equal(shouldScrollLocally(state()), true);
  // 程序没开上报：xterm 自己滚得最好（灵敏度与惯性），别插手。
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
  // 选择模式：右键的 mousedown 不能转发给程序（它一重绘选区就没了）。
  assert.equal(shouldBlockForContextMenu(rightDown, state(), false), true);
  // 鼠标模式 + 手上没选区：右键照常给程序（有的 TUI 用右键）。
  assert.equal(shouldBlockForContextMenu(rightDown, state({ selectMode: false }), false), false);
  // 鼠标模式下还留着 Shift 框选出来的选区：照样拦，否则 TUI 一重绘内容就没了。
  assert.equal(shouldBlockForContextMenu(rightDown, state({ selectMode: false }), true), true);
  assert.equal(shouldBlockForContextMenu(down(), state(), false), false);
  assert.equal(
    shouldBlockForContextMenu(down({ type: "mouseup", button: 2, buttons: 0 }), state(), false),
    false,
  );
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
});

test("框选期间按住输出：有选区就按住，拖动时看这次拖动是不是本地框选", () => {
  // 有选区就按住——不问模式、不问程序有没有接管鼠标。上一版要求「程序接管了鼠标」
  // 才按住，漏掉了最常见的情况：TUI 在普通提示符下没开上报，但它照样在重绘。
  assert.equal(shouldHoldOutput(state(), true, false), true);
  assert.equal(shouldHoldOutput(state({ tracking: false }), true, false), true);
  assert.equal(shouldHoldOutput(state({ selectMode: false }), true, false), true);
  // 选择模式下拖动：是本地框选，从按下就按住（等选区建起来再按就晚了）。
  assert.equal(shouldHoldOutput(state(), false, true), true);
  // 程序没接管鼠标时拖动：左键拖动本来就是本地选择，也按住。
  assert.equal(shouldHoldOutput(state({ tracking: false }), false, true), true);
  // 鼠标模式 + 程序接管了鼠标：左键拖动是发给程序的点击/拖拽，别按住。
  assert.equal(shouldHoldOutput(state({ selectMode: false }), false, true), false);
  // 既没选区也没按键：不按住。
  assert.equal(shouldHoldOutput(state(), false, false), false);
  assert.equal(shouldHoldOutput(state({ tracking: false }), false, false), false);
});

test("点→单元格：均分屏幕元素，越界夹住", () => {
  const rect = { left: 100, top: 50, width: 800, height: 400 };
  // 10 列 20 行：每格 80×20
  assert.deepEqual(cellFromPoint(100, 50, rect, 10, 20), { col: 0, row: 0 });
  assert.deepEqual(cellFromPoint(179, 69, rect, 10, 20), { col: 0, row: 0 });
  assert.deepEqual(cellFromPoint(180, 70, rect, 10, 20), { col: 1, row: 1 });
  // 拖出右下边界：夹在最后一格，不能算出负长度或越界行
  assert.deepEqual(cellFromPoint(5000, 5000, rect, 10, 20), { col: 9, row: 19 });
  assert.deepEqual(cellFromPoint(-50, -50, rect, 10, 20), { col: 0, row: 0 });
});

test("线性选区：往回拖要反过来，长度是闭区间", () => {
  // 从左往右、同一行
  assert.deepEqual(linearRange({ col: 2, row: 0 }, { col: 5, row: 0 }, 10),
    { col: 2, row: 0, length: 4 });
  // 跨行
  assert.deepEqual(linearRange({ col: 8, row: 0 }, { col: 1, row: 2 }, 10),
    { col: 8, row: 0, length: 14 });
  // 往回拖：终点在起点之前
  assert.deepEqual(linearRange({ col: 5, row: 1 }, { col: 2, row: 0 }, 10),
    { col: 2, row: 0, length: 14 });
  // 原地不动也要选中 1 格，不能是 0
  assert.deepEqual(linearRange({ col: 3, row: 3 }, { col: 3, row: 3 }, 10),
    { col: 3, row: 3, length: 1 });
});
