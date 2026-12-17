import { useCallback, useEffect, useRef, useState } from "react";
import type { Terminal as XTerm } from "@xterm/xterm";
import type { FitAddon as XFitAddon } from "@xterm/addon-fit";
import { api, ApiError } from "../api";
import { withBase } from "../base";
import type { TerminalOpen } from "../api";
import type { BrandId, TerminalKernel } from "../types";
import { I18N } from "../i18n";
import {
  cellFromPoint,
  linearRange,
  readSelectMode,
  shouldBlockForContextMenu,
  shouldHoldOutput,
  shouldScrollLocally,
  writeSelectMode,
} from "./terminalSelect";
import { Dialog } from "./Dialog";
import "@xterm/xterm/css/xterm.css";

/** 终端窗口的目标：一个品牌实例、一个 dsh 实例，或一个 ZCode 实例（实验性品类）。 */
export interface TerminalTargetInfo {
  kind: "brand" | "dsh" | "zcode" | "mc" | "rescue";
  brand?: BrandId;
  id: string;
  name: string;
}

/// 打开终端的前置步骤都画成对话框，只有真正拿到票据之后才换成终端窗口：
/// `opening`（申请中）、`password`（开发者密码）、`setup`（首次设置）、
/// `kernel`（Claude Web 选内核）；`connecting` 起才是终端。
type Phase =
  | "opening"
  | "password"
  | "setup"
  | "kernel"
  | "connecting"
  | "running"
  | "ended"
  | "detached"
  | "desktop"
  | "error";

/** 前置步骤：画对话框而不是终端窗口。 */
function isDialogPhase(phase: Phase): boolean {
  return phase === "opening" || phase === "password" || phase === "setup" || phase === "kernel";
}

/// 手机形态的功能键条（CSS 按屏幕宽度/指针类型决定可见性，桌面不占高度）。
/// 手机软键盘发不出控制键与方向键，按一下这里就直接发对应的 PTY 字节——协议里
/// WS 二进制帧就是原始字节（docs/terminal-protocol.md §3），所以不需要动服务端。
const MOBILE_KEYS: { label: string; seq: string; aria: string }[] = [
  { label: "Esc", seq: "\x1b", aria: "Escape" },
  { label: "Tab", seq: "\t", aria: "Tab" },
  { label: "Ctrl+C", seq: "\x03", aria: "Ctrl+C（中断当前程序）" },
  { label: "Ctrl+D", seq: "\x04", aria: "Ctrl+D（EOF / 退出会话）" },
  { label: "Ctrl+Z", seq: "\x1a", aria: "Ctrl+Z（挂起当前程序）" },
  // Kimi Code 的高频键（其他品牌上是同名按键，落到 PTY 后由各自的 TUI 解释）
  { label: "Ctrl+O", seq: "\x0f", aria: "Ctrl+O（展开/折叠工具输出）" },
  { label: "Ctrl+B", seq: "\x02", aria: "Ctrl+B（命令转后台 / 会话列表）" },
  { label: "Shift+Tab", seq: "\x1b[Z", aria: "Shift+Tab（Plan 模式）" },
  { label: "Ctrl+J", seq: "\x0a", aria: "Ctrl+J（输入框换行）" },
  { label: "Ctrl+N", seq: "\x0e", aria: "Ctrl+N（Updates 面板）" },
  { label: "Ctrl+Q", seq: "\x11", aria: "Ctrl+Q（排队当前输入）" },
  { label: "Ctrl+S", seq: "\x13", aria: "Ctrl+S（Steer：注入到当前轮）" },
  { label: "Ctrl+E", seq: "\x05", aria: "Ctrl+E（审批面板展开 diff）" },
  { label: "Ctrl+G", seq: "\x07", aria: "Ctrl+G（外部编辑器；需要面板宿主配置 $EDITOR）" },
  { label: "PgUp", seq: "\x1b[5~", aria: "PageUp" },
  { label: "PgDn", seq: "\x1b[6~", aria: "PageDown" },
  { label: "↑", seq: "\x1b[A", aria: "上箭头" },
  { label: "↓", seq: "\x1b[B", aria: "下箭头" },
  { label: "←", seq: "\x1b[D", aria: "左箭头" },
  { label: "→", seq: "\x1b[C", aria: "右箭头" },
];

/** 原地终端（docs/web-shell.md）：xterm 覆盖层 + 服务端 PTY。
 *
 * 关窗只 detach，agent 继续跑；底栏「停止」才杀进程。刷新后重新打开会接回
 * 同一个会话并回放最近的输出（后端对运行中的会话直接发票据）。
 * 打开需要开发者密码提权：403 时先在这里输入一次。 */
export function TerminalWindow({ target, onClose }: { target: TerminalTargetInfo | null; onClose: () => void }) {
  const hostRef = useRef<HTMLDivElement>(null);
  /** 终端窗口容器：手机形态下把高度钉在 visualViewport 上（软键盘起落时跟随）。 */
  const winRef = useRef<HTMLDivElement>(null);
  const termRef = useRef<XTerm | null>(null);
  /** IME guards installed on the current terminal; teardown runs this before dispose. */
  const cleanupImeRef = useRef<(() => void) | null>(null);
  const fitRef = useRef<XFitAddon | null>(null);
  const wsRef = useRef<WebSocket | null>(null);
  const disposedRef = useRef(false);
  const phaseRef = useRef<Phase>("opening");
  const closeTimerRef = useRef<number | null>(null);
  const observerRef = useRef<ResizeObserver | null>(null);
  /** visualViewport 的 resize 监听句柄，teardown 时摘下。 */
  const viewportHandlerRef = useRef<(() => void) | null>(null);
  /** 父组件每次渲染都会传入新的 onClose；用 ref 兜住，挂载 effect 才不会跟着重连。 */
  const onCloseRef = useRef(onClose);
  /** 每次 openSession 自增；慢 POST 回来时若已过期，丢弃结果。 */
  const generationRef = useRef(0);
  /** 这轮选过的内核；断线重连时沿用它，不再问一遍。 */
  const kernelRef = useRef<string>("");

  useEffect(() => {
    onCloseRef.current = onClose;
  });

  const [phase, setPhaseState] = useState<Phase>("opening");
  const [message, setMessage] = useState("");
  const [exitCode, setExitCode] = useState<number | null>(null);
  const [password, setPassword] = useState("");
  const [setupAdmin, setSetupAdmin] = useState("");
  const [setupPassword, setSetupPassword] = useState("");
  const [setupConfirm, setSetupConfirm] = useState("");
  const [busy, setBusy] = useState(false);
  /** 已从服务端收到的终端字节数（KB），用于区分“没收到”和“收到但没渲染”。 */
  const [rxKb, setRxKb] = useState(0);
  const rxRef = useRef(0);
  /** 提权到期时间（epoch ms），null = 面板没报（未提权或读不到）。头部倒计时用。 */
  const [elevationExpiry, setElevationExpiry] = useState<number | null>(null);
  /** 每秒走一格的时钟，只驱动倒计时渲染。 */
  const [nowMs, setNowMs] = useState(() => Date.now());
  /**
   * 选择模式：TUI 开了鼠标上报（1000/1002/1003+1006）后，拖动会被它当成点击/滚动
   * 吃掉，框选不了也就复制不了。开这个模式就把鼠标事件改造成「按住 Shift」再交给
   * xterm——xterm 自己认这个修饰键，会走本地选择而不上报给程序。
   */
  const [selectMode, setSelectMode] = useState(readSelectMode);
  // 初值必须和 state 同源：事件回调读的是 ref，硬编码 false 会在「上次选了选择模式」
  // 时让挂载后的第一帧判断错。
  const selectModeRef = useRef(readSelectMode());
  /** 复制成功的提示（「已复制 42 字」），几秒后自己消失。 */
  const [copyHint, setCopyHint] = useState("");
  const copyHintTimerRef = useRef<number | null>(null);
  const mouseCleanupRef = useRef<(() => void) | null>(null);
  const writeParsedRef = useRef<{ dispose: () => void } | null>(null);
  const selectionChangeRef = useRef<{ dispose: () => void } | null>(null);
  /** 解除「框选期间按住输出」的钩子；切模式与卸载都要调用。 */
  const holdReleaseRef = useRef<(() => void) | null>(null);
  /** 框选期间推迟的 fit 在这里补做（见 safeFit）。 */
  const flushFitRef = useRef<(() => void) | null>(null);
  /** 最近一次选区的坐标，用于「被非用户操作清掉后恢复」。 */
  const lastSelPosRef = useRef<{ x: number; y: number; length: number } | null>(null);
  /** 选区建立之后用户有没有敲过键盘：敲过就说明他已经翻篇了，别把选区塞回去。 */
  const typedSinceSelectRef = useRef(false);
  /** 正在框选、画面暂停刷新（标题栏要说明，否则看起来像卡死）。 */
  const [holding, setHolding] = useState(false);
  /** 选区被「非用户操作」清掉的原因（含调用栈里的关键帧），直接显示在标题栏——
   *  不想让用户为了报个 bug 去开 DevTools。 */
  const [clearCause, setClearCause] = useState("");
  /** 开发者设置把终端钉成纯键盘模式（web_shell.mouse_mode=keyboard）：
   *  鼠标事件不发给程序，模式按钮锁住。读不到状态时按 auto 处理。 */
  const [mouseLocked, setMouseLocked] = useState(false);
  const mouseLockedRef = useRef(false);
  /** 上一次写进剪贴板的选区文本：同一段不重复复制。 */
  const lastCopiedRef = useRef("");
  /**
   * 最近一次框选的文本快照。高亮可能因为别的原因被清掉（正在查），但「用户刚框了
   * 这段」这个意图不该跟着没：右键菜单、复制按钮都优先读活选区，读不到就用它。
   * 下一次按下左键就清掉——那正是「我不要这段了」的手势。
   */
  const selectionSnapshotRef = useRef("");
  /** 程序当前有没有接管鼠标（term.modes.mouseTrackingMode !== "none"）。
   *  这是判断「切回鼠标模式后 TUI 怎么不动」的关键：它没接管的话，本来就没有鼠标可响应。 */
  const [tracking, setTracking] = useState(false);
  const trackingRef = useRef(false);
  /** 票据到手、等终端窗口挂载完成后再接 WebSocket（帧要画进 xterm）。 */
  const [pending, setPending] = useState<TerminalOpen | null>(null);
  /** Claude Web 的两个内核（社区引擎 / 官方），只在需要选择时非空。 */
  const [kernels, setKernels] = useState<TerminalKernel[]>([]);
  const [kernelChoice, setKernelChoice] = useState<string>("");

  const setPhase = useCallback((next: Phase) => {
    phaseRef.current = next;
    setPhaseState(next);
  }, []);

  const teardown = useCallback(() => {
    if (closeTimerRef.current !== null) {
      window.clearTimeout(closeTimerRef.current);
      closeTimerRef.current = null;
    }
    observerRef.current?.disconnect();
    observerRef.current = null;
    if (viewportHandlerRef.current) {
      window.visualViewport?.removeEventListener("resize", viewportHandlerRef.current);
      viewportHandlerRef.current = null;
    }
    cleanupImeRef.current?.();
    cleanupImeRef.current = null;
    mouseCleanupRef.current?.();
    mouseCleanupRef.current = null;
    writeParsedRef.current?.dispose();
    writeParsedRef.current = null;
    selectionChangeRef.current?.dispose();
    selectionChangeRef.current = null;
    holdReleaseRef.current = null;
    flushFitRef.current = null;
    selectionSnapshotRef.current = "";
    lastSelPosRef.current = null;
    setClearCause("");
    setHolding(false);
    trackingRef.current = false;
    setTracking(false);
    if (copyHintTimerRef.current !== null) {
      window.clearTimeout(copyHintTimerRef.current);
      copyHintTimerRef.current = null;
    }
    wsRef.current?.close();
    wsRef.current = null;
    termRef.current?.dispose();
    termRef.current = null;
    fitRef.current = null;
  }, []);

  /** 字节进 PTY：物理键盘经 xterm 的 onData，功能按钮经这里。都只发送、不在本地
   *  回显——画面全部来自远端 PTY，本地多写一次就会双倍字符。 */
  const sendText = useCallback((text: string) => {
    const ws = wsRef.current;
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(new TextEncoder().encode(text));
    }
  }, []);

  /// 切换鼠标/选择模式。按钮与 Ctrl+Shift+M 共用；写存储放在 updater 外面——
  /// updater 必须是纯函数（StrictMode 会调两次），副作用放里面会被执行两遍。
  /// 纯键盘模式下不切：那时「选择」是管理员钉死的，快捷键也不该能解开。
  const toggleSelectMode = useCallback(() => {
    if (mouseLockedRef.current) return;
    setSelectMode((value) => !value);
  }, []);

  useEffect(() => {
    let alive = true;
    void api.developerStatus()
      .then((status) => {
        if (alive) setMouseLocked(status.webShellMouseMode === "keyboard");
      })
      // 读不到（未登录 / 旧后端没有这个字段）就当 auto：这是默认值，不该报错。
      .catch(() => {});
    return () => {
      alive = false;
    };
  }, []);

  // 纯键盘模式：把终端钉在「选择」上。程序永远收不到鼠标事件，用户也不用每次
  // 开终端再切一次——这正是这个开关存在的理由（TUI 的审批菜单咬过人就懂了）。
  useEffect(() => {
    mouseLockedRef.current = mouseLocked;
    if (!mouseLocked) return;
    selectModeRef.current = true;
    setSelectMode(true);
  }, [mouseLocked]);

  useEffect(() => {
    // 状态落定后再落盘 + 同步 ref：ref 是事件回调读的那份。
    selectModeRef.current = selectMode;
    // 钉住时不要落盘：那是管理员设的，不该改写用户自己的偏好。
    if (!mouseLocked) writeSelectMode(selectMode);
    // 切回鼠标模式时清掉选区：留着会让人以为还在选择模式，也挡住视线。
    if (!selectMode) termRef.current?.clearSelection();
    // 不管切到哪边，按住中的输出都要补上：鼠标模式不写屏会看起来像卡死。
    holdReleaseRef.current?.();
  }, [selectMode, mouseLocked]);

  /** 把一段文本写进剪贴板；空文本提示一句，不静默失败。 */
  const copyText = useCallback(async (text: string) => {
    if (!text) {
      setCopyHint(I18N["terminal.copy.none"]);
    } else {
      try {
        await navigator.clipboard.writeText(text);
        setCopyHint(`${I18N["terminal.copied"]} ${text.length} 字`);
      } catch {
        // 非安全上下文/权限被拒：退回到隐藏 textarea + execCommand。
        const area = document.createElement("textarea");
        area.value = text;
        area.style.position = "fixed";
        area.style.opacity = "0";
        document.body.appendChild(area);
        area.select();
        const ok = document.execCommand("copy");
        area.remove();
        setCopyHint(ok
          ? `${I18N["terminal.copied"]} ${text.length} 字`
          : I18N["terminal.copy.none"]);
      }
    }
    if (copyHintTimerRef.current !== null) window.clearTimeout(copyHintTimerRef.current);
    copyHintTimerRef.current = window.setTimeout(() => setCopyHint(""), 2500);
  }, []);

  /** 当前选区；活选区没了就用快照（见 selectionSnapshotRef）。 */
  const currentSelection = useCallback(() => {
    const live = termRef.current?.getSelection() ?? "";
    return live !== "" ? live : selectionSnapshotRef.current;
  }, []);

  /** 复制当前选区（标题栏按钮、Ctrl+Shift+C、框选后自动复制都走这里）。 */
  const copySelection = useCallback(async () => {
    await copyText(currentSelection());
  }, [copyText, currentSelection]);

  const connect = useCallback(async (data: TerminalOpen) => {
    const { Terminal } = await import("@xterm/xterm");
    const { FitAddon } = await import("@xterm/addon-fit");
    if (disposedRef.current || !hostRef.current || !data.ws) return;
    // A reconnect replaces the view: drop the old terminal/socket first so a
    // second canvas does not pile up in the same host.
    teardown();

    rxRef.current = 0;
    setRxKb(0);

    const term = new Terminal({
      cursorBlink: true,
      fontSize: 13,
      // A monospace stack that actually has CJK glyphs. Without one the browser
      // falls back to a proportional font for 中文 and its punctuation, whose
      // glyphs are wider than the two cells the terminal grid gives them — which
      // reads as clipped/overlapping characters. These families are monospaced
      // for CJK too, so a full-width glyph is exactly two ASCII cells.
      fontFamily:
        '"JetBrains Mono", "Cascadia Mono", "SFMono-Regular", Menlo, Consolas, '
        + '"Sarasa Mono SC", "Noto Sans Mono CJK SC", "Source Han Mono SC", '
        + '"Microsoft YaHei Mono", "WenQuanYi Micro Hei Mono", monospace',
      scrollback: 3000,
      // macOS 上 xterm 默认不认 Option 框选（这个选项默认 false），只有 Shift 那条路；
      // 打开它，Mac 用户才有和别处一致的「按住修饰键临时框选」。
      macOptionClickForcesSelection: true,
      theme: {
        background: "#1b1b1f",
        foreground: "#e6e1e5",
        cursor: "#d0bcff",
        selectionBackground: "#4a4458",
      },
    });
    const fit = new FitAddon();
    term.loadAddon(fit);
    term.open(hostRef.current);
    fit.fit();
    termRef.current = term;
    fitRef.current = fit;

    // ── 输出缓冲：IME 组词与框选共用 ──────────────────────────────────────────
    // 两条都需要「先别写屏」：组词时写屏会把候选框弄跑（见下面 IME 那段），
    // 框选时写屏会**直接把选区弄没**——xterm 的 SelectionService 挂在
    // `buffer.lines.onTrim` 上，而备用缓冲区（TUI 全屏用的那个）的 maxLength 就等于
    // 行数，TUI 每滚一帧都触发一次 onTrim，选区坐标被上移、越界即清空。所以选区
    // 根本活不过 TUI 的下一帧，不是右键的问题。
    // 做法：框选期间（拖动中或已有选区）把 PTY 输出攒着不写屏，选区消失后一次性补上。
    let composing = false;
    /** 攒下的 PTY 字节，解除按住时按原顺序写回。 */
    let pendingOutput: Uint8Array[] = [];
    let pendingBytes = 0;
    const MAX_PENDING_BYTES = 512 * 1024;
    /** 框选期间的上限放宽：TUI 每秒能刷几十 KB，512 KB 只够几秒。 */
    const MAX_HOLD_BYTES = 4 * 1024 * 1024;
    /** 左键是否按着。**任何模式下都记**：判断「这次拖动是不是本地框选」要用它，
     *  而选择模式之外也可能有本地框选（程序没接管鼠标时的原生选择）。 */
    let leftDown = false;
    /** 选择模式下我们自己驱动的框选起点（单元格）。非空 = 正在框选。 */
    let dragStart: { col: number; row: number } | null = null;
    /** 屏幕坐标 → 单元格。用 .xterm-screen 的实际尺寸均分，跟着 fit 走。 */
    const cellAt = (event: MouseEvent) => {
      const screen = host.querySelector(".xterm-screen");
      const rect = (screen ?? host).getBoundingClientRect();
      return cellFromPoint(event.clientX, event.clientY, rect, term.cols, term.rows);
    };
    const flushOutput = () => {
      if (pendingOutput.length === 0) return;
      const chunks = pendingOutput;
      pendingOutput = [];
      pendingBytes = 0;
      for (const chunk of chunks) term.write(chunk);
    };
    /** 正在把被误清的选区放回去（一个宏任务），这期间也不许输出溜进来。 */
    let restoring = false;
    /** 该不该按住输出：有选区，或这次拖动确实是本地框选（见 shouldHoldOutput）。 */
    const shouldHold = () =>
      restoring || shouldHoldOutput(selectState(), term.hasSelection(), leftDown);
    /** 解除按住（切回鼠标模式、选区消失、组件卸载都走这里）。 */
    const releaseHold = () => {
      flushOutput();
      setHolding(false);
      // 框选期间推迟的 fit 现在补做（行数变了也无所谓了，选区已经没了）。
      flushFitRef.current?.();
    };
    holdReleaseRef.current = releaseHold;

    // ── 框选与复制 ──────────────────────────────────────────────────────────
    // TUI 一开鼠标上报（DECSET 1000/1002/1003 + 1006），xterm 就整个禁用
    // SelectionService，把拖动当程序的点选/滚动转发出去：框选不了，也就复制不了
    // （裸 Ctrl+C 是 SIGINT，不能拿来复制）。三处补救：
    //  1. 选择模式：给鼠标事件补上 shiftKey 再重放。xterm 的 shouldForceSelection
    //     非 Mac 只认 Shift（Mac 认 Alt），于是它走本地选择、不上报给程序；
    //  2. 滚轮：attachCustomWheelEventHandler 返回 false 拦下转发，自己滚回滚区；
    //  3. 框选结束自动复制，另有复制按钮与 Ctrl+Shift+C。
    const host = hostRef.current;
    const selectState = () => ({
      selectMode: selectModeRef.current,
      tracking: term.modes.mouseTrackingMode !== "none",
    });
    const onMouse = (event: MouseEvent) => {
      if (event.type === "mousedown" && event.button === 0) {
        leftDown = true;
        // 新的按下 = 放弃上一段框选（跟视觉选区被点掉是同一个手势）。
        selectionSnapshotRef.current = "";
        lastSelPosRef.current = null;
        typedSinceSelectRef.current = false;
      }
      if (event.type === "mouseup" && event.button === 0) leftDown = false;
      // 右键：只挡住「转发给程序」。程序收到右键会重绘，选区在菜单弹出来之前就没了。
      if (shouldBlockForContextMenu(
        event,
        selectState(),
        term.hasSelection() || selectionSnapshotRef.current !== "",
      )) {
        event.stopPropagation();
        return;
      }
      // 选择模式 + 程序开了鼠标上报：**鼠标事件一个都不给 xterm**。
      //
      // 为什么必须一个都不给：xterm 把**任何鼠标报告**都当成用户输入
      // （CoreMouseService.triggerMouseEvent → triggerDataEvent(data, true) → onUserInput
      // → clearSelection），而 Kimi 这类 TUI 开的是 ?1003h——「任意移动」上报，连没按键
      // 的掠过都发。所以只拦拖动是不够的：松手之后鼠标随便一动，选区又被清掉。
      // （更早的「补 Shift 重放」更不够：mousedown 处理器会查 shouldForceSelection，
      // 但 document 上的 drag/move 上报不查，选区根本长不起来——实测只能复制到 1 个字。）
      if (selectModeRef.current && term.modes.mouseTrackingMode !== "none") {
        if (event.type === "mousedown" && event.button === 0) {
          dragStart = cellAt(event);
          term.clearSelection();
          // 焦点还得给终端，否则点完就打不了字（事件被我们拦了，xterm 自己那套不跑）
          term.focus();
        } else if (event.type === "mousemove" && dragStart) {
          const range = linearRange(dragStart, cellAt(event), term.cols);
          term.select(range.col, range.row, range.length);
        } else if (event.type === "mouseup" && dragStart) {
          dragStart = null;
          // 不 return：下面的 mouseup 分支还要做自动复制
        }
        event.stopPropagation();
        // mouseup 放它走完（复制分支要用），其余就地结束
        if (event.type !== "mouseup") {
          event.preventDefault();
          return;
        }
      }
      if (event.type === "mouseup" && event.button === 0) {
        // 重放是同步的，选择已更新；Shift 那条路 xterm 的监听在冒泡阶段，
        // 排到这一帧之后再读才拿得到。
        window.setTimeout(() => {
          if (termRef.current !== term) return;
          if (!term.hasSelection() && selectionSnapshotRef.current === "") {
            // 只是点了一下、没框住东西：把按住的输出补上，别让用户以为卡了。
            releaseHold();
            return;
          }
          // 松开这一刻活选区可能刚被「鼠标上报」清掉，所以读快照（onSelectionChange
          // 在拖动期间一直在更新它）。
          const text = term.getSelection() || selectionSnapshotRef.current;
          // 同一段内容不重复写剪贴板：鼠标模式下点一下也会走到这里，
          // 而那时选中的是上一次的框选。
          if (!text || text === lastCopiedRef.current) return;
          lastCopiedRef.current = text;
          void copySelection();
        }, 0);
      }
    };
    // 右键：把 xterm 的选区**镜像成真实 DOM 选区**，并且**不让 xterm 插手**。
    //
    // 两件必须同时做的事：
    //
    // 1. xterm 画在 canvas 上，它的选区浏览器看不见，所以菜单里没有「搜索」、
    //    「复制」也拿不到内容。镜像成普通元素的 Range 选区，浏览器才认得。
    // 2. xterm 自己的 `rightClickHandler` 会把隐藏 textarea **挪到指针底下**再
    //    `select()`。那一挪，浏览器就把这次右键当成「输入框右键」：菜单变成
    //    剪切/复制/粘贴那一套，而文本选区已经被我们挪走 → 「复制」是灰的，
    //    也永远不会有「搜索」。所以要在**捕获阶段**把它拦掉（xterm 的监听挂在
    //    .xterm 上，是 host 的后代），让命中测试落在 canvas 上 = 普通页面菜单。
    //
    // 注意全程**不能 preventDefault**：我们要的就是浏览器那个菜单。
    /** 镜像存活期间为真：这时 document 上的 copy 事件由我们喂数据（见 onCopy）。 */
    let mirrorAlive = false;
    const mirrorSelection = (event: MouseEvent) => {
      const text = term.getSelection() || selectionSnapshotRef.current;
      if (!text) return;
      // 拦住 xterm 的 textarea 挪移；焦点仍然交给终端，菜单里的「粘贴」才有落点。
      event.stopPropagation();
      term.focus();
      const mirror = document.createElement("div");
      mirror.className = "terminal-selection-mirror";
      mirror.textContent = text;
      // 关键：镜像必须**在指针下面、而且能被命中**。浏览器是在 contextmenu 派发完之后
      // 对指针位置做命中测试来建菜单的——命中的是画布，就只给「另存为图片」那套；
      // 命中的是一段被选中的文本，才有「复制 / 搜索」。xterm 自己也是这么干的
      // （把隐藏 textarea 移到光标下、放大到 20×20、给 z-index），区别是 textarea 只
      // 给输入框语义（够不着「搜索」），普通元素给的是文档选区语义。
      mirror.style.left = `${event.clientX - 10}px`;
      mirror.style.top = `${event.clientY - 10}px`;
      document.body.appendChild(mirror);
      const range = document.createRange();
      range.selectNodeContents(mirror);
      const selection = window.getSelection();
      selection?.removeAllRanges();
      selection?.addRange(range);
      // 不能立刻删：浏览器是在 contextmenu 处理完之后才读选区建菜单的。
      //
      // **也不能挂在 blur 上删**：右键菜单弹出时页面必然失焦，挂在 blur 上等于
      // 在菜单正要读选区的那一刻把它删掉——实测菜单因此变成「页面菜单」，
      // 复制/搜索/粘贴一个都没有。活到下一次按下鼠标，兜底 60 秒。
      const drop = () => {
        window.clearTimeout(timer);
        window.removeEventListener("mousedown", drop, true);
        mirrorAlive = false;
        mirror.remove();
      };
      const timer = window.setTimeout(drop, 60_000);
      window.addEventListener("mousedown", drop, true);
      mirrorAlive = true;
    };
    // 菜单里点「复制」时由我们喂数据。浏览器认不认那个 1px 镜像里的选区，各家实现
    // 不一样（实测 Edge 有时给的是「页面菜单」，复制项直接没有）；但 copy 事件一定会
    // 派发，这里把选中文本塞进 clipboardData，复制这条路就是确定的了。
    // 只在镜像存活期间接管，免得把页面上别处的复制也劫走。
    const onCopy = (event: ClipboardEvent) => {
      if (!mirrorAlive) return;
      const text = term.getSelection() || selectionSnapshotRef.current;
      if (!text || !event.clipboardData) return;
      event.clipboardData.setData("text/plain", text);
      event.preventDefault();
    };
    document.addEventListener("copy", onCopy, true);
    // 捕获阶段：必须赶在 xterm 的监听之前（见上）。
    host.addEventListener("contextmenu", mirrorSelection, true);
    const MOUSE_EVENTS = ["mousedown", "mousemove", "mouseup"] as const;
    for (const type of MOUSE_EVENTS) host.addEventListener(type, onMouse, true);
    mouseCleanupRef.current = () => {
      for (const type of MOUSE_EVENTS) host.removeEventListener(type, onMouse, true);
      host.removeEventListener("contextmenu", mirrorSelection, true);
      document.removeEventListener("copy", onCopy, true);
    };
    term.attachCustomWheelEventHandler((event) => {
      // Shift+滚轮永远是本地滚动：程序把滚轮拿去自己用时（Qwen Code 的
      // ScrollableList 那种），这是除滚动条外唯一还够得着回滚区的办法——
      // xterm / iTerm 也是这个约定。
      // 程序没开上报时不要返回 false：那时 xterm 自己滚得更好（灵敏度与惯性）。
      if (!event.shiftKey && !shouldScrollLocally(selectState())) return true;
      term.scrollLines(event.deltaY > 0 ? 3 : -3);
      return false;
    });
    // 程序什么时候接管鼠标是动态的（进 TUI 才开上报），所以盯着输出解析完的时机：
    // 一旦从 none 变成有上报，就在鼠标模式下提示一次怎么框选——等用户拖坏了审批
    // 菜单再发现就晚了。
    const writeParsed = term.onWriteParsed(() => {
      // tracking 是会变的（进菜单才开、退回提示符就关），只在变化时 setState，
      // 否则每次输出都重渲染。
      const on = term.modes.mouseTrackingMode !== "none";
      if (on !== trackingRef.current) {
        trackingRef.current = on;
        setTracking(on);
      }
    });
    writeParsedRef.current = writeParsed;

    // 选区没了就把按住的输出补上：用户点空处、按 Esc 清选区、或者选区被
    // 撑爆上限冲掉，都走这一条，屏幕不会一直停着。
    let hadSelection = false;
    const selectionChanged = term.onSelectionChange(() => {
      const now = term.hasSelection();
      if (now) {
        // 活选区还在就把文本与坐标持续记下来。不是洁癖：xterm 把**任何鼠标报告**都
        // 当成「用户输入」（CoreMouseService.triggerMouseEvent → triggerDataEvent(data, true)
        // → onUserInput → clearSelection），而选择模式下 mouseup 那一下会照常发出
        // 「按键释放」报告——松手瞬间选区就没了。有这份快照才能恢复、也才能让
        // 右键菜单与自动复制拿得到内容。
        selectionSnapshotRef.current = term.getSelection();
        const pos = term.getSelectionPosition();
        lastSelPosRef.current = pos
          ? {
              x: pos.start.x,
              y: pos.start.y,
              length: (pos.end.y - pos.start.y) * term.cols + (pos.end.x - pos.start.x),
            }
          : null;
      }
      if (!now && hadSelection && !leftDown) {
        const pos = lastSelPosRef.current;
        // 自愈：输出还被按着（画面没动），这时选区被清只能是别的原因——实测就是上面
        // 那条鼠标报告。把选区按原坐标放回去，用户就还能右键。
        // 用户敲过键盘就不恢复：那表示他已经翻篇，塞回去反而挡住他的输入。
        if (pos && pos.length > 0 && !typedSinceSelectRef.current) {
          lastSelPosRef.current = null; // 只恢复一次，别跟清除方打乒乓球
          restoring = true;
          window.setTimeout(() => {
            restoring = false;
            if (termRef.current !== term || term.hasSelection()) return;
            term.select(pos.x, pos.y, pos.length);
            setClearCause(I18N["terminal.selection.restored"]);
          }, 0);
        }
        // eslint-disable-next-line no-console
        console.warn("[hdsl] 终端选区被非用户操作清掉", {
          holding: pendingBytes > 0,
          pendingBytes,
          mouseTracking: term.modes.mouseTrackingMode,
          selectMode: selectModeRef.current,
          cols: term.cols,
          rows: term.rows,
        });
        // onSelectionChange 是**同步**从 SelectionService.clearSelection() 里 fire 的，
        // 所以这里的调用栈就是凶手本人。
        // eslint-disable-next-line no-console
        console.trace("[hdsl] 谁清的选区");
        const stack = new Error().stack ?? "";
        const cause = /onTrim|_handleTrim|CircularList/.test(stack) ? "滚动裁剪"
          : /onResize|_handleResize|FitAddon/.test(stack) ? "尺寸变化"
          : /triggerMouseEvent|CoreMouseService/.test(stack) ? "鼠标上报"
          : /onUserInput/.test(stack) ? "被当成用户输入"
          : "未知";
        setClearCause(`选区被清：${cause}`);
      }
      hadSelection = now;
      if (leftDown || now) return;
      releaseHold();
    });
    selectionChangeRef.current = selectionChanged;

    term.attachCustomKeyEventHandler((event) => {
      if (event.type === "keydown") {
        // 敲键 = 用户已经翻篇：不再把被清掉的选区塞回去（否则他打的字会被按住看不见）。
        typedSinceSelectRef.current = true;
      }
      if (event.type !== "keydown" || !event.ctrlKey || !event.shiftKey) return true;
      // Ctrl+Shift+C 复制；裸 Ctrl+C 照旧发下去——那是 SIGINT，不能抢。
      if (event.key === "C" || event.key === "c") {
        void copySelection();
        return false;
      }
      // Ctrl+Shift+M 切换鼠标/选择模式：按钮够不着时的退路（窗口窄被挤、触摸板失灵），
      // 焦点在终端里就能切。
      if (event.key === "M" || event.key === "m") {
        toggleSelectMode();
        return false;
      }
      return true;
    });

    // ── IME guard ──────────────────────────────────────────────────────────
    // xterm 6 keeps a hidden <textarea> for input. Two upstream defects show up
    // through it, and both are worse in a full-screen TUI that writes frames
    // continuously:
    //  1. every terminal write while a composition is active re-anchors the
    //     composition/candidate box to the buffer cursor (xterm's CompositionHelper
    //     runs updateCompositionElements on every render). A streaming turn or a
    //     spinner therefore makes the Chinese candidate window drift;
    //  2. uppercase letters and spaces leave their character in that textarea; a
    //     later keyCode-229 key can re-emit the whole accumulated value through
    //     onData (xtermjs/xterm.js#6078). In the TUI that reads as an earlier
    //     block of text being pasted into the composer again.
    // Buffer PTY output while composing, and sweep the textarea once keys settle.
    // screenReaderMode is skipped: that mode deliberately keeps the textarea value
    // readable by assistive technology.
    // （缓冲区与 flushOutput 在前面「输出缓冲」那段，框选也用它。）
    let sweepTimer: number | undefined;
    const textarea = term.textarea;

    const sweepTextarea = () => {
      if (term.options.screenReaderMode === true || composing) return;
      if (sweepTimer !== undefined) window.clearTimeout(sweepTimer);
      // xterm reads the textarea value in a setTimeout(0) when a composition
      // finalizes; clearing before that would eat the just-committed text.
      sweepTimer = window.setTimeout(() => {
        sweepTimer = undefined;
        if (composing || termRef.current !== term) return;
        const input = term.textarea;
        if (input === undefined || input.value === "") return;
        input.value = "";
        input.setSelectionRange(0, 0);
      }, 50);
    };
    const onCompositionStart = () => {
      composing = true;
      if (sweepTimer !== undefined) {
        window.clearTimeout(sweepTimer);
        sweepTimer = undefined;
      }
    };
    const onCompositionEnd = () => {
      composing = false;
      // xterm schedules its own commit in setTimeout(0); flush after it.
      window.setTimeout(() => {
        if (!composing && termRef.current === term) flushOutput();
      }, 0);
      sweepTextarea();
    };
    const onKeyUp = () => sweepTextarea();
    const onBlur = () => {
      if (!composing) return;
      composing = false;
      flushOutput();
    };
    textarea?.addEventListener("compositionstart", onCompositionStart);
    textarea?.addEventListener("compositionend", onCompositionEnd);
    textarea?.addEventListener("keyup", onKeyUp);
    textarea?.addEventListener("blur", onBlur);
    cleanupImeRef.current = () => {
      if (sweepTimer !== undefined) {
        window.clearTimeout(sweepTimer);
        sweepTimer = undefined;
      }
      textarea?.removeEventListener("compositionstart", onCompositionStart);
      textarea?.removeEventListener("compositionend", onCompositionEnd);
      textarea?.removeEventListener("keyup", onKeyUp);
      textarea?.removeEventListener("blur", onBlur);
      pendingOutput = [];
      pendingBytes = 0;
    };

    const protocol = window.location.protocol === "https:" ? "wss" : "ws";
    // The server returns a panel-internal path ("/ws/terminal/{ticket}").
    // withBase adds the public mount point ("/hdsl"), the same way every other
    // API and the status socket do; without it a sub-path deployment opens the
    // ticket successfully and then dials the wrong URL. The protocol allows an
    // absolute ws:// or wss:// answer too — prefixing that would produce
    // garbage, so it is used as it came.
    const wsUrl = /^wss?:\/\//i.test(data.ws)
      ? data.ws
      : `${protocol}://${window.location.host}${withBase(data.ws)}`;
    const ws = new WebSocket(wsUrl);
    ws.binaryType = "arraybuffer";
    wsRef.current = ws;

    term.onData((chunk) => sendText(chunk));
    term.onResize(({ cols, rows }) => {
      if (ws.readyState === WebSocket.OPEN) {
        ws.send(JSON.stringify({ type: "resize", cols, rows }));
      }
    });

    // fit() ran before the socket existed, so its resize was dropped. Send
    // the real size once the handshake completes; the PTY starts at 80x24.
    ws.onopen = () => {
      if (ws.readyState === WebSocket.OPEN) {
        ws.send(JSON.stringify({ type: "resize", cols: term.cols, rows: term.rows }));
      }
    };

    /** 收到二进制帧：计数并渲染。「已接收 N KB」用来区分「没收到字节」和
     *  「收到了但 xterm 没画出来」——这次空白屏就是后者。 */
    const acceptBytes = (bytes: Uint8Array) => {
      rxRef.current += bytes.byteLength;
      setRxKb(Math.floor(rxRef.current / 1024));
      if (composing || shouldHold()) {
        pendingOutput.push(bytes);
        pendingBytes += bytes.byteLength;
        // 徽标只在「真的按住并攒了字节」时亮：它说的是画面停了，
        // 而不是「你按住了鼠标」。
        if (!composing) setHolding(true);
        // A pathological stream must not grow without bound; flush at the cap
        // even mid-composition rather than losing output entirely.
        // 框选时上限更宽（MAX_HOLD_BYTES），但到顶照样放行：宁可选区没掉，
        // 也不能让内存无限涨。
        const cap = shouldHold() ? MAX_HOLD_BYTES : MAX_PENDING_BYTES;
        if (pendingBytes >= cap) {
          flushOutput();
          if (!composing) setHolding(false);
        }
        return;
      }
      term.write(bytes);
    };

    ws.onmessage = (event) => {
      if (typeof event.data === "string") {
        try {
          const control = JSON.parse(event.data) as {
            type?: string;
            code?: number;
            failedWithoutOutput?: boolean;
          };
          if (control.type === "ready") {
            setPhase("running");
            term.focus();
          } else if (control.type === "exit") {
            setExitCode(control.code ?? 0);
            term.write(`\r\n\x1b[90m${I18N["terminal.ended"]} (${control.code ?? 0})\x1b[0m\r\n`);
            if (control.failedWithoutOutput) {
              // The child never printed anything, so the empty screen is the failure and
              // not a viewer that missed the output — say what to do about it instead of
              // leaving a bare exit code.
              term.write(`\x1b[90m${I18N["terminal.failedWithoutOutput"]}\x1b[0m\r\n`);
            }
            setPhase("ended");
            ws.close();
            closeTimerRef.current = window.setTimeout(() => onCloseRef.current(), 3000);
          }
        } catch {
          term.write(event.data);
        }
      } else if (event.data instanceof ArrayBuffer) {
        acceptBytes(new Uint8Array(event.data));
      } else if (event.data instanceof Blob) {
        // binaryType is "arraybuffer", but a browser that ignored it must not
        // leave a silent black screen.
        void event.data.arrayBuffer().then((buffer) => acceptBytes(new Uint8Array(buffer)));
      }
    };
    ws.onerror = () => {
      if (disposedRef.current) {
        return;
      }
      // During "opening" the close handler below carries the stage-specific
      // explanation; flipping the phase here would hide it.
      if (phaseRef.current === "opening") {
        return;
      }
      setPhase("error");
      setMessage(I18N["terminal.error"]);
    };
    ws.onclose = (event) => {
      if (disposedRef.current) {
        return;
      }
      if (phaseRef.current === "running") {
        setPhase("detached");
      } else if (phaseRef.current === "opening") {
        // The ticket is already issued at this point, so a close before
        // "ready" is a channel problem, not a password one. Say which stage
        // failed: a sub-path proxy that drops the WebSocket prefix looks
        // exactly like this.
        setPhase("error");
        setMessage(
          "终端票据已获取，但 WebSocket 通道连接失败" +
            (event.code ? `（${event.code}${event.reason ? `：${event.reason}` : ""}）` : "") +
            "。请检查反向代理的子路径与 WebSocket Upgrade 配置。",
        );
      }
    };

    // 行数一变 xterm 就清选区（onResize → rowsChanged → clearSelection），而我们自己的
    // UI（复制提示、暂停徽标）都可能让标题栏高度动一下。框选期间先不 fit，等选区没了再补。
    let fitDeferred = false;
    const safeFit = () => {
      if (shouldHold()) {
        fitDeferred = true;
        return;
      }
      fit.fit();
    };
    flushFitRef.current = () => {
      if (!fitDeferred) return;
      fitDeferred = false;
      fit.fit();
    };

    // 软键盘起落只改 visualViewport、不改 layout viewport（iOS 尤其如此），只看
    // 元素尺寸会漏掉。手机形态把窗口高度直接钉在可视高度上，fit() 随之重算行列；
    // 宽屏不动内联样式，高度交给 CSS 的 min(72vh, 760px)。
    const applyViewport = () => {
      const win = winRef.current;
      const vv = window.visualViewport;
      if (!win || !vv) return;
      if (window.matchMedia("(max-width: 720px)").matches) {
        win.style.height = `${Math.round(vv.height)}px`;
      } else {
        win.style.height = "";
      }
      safeFit();
    };
    applyViewport();
    if (window.visualViewport) {
      viewportHandlerRef.current = applyViewport;
      window.visualViewport.addEventListener("resize", applyViewport);
    }

    const observer = new ResizeObserver(safeFit);
    observer.observe(hostRef.current);
    observerRef.current = observer;
  }, [teardown, sendText, setPhase]);

  /// 申请票据并进入终端。前置步骤（密码 / 内核）已经走完时才调用。
  const openSession = useCallback(async (kernel?: string) => {
    if (!target) return;
    const generation = ++generationRef.current;
    if (kernel) kernelRef.current = kernel;
    setPhase("opening");
    setMessage("");
    try {
      const data =
        target.kind === "rescue"
          ? await api.openRescueTerminal()
          : target.kind === "zcode"
            ? await api.openZcodeTerminal(target.id)
            : target.kind === "mc"
              ? await api.mc.consoleTicket(target.id)
              : target.kind === "brand"
                ? await api.openBrandTerminal(target.brand as BrandId, target.id, undefined, kernel)
                : await api.openDshTerminal(target.id);
      if (disposedRef.current || generation !== generationRef.current) return;
      if (data.mode === "desktop") {
        setPhase("desktop");
        return;
      }
      // 票据到手，但终端窗口还没挂载（对话框要换成终端），等 effect 接。
      setPending(data);
      setPhase("connecting");
    } catch (e) {
      if (disposedRef.current || generation !== generationRef.current) return;
      if (e instanceof ApiError && e.status === 403 && e.message.includes("web_shell_disabled")) {
        setPhase("error");
        setMessage("Web Shell 已在「设置 → 开发者模式」里关闭");
        return;
      }
      if (e instanceof ApiError && e.status === 403 && e.message.includes("insecure_transport")) {
        setPhase("error");
        setMessage("Web Shell 需要 HTTPS，请先在「设置 → HTTPS 证书」里启用");
        return;
      }
      if (e instanceof ApiError && e.status === 403) {
        setPhase("password");
        return;
      }
      if (e instanceof ApiError && e.status === 409 && e.message.includes("developer_password_not_set")) {
        setPhase("setup");
        return;
      }
      setPhase("error");
      setMessage(e instanceof Error ? e.message : String(e));
    }
  }, [target, setPhase]);

  /// Claude Web 有社区引擎和官方两个内核：提权之后让用户选一个，其余品牌
  /// 直接进终端。只有一个可用内核、或者查询失败时按服务端默认走，不挡路。
  const askKernel = useCallback(async (): Promise<boolean> => {
    if (!target || target.kind !== "brand" || target.brand !== "claude-web") return false;
    // The rescue TUI has no kernels; the guard above already returns false.
    try {
      const info = await api.brandTerminalKernels(target.brand, target.id);
      const usable = info.kernels.filter((kernel) => kernel.available);
      if (usable.length < 2) return false;
      setKernels(usable);
      setKernelChoice(info.default ?? usable[0].id);
      setPhase("kernel");
      return true;
    } catch {
      return false;
    }
  }, [target, setPhase]);

  /// 挂载后第一步：先确认开发者密码的状态，再决定画哪一页。
  const begin = useCallback(async () => {
    if (!target) return;
    setPhase("opening");
    setMessage("");
    try {
      const status = await api.developerStatus();
      setElevationExpiry(status.expiresAt ? Date.parse(status.expiresAt) : null);
      if (!status.webShellEnabled) {
        setPhase("error");
        setMessage("Web Shell 已在「设置 → 开发者模式」里关闭");
        return;
      }
      if (!status.https) {
        setPhase("error");
        setMessage("Web Shell 需要 HTTPS，请先在「设置 → HTTPS 证书」里启用");
        return;
      }
      if (!status.devPasswordSet) {
        setPhase("setup");
        return;
      }
      if (!status.elevated) {
        setPhase("password");
        return;
      }
      if (await askKernel()) return;
      await openSession();
    } catch (e) {
      setPhase("error");
      setMessage(e instanceof Error ? e.message : String(e));
    }
  }, [target, askKernel, openSession, setPhase]);

  /// 提权成功之后：先问内核，再开终端。
  const afterElevation = useCallback(async () => {
    if (await askKernel()) return;
    await openSession();
  }, [askKernel, openSession]);

  /// 终端窗口挂载完成后再接 WebSocket——票据在对话框阶段就拿好了。
  useEffect(() => {
    if (phase !== "connecting" || !pending || !hostRef.current) return;
    const data = pending;
    setPending(null);
    void connect(data);
  }, [phase, pending, connect, setPhase]);

  useEffect(() => {
    if (!target) return;
    disposedRef.current = false;
    void begin();
    return () => {
      disposedRef.current = true;
      teardown();
    };
  }, [target, begin, teardown]);

  /// 每 30 秒对一次表：提权会被其它页面延长、被使用滑动、或悄悄到期，
  /// 头部倒计时始终要以面板为准；读失败就保持现状。
  useEffect(() => {
    if (!target) return;
    const poll = window.setInterval(() => {
      api
        .developerStatus()
        .then((s) => setElevationExpiry(s.expiresAt ? Date.parse(s.expiresAt) : null))
        .catch(() => {});
    }, 30000);
    return () => window.clearInterval(poll);
  }, [target]);

  /// 每秒走一格——但**只在真的有提权倒计时可显示时**：没提权时头部根本不画这一段，
  /// 白跑一个 1Hz 重渲染（终端窗口一开就是几小时，没必要）。
  useEffect(() => {
    if (elevationExpiry === null) return;
    const tick = window.setInterval(() => setNowMs(Date.now()), 1000);
    return () => window.clearInterval(tick);
  }, [elevationExpiry]);

  const submitPassword = async () => {
    if (!password) return;
    setBusy(true);
    setMessage("");
    try {
      const elevation = await api.elevateDeveloper(password);
      setElevationExpiry(elevation.expiresAt ? Date.parse(elevation.expiresAt) : null);
      setPassword("");
      await afterElevation();
    } catch (e) {
      setMessage(e instanceof ApiError && e.status === 429 ? I18N["terminal.password.locked"] : e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  };

  const submitSetup = async () => {
    if (!setupAdmin || !setupPassword || setupPassword !== setupConfirm) {
      setMessage(I18N["terminal.setup.mismatch"]);
      return;
    }
    setBusy(true);
    setMessage("");
    try {
      await api.setDeveloperPassword(setupAdmin, setupPassword, setupConfirm);
      const elevation = await api.elevateDeveloper(setupPassword);
      setElevationExpiry(elevation.expiresAt ? Date.parse(elevation.expiresAt) : null);
      setSetupAdmin("");
      setSetupPassword("");
      setSetupConfirm("");
      await afterElevation();
    } catch (e) {
      setMessage(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  };

  const stopSession = async () => {
    if (!target) return;
    if (target.kind === "mc") {
      // MC 的「停止」是关服，属于功能页的动作（要提权、要停所有服），
      // 不能藏在控制台底栏里误点一次。这里只关窗口。
      onClose();
      return;
    }
    setBusy(true);
    try {
      if (target.kind === "rescue") {
        await api.closeRescueTerminal();
      } else if (target.kind === "zcode") {
        await api.closeZcodeTerminal(target.id);
      } else if (target.kind === "brand") {
        await api.closeBrandTerminal(target.brand as BrandId, target.id);
      } else {
        await api.closeDshTerminal(target.id);
      }
    } catch {
      // 进程可能已经退出；关闭窗口即可。
    } finally {
      setBusy(false);
      teardown();
      onCloseRef.current();
    }
  };

  if (!target) return null;

  /** 头部提权倒计时。提权过期只影响开新终端/重连，不动已连接的终端——
   *  agent 继续跑，这里只负责让用户心里有数，到期后重连时再验证即可。 */
  let elevationCountdown: { text: string; tone: "ok" | "soon" | "expired" } | null = null;
  if (elevationExpiry != null) {
    const left = elevationExpiry - nowMs;
    if (left <= 0) {
      elevationCountdown = { text: "提权已过期", tone: "expired" };
    } else {
      const totalSec = Math.floor(left / 1000);
      const h = Math.floor(totalSec / 3600);
      const m = Math.floor((totalSec % 3600) / 60);
      const s = totalSec % 60;
      const mm = m.toString().padStart(2, "0");
      const ss = s.toString().padStart(2, "0");
      elevationCountdown = {
        text: h > 0 ? `提权剩余 ${h}:${mm}:${ss}` : `提权剩余 ${m}:${ss}`,
        tone: left < 5 * 60_000 ? "soon" : "ok",
      };
    }
  }

  // 前置步骤画对话框：先密码（或首次设置）、必要时选内核，然后才换成终端窗口。
  if (isDialogPhase(phase)) {
    return (
      <Dialog
        open
        title={`${target.name} · ${I18N["terminal.title"]}`}
        onClose={busy ? undefined : onClose}
        closeOnBackdrop={!busy}
      >
        {phase === "opening" && (
          <div className="hint" style={{ display: "flex", alignItems: "center", gap: 10 }}>
            <span className="spinner" />
            <span>正在申请终端…</span>
          </div>
        )}

        {phase === "password" && (
          <div style={{ display: "flex", flexDirection: "column", gap: 8 }}>
            <div>{I18N["terminal.password.prompt"]}</div>
            <input
              className="input"
              type="password"
              autoFocus
              value={password}
              placeholder={I18N["terminal.password.placeholder"]}
              onChange={(e) => setPassword(e.target.value)}
              onKeyDown={(e) => {
                if (e.key === "Enter") void submitPassword();
              }}
            />
            {message && <div className="hint error">{message}</div>}
            <div className="dialog-actions">
              <button className="btn btn-text dim" disabled={busy} onClick={onClose}>
                {I18N["button.cancel"]}
              </button>
              <button className="btn btn-raised ripple-host" disabled={busy || !password} onClick={() => void submitPassword()}>
                {I18N["terminal.password.submit"]}
              </button>
            </div>
          </div>
        )}

        {phase === "setup" && (
          <div style={{ display: "flex", flexDirection: "column", gap: 8 }}>
            <div>{I18N["terminal.setup.prompt"]}</div>
            <input
              className="input"
              type="password"
              autoFocus
              placeholder={I18N["terminal.setup.panel"]}
              value={setupAdmin}
              onChange={(e) => setSetupAdmin(e.target.value)}
            />
            <input
              className="input"
              type="password"
              placeholder={I18N["terminal.setup.password"]}
              value={setupPassword}
              onChange={(e) => setSetupPassword(e.target.value)}
            />
            <input
              className="input"
              type="password"
              placeholder={I18N["terminal.setup.confirm"]}
              value={setupConfirm}
              onChange={(e) => setSetupConfirm(e.target.value)}
              onKeyDown={(e) => {
                if (e.key === "Enter") void submitSetup();
              }}
            />
            {message && <div className="hint error">{message}</div>}
            <div className="dialog-actions">
              <button className="btn btn-text dim" disabled={busy} onClick={onClose}>
                {I18N["button.cancel"]}
              </button>
              <button
                className="btn btn-raised ripple-host"
                disabled={busy || !setupAdmin || !setupPassword || !setupConfirm}
                onClick={() => void submitSetup()}
              >
                {I18N["terminal.setup.submit"]}
              </button>
            </div>
          </div>
        )}

        {phase === "kernel" && (
          <div style={{ display: "flex", flexDirection: "column", gap: 10 }}>
            <div>选择这次要进入的 Claude Code 内核：</div>
            {kernels.map((kernel) => (
              <label
                key={kernel.id}
                style={{ display: "flex", alignItems: "flex-start", gap: 8, cursor: "pointer" }}
              >
                <input
                  type="radio"
                  name="terminal-kernel"
                  checked={kernelChoice === kernel.id}
                  onChange={() => setKernelChoice(kernel.id)}
                />
                <span>
                  <span style={{ display: "block" }}>{kernel.label}</span>
                  {kernel.detail && (
                    <span style={{ display: "block", fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                      {kernel.detail}
                    </span>
                  )}
                </span>
              </label>
            ))}
            <div className="hint">
              网页里配置的第三方供应商只对社区引擎生效；官方内核只认 Anthropic 账号。
            </div>
            <div className="dialog-actions">
              <button className="btn btn-text dim" onClick={onClose}>
                {I18N["button.cancel"]}
              </button>
              <button
                className="btn btn-raised ripple-host"
                disabled={!kernelChoice}
                onClick={() => void openSession(kernelChoice)}
              >
                {I18N["terminal.open"]}
              </button>
            </div>
          </div>
        )}
      </Dialog>
    );
  }

  return (
    <div className="terminal-overlay" role="dialog" aria-label={`${target.name} ${I18N["terminal.title"]}`}>
      <div className={`terminal-window${selectMode ? " is-select-mode" : ""}`} ref={winRef}>
        <div className="terminal-head">
          <span
            className={`terminal-tracking${tracking ? " is-on" : ""}`}
            title={tracking
              ? "程序正在接收鼠标事件：鼠标模式下拖动/点击都会交给它。要框选复制请切「选择」。"
              : "程序当前没有接收鼠标事件：这时拖动本来就是本地框选，切不切模式都一样。"}
          >
            {tracking ? I18N["terminal.tracking.on"] : I18N["terminal.tracking.off"]}
          </span>
          <span className="terminal-title">
            {target.name} · {I18N["terminal.title"]}
          </span>
          <span className={`terminal-state terminal-state-${phase}`}>
            {phaseText(phase)}
          </span>
          <span className="terminal-tools">
            <button
              type="button"
              className={`terminal-tool${selectMode ? " is-active" : ""}`}
              aria-pressed={selectMode}
              disabled={mouseLocked}
              title={mouseLocked
                ? I18N["terminal.mode.locked"]
                : (selectMode
                  ? I18N["terminal.mode.select.hint"]
                  : I18N["terminal.mode.mouse.hint"]) + "（Ctrl+Shift+M）"}
              onClick={() => {
                toggleSelectMode();
                // 切完把焦点还给终端，别让用户以为键盘失灵了。
                termRef.current?.focus();
              }}
            >
              {mouseLocked
                ? I18N["terminal.mode.pureKeyboard"]
                : selectMode ? I18N["terminal.mode.toMouse"] : I18N["terminal.mode.toSelect"]}
            </button>
            <button
              type="button"
              className="terminal-tool"
              title={I18N["terminal.copy.hint"]}
              onClick={() => void copySelection()}
            >
              {I18N["terminal.copy"]}
            </button>
            {clearCause && (
              <span className="terminal-clear-cause" title="选区被非用户操作清掉过。这行是诊断信息，请截图反馈。">
                {clearCause}
              </span>
            )}
            {holding && (
              <span
                className="terminal-hold"
                title="框选期间暂停刷新画面：TUI 一滚动就会把选区冲掉（xterm 的选区挂在滚动裁剪上）。选区消失或切回鼠标模式后自动补上。"
              >
                {I18N["terminal.holding"]}
              </span>
            )}
            {copyHint && <span className="terminal-copy-hint">{copyHint}</span>}
            {rxKb > 0 && <span className="terminal-rx">{`已接收 ${rxKb} KB`}</span>}
          </span>
          {elevationCountdown && (
            <span
              className={`terminal-elevation terminal-elevation-${elevationCountdown.tone}`}
              title="提权只影响开新终端与重连；到期不会断开当前终端，重连时再验证一次即可"
            >
              {elevationCountdown.text}
            </span>
          )}
        </div>

        <div className="terminal-body" ref={hostRef} />

        <div className="terminal-keys" role="toolbar" aria-label="终端功能键">
          {MOBILE_KEYS.map((key) => (
            <button
              key={key.label}
              type="button"
              className="terminal-key"
              aria-label={key.aria}
              title={key.aria}
              // 不让按钮抢走 xterm 隐藏输入框的焦点（手机软键盘不会因此收起）；
              // 少数仍抢走焦点的情况在 click 里把焦点还回去。
              onPointerDown={(e) => e.preventDefault()}
              onClick={() => {
                sendText(key.seq);
                termRef.current?.focus();
              }}
            >
              {key.label}
            </button>
          ))}
        </div>

        {phase === "connecting" && <div className="terminal-note">{I18N["terminal.state.opening"]}</div>}
        {phase === "desktop" && <div className="terminal-note">{I18N["terminal.desktop"]}</div>}
        {phase === "error" && <div className="terminal-note error">{message || I18N["terminal.error"]}</div>}
        {phase === "detached" && <div className="terminal-note">{I18N["terminal.detached"]}</div>}
        {phase === "ended" && <div className="terminal-note">{I18N["terminal.ended"]} ({exitCode ?? 0})</div>}

        <div className="terminal-footer">
          {(target.kind !== "mc") && (phase === "running" || phase === "detached") && (
            <button
              className="btn btn-raised danger ripple-host"
              disabled={busy}
              onClick={() => void stopSession()}
            >
              {I18N["terminal.stop"]}
            </button>
          )}
          {(phase === "detached" || phase === "error") && (
            <button className="btn btn-text ripple-host" onClick={() => void openSession(kernelRef.current || undefined)}>
              {I18N["terminal.reconnect"]}
            </button>
          )}
          <span className="spacer" />
          <button className="btn btn-text ripple-host" onClick={onClose}>
            {I18N["terminal.close"]}
          </button>
        </div>
      </div>
    </div>
  );
}

function phaseText(phase: Phase): string {
  switch (phase) {
    case "opening":
      return I18N["terminal.state.opening"];
    case "password":
    case "setup":
      return I18N["terminal.state.locked"];
    case "kernel":
      return I18N["terminal.state.kernel"];
    case "connecting":
      return I18N["terminal.state.opening"];
    case "running":
      return I18N["terminal.state.running"];
    case "ended":
      return I18N["terminal.state.ended"];
    case "detached":
      return I18N["terminal.state.detached"];
    case "desktop":
      return I18N["terminal.state.desktop"];
    default:
      return I18N["terminal.state.error"];
  }
}
