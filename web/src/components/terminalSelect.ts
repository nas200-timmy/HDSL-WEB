// 终端里「框选」与「鼠标上报」的仲裁逻辑。
//
// TUI 一开鼠标上报（DECSET 1000/1002/1003 + 1006），xterm 就整个禁用 SelectionService，
// 把拖动当成程序的点选/滚动转发出去——于是框选不了，也复制不了（裸 Ctrl+C 是 SIGINT，
// 不能拿来复制）。选择模式的做法是给鼠标事件补上 shiftKey 再重放：xterm 的
// `shouldForceSelection` 非 Mac 认 Shift、Mac 认 Alt（后者还要 macOptionClickForcesSelection）。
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
}

/** 屏幕坐标落在哪个单元格。xterm 没有公开的「点→格」API，用屏幕元素尺寸均分。 */
export interface CellRect {
  left: number;
  top: number;
  width: number;
  height: number;
}

export function cellFromPoint(
  clientX: number,
  clientY: number,
  rect: CellRect,
  cols: number,
  rows: number,
): { col: number; row: number } {
  const cellW = rect.width / cols || 1;
  const cellH = rect.height / rows || 1;
  const col = Math.floor((clientX - rect.left) / cellW);
  const row = Math.floor((clientY - rect.top) / cellH);
  return {
    col: Math.max(0, Math.min(cols - 1, col)),
    row: Math.max(0, Math.min(rows - 1, row)),
  };
}

/**
 * 两个单元格之间的线性选区（闭区间），给 `term.select(col, row, length)` 用。
 * 往回拖（终点在起点之前）要反过来，否则长度为负、选区画不出来。
 */
export function linearRange(
  from: { col: number; row: number },
  to: { col: number; row: number },
  cols: number,
): { col: number; row: number; length: number } {
  const a = from.row * cols + from.col;
  const b = to.row * cols + to.col;
  const start = Math.min(a, b);
  const end = Math.max(a, b);
  return { col: start % cols, row: Math.floor(start / cols), length: end - start + 1 };
}

/**
 * 右键要不要交给浏览器的菜单（而不是程序）。
 *
 * 浏览器菜单里的「复制 / 搜索 / 粘贴」才是用户要的：搜索用的是**文档选区**，而 xterm
 * 画在 canvas 上，它的选区浏览器看不见——菜单里因此没有「搜索」，「复制」也拿不到内容
 * （xterm 的 `rightClickHandler` 只把文本塞进隐藏 textarea，那是输入框语义，够不着搜索）。
 * 所以在 contextmenu 时要把选区镜像成一个真实 DOM 选区，浏览器菜单才有东西可用。
 *
 * 条件是「选择模式」或「手上确实有选区」：鼠标模式下没选区的右键是程序的东西
 * （有的 TUI 拿它开自己的菜单），不该被我们抢走。
 */
export function shouldTakeOverRightClick(state: SelectState, hasSelection: boolean): boolean {
  return state.selectMode || hasSelection;
}

/**
 * 右键的 mousedown 要不要拦下来（不转发给程序）。
 *
 * 程序收到右键会重绘，选区在菜单弹出来之前就没了（实测现象：「想右键复制，结果他
 * 刷新了」）。所以凡是要交给浏览器菜单的情况（见 `shouldTakeOverRightClick`），
 * mousedown 都不能漏给程序。两处条件必须同源，否则会出现「菜单弹了但选区已经被
 * 清掉」这种只有一半生效的状态。
 *
 * 只拦 mousedown：mouseup 与 contextmenu 照常派发——contextmenu 正是浏览器建菜单
 * 的那一刻，我们要在里面镜像选区，不能拦。
 */
export function shouldBlockForContextMenu(
  event: MouseLike,
  state: SelectState,
  hasSelection: boolean,
): boolean {
  return shouldTakeOverRightClick(state, hasSelection)
      && event.type === "mousedown" && event.button === 2;
}

/**
 * 滚轮要不要拦下来自己滚回滚区（而不是发给程序）。
 *
 * 判据只能是**模式**，不能是缓冲区类型——实测反例：Qwen Code 的 VP 模式
 * （`ui.useTerminalBuffer=true`）走的是**普通缓冲区**，同时开 SGR 上报 `?1002h`，
 * 用 `ScrollableList` 自己处理滚轮、自己画滚动条（qwen-code#6149）。它的非 VP 模式
 * 才是备用缓冲区。所以「普通缓冲区 = 终端自己的滚动条」这个推断不成立，
 * 按缓冲区类型拦会把这类程序的滚轮直接弄没。
 *
 * 于是按约定来：程序开了上报就把滚轮给它（xterm / Windows Terminal / iTerm 都这样），
 * 它没开上报时 xterm 自己滚回滚区（有灵敏度与惯性，拦下来是净损失）。
 * 想滚终端自己的回滚区有两条路：切「选择」模式，或者 **Shift+滚轮**（任何模式下都本地）。
 */
export function shouldScrollLocally(state: SelectState): boolean {
  return state.selectMode && state.tracking;
}

/**
 * 框选期间要不要把 PTY 输出按住（先不写屏）。
 *
 * 为什么需要：xterm 的 SelectionService 挂在 `buffer.lines.onTrim` 上，而备用缓冲区
 * （TUI 全屏用的那个）maxLength 就等于行数——`CircularList.push` 在缓冲区满时必然
 * fire 一次 onTrim，TUI 每滚一帧触发一次，选区坐标被上移、越界即清空。所以选区
 * 活不过 TUI 的下一帧。
 *
 * 判据（踩过两次坑才定下来）：
 *
 * - **有选区就按住**，不问模式、不问程序有没有接管鼠标。上一版要求「程序接管了鼠标」
 *   才按住，结果漏掉了最常见的情况：TUI 在普通提示符下**没有**开鼠标上报，但它照样
 *   在重绘，选区照样被滚掉。用户要的是「框住了就别动」，这跟谁接管鼠标无关。
 * - **正在拖**也按住，但只在这拖动确实是本地框选时：选择模式下是，程序没接管鼠标时
 *   也是（那时左键拖动本来就是本地选择）；程序接管了鼠标且不在选择模式时，左键拖动
 *   是发给程序的点击/拖拽，按住只会让画面白卡一下。
 *
 * 代价：选区存在期间画面是停的（标题栏有「画面已暂停（框选中）」）。点一下空处、
 * 打字（xterm 会因为 onUserInput 清掉选区）、或切模式都会立刻补上输出。
 */
export function shouldHoldOutput(
  state: SelectState,
  hasSelection: boolean,
  leftDown: boolean,
): boolean {
  if (hasSelection) return true;
  if (!leftDown) return false;
  return state.selectMode || !state.tracking;
}

/// 模式记在 localStorage：被 TUI 的审批菜单咬过一次的人，不该每开一个终端窗口再咬一次。
const STORAGE_KEY = "hdsl.terminal.selectMode";

/** 上次选的模式；读不到（隐私模式/禁用存储）就退回默认的鼠标模式。 */
export function readSelectMode(): boolean {
  try {
    return window.localStorage.getItem(STORAGE_KEY) === "1";
  } catch {
    return false;
  }
}

/** 记住这次的选择；存不了只影响下次，不影响当前窗口。 */
export function writeSelectMode(value: boolean): void {
  try {
    window.localStorage.setItem(STORAGE_KEY, value ? "1" : "0");
  } catch {
    // 存不了就算了
  }
}
