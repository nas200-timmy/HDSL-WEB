import test from "node:test";
import assert from "node:assert/strict";
import {
  anchoredScrollTop,
  clampScrollTop,
  distanceToBottom,
  maxScrollTop,
  shouldFollowContentUpdate,
  shouldShowJumpButton,
  shouldStickAfterUserScroll,
  USER_STICK_TOLERANCE_PX,
} from "../src/minimax/scrollFollow.ts";

test("距离底部与最大滚动位置的边界计算", () => {
  assert.equal(distanceToBottom({ scrollTop: 500, scrollHeight: 2000, clientHeight: 1000 }), 500);
  assert.equal(distanceToBottom({ scrollTop: 1200, scrollHeight: 2000, clientHeight: 1000 }), 0);
  assert.equal(maxScrollTop({ scrollHeight: 800, clientHeight: 1000 }), 0, "内容不满一屏时最大滚动为 0");
  assert.equal(clampScrollTop(-50, 900), 0);
  assert.equal(clampScrollTop(1500, 900), 900);
  assert.equal(clampScrollTop(Number.NaN, 900), 0);
});

test("用户主动滚动：滚开即解除吸附，回到接近底部才重新吸附", () => {
  assert.equal(shouldStickAfterUserScroll(0), true);
  assert.equal(shouldStickAfterUserScroll(USER_STICK_TOLERANCE_PX), true);
  assert.equal(shouldStickAfterUserScroll(USER_STICK_TOLERANCE_PX + 1), false, "距底 25px 也不能算跟随");
  assert.equal(shouldStickAfterUserScroll(400), false);
});

test("回到底部按钮与自动跟随开关逻辑", () => {
  assert.equal(shouldFollowContentUpdate(true, false), true);
  assert.equal(shouldFollowContentUpdate(false, false), false);
  assert.equal(shouldFollowContentUpdate(true, true), false, "首页草稿不强制吸底");

  assert.equal(shouldShowJumpButton(600, true), true, "被内容撑离底部时显示回到底部");
  assert.equal(shouldShowJumpButton(50, false), true, "手动解除吸附后即使只离开 50px 也显示回到底部");
  assert.equal(shouldShowJumpButton(10, false), false, "紧贴底部无需显示按钮");
  assert.equal(shouldShowJumpButton(5, true), false);
});

test("展开/收起后锚点保持：按按钮屏幕位移补偿 scrollTop 并夹在合法范围", () => {
  // 下方卡片展开把按钮推高 200px（after 比 before 小 200）：scrollTop 应减少 200 使按钮回到原位
  assert.equal(anchoredScrollTop(800, 300, 100, 2000), 600);
  // 收起上方内容导致按钮下移 150px：scrollTop 增加 150
  assert.equal(anchoredScrollTop(800, 300, 450, 2000), 950);
  // 按钮自身 body 在其下方展开时按钮不动（delta=0）：scrollTop 不变
  assert.equal(anchoredScrollTop(800, 300, 300, 2000), 800);
  // 不越界
  assert.equal(anchoredScrollTop(50, 400, 100, 2000), 0);
  assert.equal(anchoredScrollTop(1950, 100, 500, 2000), 2000);
});
