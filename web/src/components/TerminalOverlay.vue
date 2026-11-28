<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, watch } from "vue";
import { Terminal } from "@xterm/xterm";
import { FitAddon } from "@xterm/addon-fit";
import "@xterm/xterm/css/xterm.css";
import { ApiError } from "../api/client";
import { api } from "../api/client";
import {
  closeTerminalUi,
  developer,
  elevate,
  refreshDeveloperStatus,
  requestTicket,
  terminalApiPrefix,
  terminalUi,
} from "../store/terminal";
import { ticketWsUrl } from "../store/events";

// The whole terminal flow lives here: developer gate → kernel choice
// (claude-web only) → one-shot ticket → binary PTY over WebSocket. Detach
// never kills the agent; only "结束终端" (DELETE) does.

type Phase = "gate" | "kernel" | "connecting" | "live" | "failed";

interface KernelEntry {
  id: string;
  label: string;
  available: boolean;
  detail?: string;
}

const state = reactive({
  phase: "gate" as Phase,
  error: null as string | null,
  password: "",
  elevating: false,
  kernels: [] as KernelEntry[],
  kernelDefault: null as string | null,
  note: null as string | null,
});

const termEl = ref<HTMLDivElement | null>(null);
const show = computed(() => terminalUi.open && terminalUi.target !== null);

let term: Terminal | null = null;
let fit: FitAddon | null = null;
let socket: WebSocket | null = null;
let resizeObserver: ResizeObserver | null = null;

watch(show, async (visible) => {
  if (!visible) {
    teardown();
    return;
  }
  state.phase = "gate";
  state.error = null;
  state.note = null;
  await refreshDeveloperStatus();
  await advanceGate();
});

async function advanceGate(): Promise<void> {
  const status = developer.status;
  if (status && !status.webShellEnabled) {
    fail("Web Shell 总开关已关闭（server.yaml 的 web_shell.enabled）。");
    return;
  }
  if (status && !status.https) {
    fail("终端只在 HTTPS 下开放：面板此刻是明文 HTTP。");
    return;
  }
  if (status && !status.devPasswordSet) {
    fail("尚未设置开发者密码。请在面板设置里先配置，再回到这里提权。");
    return;
  }
  if (status && !status.elevated) {
    state.phase = "gate"; // the password form below handles this
    return;
  }
  await chooseKernelAndConnect();
}

async function submitElevation(): Promise<void> {
  state.elevating = true;
  state.error = null;
  const ok = await elevate(state.password);
  state.elevating = false;
  state.password = "";
  if (!ok) {
    state.error = developer.error;
    return;
  }
  await chooseKernelAndConnect();
}

async function chooseKernelAndConnect(): Promise<void> {
  const target = terminalUi.target;
  if (!target) return;
  // Claude Web offers a kernel choice before the terminal; other brands skip
  // it (the endpoint answers 404, which simply means "nothing to choose").
  if (target.kind === "brand" && target.brand === "claude-web") {
    try {
      const body = await api.get<{ kernels: KernelEntry[]; default: string }>(
        `${terminalApiPrefix(target)}/terminals`,
      );
      const available = (body.kernels ?? []).filter((k) => k.available);
      state.kernels = available;
      state.kernelDefault = body.default ?? null;
      if (available.length === 0) {
        fail("两个 Claude Code 内核都不可用：" + (body.kernels ?? []).map((k) => k.detail).join("；"));
        return;
      }
      if (available.length > 1) {
        state.phase = "kernel";
        return;
      }
      await connect(available[0].id);
      return;
    } catch {
      // 404 = no kernel concept; connect with the server default.
    }
  }
  await connect();
}

async function connect(kernel?: string): Promise<void> {
  const target = terminalUi.target;
  if (!target) return;
  state.phase = "connecting";
  state.error = null;
  try {
    const ticket = await requestTicket(target, { kernel });
    if (ticket.mode === "desktop") {
      fail(ticket.hint ?? "面板只提供桌面终端模式。");
      return;
    }
    if (!ticket.ws || !ticket.ticket) {
      fail("面板返回了不带 ticket 的应答，无法附着。");
      return;
    }
    openSocket(ticket.ws);
  } catch (error) {
    if (error instanceof ApiError && error.code === "developer_elevation_required") {
      developer.status = null;
      await refreshDeveloperStatus();
      state.phase = "gate";
      state.error = "提权已过期，请重新输入开发者密码。";
      return;
    }
    fail(error instanceof Error ? error.message : String(error));
  }
}

function openSocket(wsPath: string): void {
  term = new Terminal({
    fontFamily: '"JetBrains Mono", ui-monospace, Menlo, Consolas, monospace',
    fontSize: 13,
    cursorBlink: true,
    theme: {
      background: "#05070a",
      foreground: "#d7dee9",
      cursor: "#3ddad7",
      selectionBackground: "#2a3550",
    },
  });
  fit = new FitAddon();
  term.loadAddon(fit);
  state.phase = "live";
  // The element only exists after the phase flips; mount on next tick.
  requestAnimationFrame(() => {
    if (!termEl.value || !term || !fit) return;
    term.open(termEl.value);
    fit.fit();
    resizeObserver = new ResizeObserver(() => {
      try {
        fit?.fit();
      } catch {
        // A fit during teardown races the dispose; harmless.
      }
    });
    resizeObserver.observe(termEl.value);
    socket = new WebSocket(ticketWsUrl(wsPath));
    socket.binaryType = "arraybuffer";
    socket.onopen = () => {
      sendResize();
    };
    socket.onmessage = (message) => {
      if (typeof message.data === "string") {
        try {
          const frame = JSON.parse(message.data) as Record<string, unknown>;
          if (frame.type === "exit") {
            term?.writeln(
              `\r\n\x1b[90m[进程已退出，code=${String(frame.code ?? "?")}${frame.failedWithoutOutput ? "，且没有输出——多半是终端插件没装好" : ""}]\x1b[0m`,
            );
            socket?.close();
          }
        } catch {
          // Unknown text frames are ignored per the protocol's
          // unknown-field rule.
        }
        return;
      }
      term?.write(new Uint8Array(message.data as ArrayBuffer));
    };
    socket.onclose = () => {
      state.note = "连接已断开（detach）。agent 仍在后台运行，重新打开终端即可接回并回放输出。";
    };
    term.onData((data) => {
      // PTY input travels as binary frames; text frames are reserved for
      // JSON control messages (resize).
      if (socket?.readyState === WebSocket.OPEN) {
        socket.send(new TextEncoder().encode(data));
      }
    });
    term.onResize(({ cols, rows }) => {
      if (socket?.readyState === WebSocket.OPEN) {
        socket.send(JSON.stringify({ type: "resize", cols, rows }));
      }
    });
  });
}

function sendResize(): void {
  if (!term || socket?.readyState !== WebSocket.OPEN) return;
  socket.send(JSON.stringify({ type: "resize", cols: term.cols, rows: term.rows }));
}

function fail(message: string): void {
  state.phase = "failed";
  state.error = message;
}

function teardown(): void {
  resizeObserver?.disconnect();
  resizeObserver = null;
  socket?.close();
  socket = null;
  term?.dispose();
  term = null;
  fit = null;
}

function detach(): void {
  closeTerminalUi();
}

onBeforeUnmount(teardown);

const targetLabel = computed(() => terminalUi.target?.label ?? "");
</script>

<template>
  <div v-if="show" class="term-backdrop" @click.self="detach">
    <div class="term-window">
      <div class="term-titlebar">
        <div class="lights"><i class="close" @click="detach" /><i /><i /></div>
        <div class="term-title">终端 · {{ targetLabel }}</div>
        <button class="ghost-btn" @click="detach">断开（不杀进程）</button>
      </div>

      <div v-if="state.phase === 'gate'" class="modal" style="margin: auto">
        <h3>开发者提权</h3>
        <p style="color: var(--ink-dim); font-size: 13px; margin: 0 0 14px">
          终端动作需要开发者密码提权（30 分钟滑动窗口）。密码经一次性加密信封提交，不落明文。
        </p>
        <div class="field">
          <label>开发者密码</label>
          <input
            v-model="state.password"
            class="input"
            type="password"
            autocomplete="off"
            placeholder="developer password"
            @keyup.enter="submitElevation"
          />
        </div>
        <div class="form-error">{{ state.error }}</div>
        <div class="modal-actions">
          <button class="btn" @click="detach">取消</button>
          <button class="btn primary" :disabled="state.elevating || !state.password" @click="submitElevation">
            提权并继续
          </button>
        </div>
      </div>

      <div v-else-if="state.phase === 'kernel'" class="modal" style="margin: auto">
        <h3>选择 Claude Code 内核</h3>
        <div class="field" v-for="k in state.kernels" :key="k.id">
          <button class="btn" @click="connect(k.id)">
            {{ k.label }}
            <span v-if="k.id === state.kernelDefault" style="color: var(--accent)">（推荐）</span>
          </button>
          <label v-if="k.detail">{{ k.detail }}</label>
        </div>
      </div>

      <div v-else-if="state.phase === 'connecting'" class="empty" style="margin: auto">
        正在申请一次性 ticket…
      </div>

      <div v-else-if="state.phase === 'failed'" class="modal" style="margin: auto">
        <h3>无法打开终端</h3>
        <div class="form-error" style="white-space: pre-wrap">{{ state.error }}</div>
        <div class="modal-actions">
          <button class="btn" @click="detach">关闭</button>
          <button class="btn primary" @click="chooseKernelAndConnect">重试</button>
        </div>
      </div>

      <div v-show="state.phase === 'live'" ref="termEl" class="term-body" />
      <div v-if="state.note && state.phase === 'live'" class="term-note">{{ state.note }}</div>
    </div>
  </div>
</template>
