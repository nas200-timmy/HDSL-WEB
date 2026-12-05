// 终端里「框选」与「鼠标上报」的仲裁逻辑。
//
// TUI 一开鼠标上报（DECSET 1000/1002/1003 + 1006），xterm 就整个禁用 SelectionService，
// 把拖动当成程序的点选/滚动转发出去——于是框选不了，也复制不了（裸 Ctrl+C 是 SIGINT，
// 不能拿来复制）。选择模式的做法是给鼠标事件补上 shiftKey 再重放：xterm 的
// `shouldForceSelection` 非 Mac 认 Shift、Mac 认 Alt（后者还要 macOptionClickForcesSelection）。
//
// 但**只在程序真的开了鼠标上报时**才该这么做：没开的话 SelectionService 本来就是活的，
// 那时补 shiftKey 会走「扩展选区」分支（xterm 里是 `_enabled && e.shiftKey` 才
// _handleIncrementalClick），每次拖动都变成往旧选区上追加。
//
// 抽成纯函数是为了能测：这几个条件组合起来很容易写错，而 DOM 那一层测不了。

export interface MouseLike {
  /** mousedown / mousemove / mouseup */
  type: string;
  /** 哪个键：0 左、1 中、2 右 */
  button: number;
  /** 当前按着的键位掩码；mousemove 靠它区分「拖动」与「掠过」 */
  buttons: number;
  shiftKey: boolean;
  altKey: boolean;
}

export interface SelectState {
  /** 用户把终端切到了「选择」模式 */
  selectMode: boolean;
  /** 程序开了鼠标上报（term.modes.mouseTrackingMode !== "none"） */
  tracking: boolean;
  /** 正在重放我们改造过的事件，别再拦一次 */
  replaying: boolean;
}

/** 这个鼠标事件要不要补上 shiftKey 重放，让 xterm 走本地框选。 */
export function shouldReplayAsSelection(event: MouseLike, state: SelectState): boolean {
  if (!state.selectMode || !state.tracking || state.replaying) return false;
  // 用户自己按着修饰键时 xterm 认得，别插手。
  if (event.shiftKey || event.altKey) return false;
  // 只接管左键：右键/中键留给程序（或浏览器的上下文菜单）。
  if (event.button !== 0) return false;
  // mouseup 不用重放：拖动是 SelectionService 在 document 上挂的监听收尾的，
  // 原始事件冒泡到 document 就到了。
  if (event.type === "mousedown") return true;
  // mousemove 只在真的拖着（有键按下）时才算框选，掠过不管。
  return event.type === "mousemove" && event.buttons !== 0;
}

/** 滚轮要不要拦下来自己滚回滚区（而不是发给程序）。 */
export function shouldScrollLocally(state: SelectState): boolean {
  // 程序没开上报时 xterm 自己就滚回滚区，拦下来反而会盖掉它的滚动灵敏度。
  return state.selectMode && state.tracking;
}
