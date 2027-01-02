/// MiniMax 时间线滚动跟随与点击展开锚点保持的纯函数策略。

/// 用户主动滚动时，只有距底部 ≤24px 才重新进入“跟随底部”模式。
export const USER_STICK_TOLERANCE_PX = 24;
/// 非跟随状态下距底部超过该距离时显示「回到底部」按钮。
export const JUMP_BUTTON_DISTANCE_PX = 160;
/// wheel/触摸/键盘事件后多久内的 scroll 事件仍视为用户主动滚动（其余视为程序滚动或高度变化）。
export const USER_SCROLL_INTENT_WINDOW_MS = 220;

export interface ScrollMetrics {
  scrollTop: number;
  scrollHeight: number;
  clientHeight: number;
}

export function distanceToBottom(el: ScrollMetrics): number {
  return Math.max(0, el.scrollHeight - el.scrollTop - el.clientHeight);
}

export function maxScrollTop(el: Pick<ScrollMetrics, "scrollHeight" | "clientHeight">): number {
  return Math.max(0, el.scrollHeight - el.clientHeight);
}

export function clampScrollTop(top: number, maxTop: number): number {
  if (!Number.isFinite(top)) return 0;
  return Math.min(Math.max(0, maxTop), Math.max(0, top));
}

/// 用户主动滚动导致的 onScroll：距底 ≤24px 重新吸附，滚开一点就解除吸附。
export function shouldStickAfterUserScroll(distance: number): boolean {
  return distance <= USER_STICK_TOLERANCE_PX;
}

export function shouldShowJumpButton(distance: number, stick: boolean): boolean {
  return distance > JUMP_BUTTON_DISTANCE_PX || (!stick && distance > USER_STICK_TOLERANCE_PX);
}

export function shouldFollowContentUpdate(stick: boolean, isHome: boolean): boolean {
  return stick && !isHome;
}

/// 点击展开/收起后保持触发按钮在视口中的屏幕位置不动（bottom 增加时按钮不动、下方内容上移或下移）。
export function anchoredScrollTop(
  currentScrollTop: number,
  beforeButtonViewportTop: number,
  afterButtonViewportTop: number,
  maxTop: number,
): number {
  const delta = afterButtonViewportTop - beforeButtonViewportTop;
  return clampScrollTop(currentScrollTop + delta, maxTop);
}
