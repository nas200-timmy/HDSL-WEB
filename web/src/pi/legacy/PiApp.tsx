import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { withBase } from "../../base";
import { instanceIdFromPath, piApi, PiApiError } from "./api";
import { Markdown } from "./Markdown";
import { SettingsDialog, type SettingsTab } from "./SettingsDialog";
import type {
  PiBootstrap,
  PiCommandInfo,
  PiContentBlock,
  PiEvent,
  PiExtensionRequest,
  PiImage,
  PiMessage,
  PiModel,
  PiSession,
  PiState,
  PiStats,
  PiToolRun,
} from "./types";

type SendMode = "prompt" | "steer" | "follow_up";

interface Toast {
  id: number;
  kind: "info" | "error" | "ok";
  text: string;
}

interface BuiltinCommand {
  name: string;
  description: string;
  insertOnly?: boolean;
  run: (args: string) => void | Promise<void>;
}

export default function PiApp() {
  const instanceId = instanceIdFromPath();
  const [boot, setBoot] = useState<PiBootstrap | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [ready, setReady] = useState(false);

  const [messages, setMessages] = useState<PiMessage[]>([]);
  const [state, setState] = useState<PiState | null>(null);
  const [models, setModels] = useState<PiModel[]>([]);
  const [levels, setLevels] = useState<string[]>([]);
  const [commands, setCommands] = useState<PiCommandInfo[]>([]);
  const [sessions, setSessions] = useState<PiSession[]>([]);
  const [stats, setStats] = useState<PiStats | null>(null);
  const [defaultModel, setDefaultModel] = useState<{ provider?: string; model?: string }>({});

  const [draft, setDraft] = useState({ text: "", thinking: "" });
  const [streaming, setStreaming] = useState(false);
  const [tools, setTools] = useState<Map<string, PiToolRun>>(new Map());
  const [queue, setQueue] = useState({ steering: 0, followUp: 0 });
  const [statusLine, setStatusLine] = useState<Record<string, string>>({});
  const [connected, setConnected] = useState(true);

  const [input, setInput] = useState("");
  const [images, setImages] = useState<PiImage[]>([]);
  const [sending, setSending] = useState(false);
  const [settingsOpen, setSettingsOpen] = useState(false);
  const [settingsTab, setSettingsTab] = useState<SettingsTab>("general");
  const [modelPickerOpen, setModelPickerOpen] = useState(false);
  const [thinkingPickerOpen, setThinkingPickerOpen] = useState(false);
  const [paletteOpen, setPaletteOpen] = useState(false);
  const [paletteQuery, setPaletteQuery] = useState("");
  // 桌面保留会话栏；手机上它是覆盖式抽屉，默认展开会盖住聊天区。
  const [sidebarOpen, setSidebarOpen] = useState(
    () => typeof window === "undefined" || !window.matchMedia("(max-width: 860px)").matches,
  );
  // 右侧“运行信息”是诊断抽屉，不是聊天页的常驻栏。默认收起，
  // 只有明确打开过（值为 "1"）的浏览器才恢复成展开。
  const [inspectorOpen, setInspectorOpen] = useState(
    () => localStorage.getItem("hdsl.pi.inspector") === "1",
  );
  const [search, setSearch] = useState("");
  const [dialog, setDialog] = useState<PiExtensionRequest | null>(null);
  const [incomingDialogs, setIncomingDialogs] = useState<PiExtensionRequest[]>([]);
  const [dialogValue, setDialogValue] = useState("");
  const [toasts, setToasts] = useState<Toast[]>([]);
  const [activeSession, setActiveSession] = useState<string | null>(null);

  const composerRef = useRef<HTMLTextAreaElement | null>(null);
  const bottomRef = useRef<HTMLDivElement | null>(null);
  const refreshRef = useRef<() => void>(() => {});
  const builtinsRef = useRef<BuiltinCommand[]>([]);
  const toastId = useRef(1);

  const notify = useCallback((kind: Toast["kind"], text: string) => {
    const id = toastId.current++;
    setToasts((prev) => [...prev, { id, kind, text }]);
    window.setTimeout(() => setToasts((prev) => prev.filter((toast) => toast.id !== id)), 4200);
  }, []);

  const applyBoot = useCallback((next: PiBootstrap) => {
    setBoot(next);
    setMessages(next.messages?.messages ?? []);
    setModels(next.models?.models ?? []);
    setLevels(next.thinkingLevels?.levels ?? []);
    setCommands(next.commands?.commands ?? []);
    setState(next.state);
    setStats(next.stats);
    setSessions(next.sessions);
    setDefaultModel(next.default ?? {});
    setStreaming(next.state?.isStreaming ?? false);
    setActiveSession(next.state?.sessionFile ?? null);
    setDraft({ text: "", thinking: "" });
    setTools(new Map());
    setConnected(true);
    setError(null);
  }, []);

  const refresh = useCallback(async () => {
    if (!instanceId) return;
    try {
      applyBoot(await piApi.bootstrap(instanceId));
    } catch (e) {
      notify("error", messageOf(e));
    }
  }, [applyBoot, instanceId, notify]);
  refreshRef.current = () => void refresh();

  const refreshMeta = useCallback(async () => {
    if (!instanceId) return;
    try {
      const [stateResponse, statsResponse, messagesResponse] = await Promise.all([
        piApi.command<PiState>(instanceId, { type: "get_state" }),
        piApi.command<PiStats>(instanceId, { type: "get_session_stats" }),
        piApi.command<{ messages?: PiMessage[] }>(instanceId, { type: "get_messages" }),
      ]);
      if (stateResponse.success && stateResponse.data) setState(stateResponse.data);
      if (statsResponse.success && statsResponse.data) setStats(statsResponse.data);
      if (messagesResponse.success && messagesResponse.data?.messages) {
        setMessages(messagesResponse.data.messages);
      }
    } catch {
      // A concurrent stop is not worth a toast; the status event says it.
    }
  }, [instanceId]);

  useEffect(() => {
    if (!instanceId) {
      setError("地址里没有实例 id：请从面板的实例卡片打开。");
      setLoading(false);
      return;
    }
    let alive = true;
    piApi
      .bootstrap(instanceId)
      .then(async (next) => {
        if (!alive) return;
        applyBoot(next);
        setReady(true);
        // Like the TUI's resume: an empty agent with history opens the newest
        // session instead of a blank page. A process another tab is already
        // using has messages, so this does not steal it.
        if ((next.state?.messageCount ?? 0) === 0 && next.sessions.length > 0) {
          const newest = next.sessions[0];
          if (newest.path !== next.state?.sessionFile) {
            const switched = await piApi.command<{ cancelled?: boolean }>(instanceId, {
              type: "switch_session",
              sessionPath: newest.path,
            }).catch(() => null);
            if (alive && switched?.success && !switched.data?.cancelled) {
              applyBoot(await piApi.bootstrap(instanceId));
            }
          }
        }
      })
      .catch((e) => {
        if (alive) setError(messageOf(e));
      })
      .finally(() => {
        if (alive) setLoading(false);
      });
    return () => {
      alive = false;
    };
  }, [applyBoot, instanceId]);

  // Events. RPC's `message_update` is delta-only; the authoritative messages
  // arrive in `message_end` and on every reconnect we refetch, so a missed
  // event cannot leave the transcript wrong.
  useEffect(() => {
    if (!instanceId || !ready) return;
    const source = new EventSource(piApi.eventsUrl(instanceId));
    source.onopen = () => {
      setConnected(true);
      refreshRef.current();
    };
    source.onerror = () => setConnected(false);
    source.onmessage = (raw) => {
      let event: PiEvent;
      try {
        event = JSON.parse(raw.data) as PiEvent;
      } catch {
        return;
      }
      dispatch(event);
    };

    const dispatch = (event: PiEvent) => {
      switch (event.type) {
        case "agent_start": {
          setStreaming(true);
          break;
        }
        case "message_start": {
          const message = event.message as PiMessage | undefined;
          if (message?.role === "assistant") {
            setStreaming(true);
            setDraft({ text: "", thinking: "" });
          }
          break;
        }
        case "message_update": {
          const update = event.assistantMessageEvent as Record<string, unknown> | undefined;
          if (!update) break;
          const type = String(update.type ?? "");
          if (type === "text_delta") {
            setDraft((prev) => ({ ...prev, text: prev.text + String(update.delta ?? "") }));
          } else if (type === "thinking_delta") {
            setDraft((prev) => ({ ...prev, thinking: prev.thinking + String(update.delta ?? "") }));
          } else if (type === "text_end") {
            setDraft((prev) => ({ ...prev, text: String(update.content ?? prev.text) }));
          } else if (type === "thinking_end") {
            setDraft((prev) => ({ ...prev, thinking: String(update.content ?? prev.thinking) }));
          }
          break;
        }
        case "message_end": {
          const message = event.message as PiMessage | undefined;
          if (!message) break;
          if (message.role === "assistant") {
            setStreaming(false);
            setDraft({ text: "", thinking: "" });
          }
          setMessages((prev) => appendMessage(prev, message));
          break;
        }
        case "tool_execution_start": {
          const id = String(event.toolCallId ?? "");
          if (!id) break;
          setTools((prev) => {
            const next = new Map(prev);
            next.set(id, {
              id,
              name: String(event.toolName ?? "tool"),
              args: (event.args as Record<string, unknown>) ?? {},
              status: "running",
              output: "",
              done: false,
            });
            return next;
          });
          break;
        }
        case "tool_execution_update": {
          const id = String(event.toolCallId ?? "");
          const text = toolText(event.partialResult);
          if (!id) break;
          setTools((prev) => {
            const run = prev.get(id);
            if (!run) return prev;
            const next = new Map(prev);
            next.set(id, { ...run, output: text });
            return next;
          });
          break;
        }
        case "tool_execution_end": {
          const id = String(event.toolCallId ?? "");
          if (!id) break;
          setTools((prev) => {
            const run = prev.get(id);
            if (!run) return prev;
            const next = new Map(prev);
            next.set(id, {
              ...run,
              status: event.isError ? "error" : "ok",
              output: toolText(event.result) || run.output,
              done: true,
            });
            return next;
          });
          break;
        }
        case "agent_settled": {
          setStreaming(false);
          setDraft({ text: "", thinking: "" });
          void refreshMeta();
          break;
        }
        case "queue_update": {
          setQueue({
            steering: Array.isArray(event.steering) ? event.steering.length : 0,
            followUp: Array.isArray(event.followUp) ? event.followUp.length : 0,
          });
          break;
        }
        case "thinking_level_changed": {
          setState((prev) => (prev ? { ...prev, thinkingLevel: String(event.level ?? "") } : prev));
          break;
        }
        case "session_info_changed": {
          setState((prev) => (prev ? { ...prev, sessionName: event.name as string | undefined } : prev));
          void piApi.sessions(instanceId).then(setSessions).catch(() => {});
          break;
        }
        case "compaction_start": {
          setState((prev) => (prev ? { ...prev, isCompacting: true } : prev));
          break;
        }
        case "compaction_end": {
          setState((prev) => (prev ? { ...prev, isCompacting: false } : prev));
          const error = event.errorMessage;
          if (typeof error === "string" && error) {
            notify("error", `上下文压缩失败：${error}`);
          }
          break;
        }
        case "auto_retry_start": {
          setStatusLine((prev) => ({
            ...prev,
            retry: `重试 ${String(event.attempt ?? "?")}/${String(event.maxAttempts ?? "?")}…`,
          }));
          break;
        }
        case "auto_retry_end": {
          setStatusLine((prev) => {
            const next = { ...prev };
            delete next.retry;
            if (event.success === false && typeof event.finalError === "string") {
              notify("error", `重试失败：${event.finalError}`);
            }
            return next;
          });
          break;
        }
        case "extension_error": {
          notify("error", `扩展出错（${String(event.extensionPath ?? "unknown")}）：${String(event.error ?? "")}`);
          break;
        }
        case "extension_ui_request": {
          handleExtension(event as unknown as PiExtensionRequest);
          break;
        }
        case "native_status": {
          const status = String(event.status ?? "");
          setConnected(status === "running");
          if (status === "exited") {
            setStreaming(false);
            notify("error", "Pi 进程已退出，可以点「重新注入」恢复。");
          }
          break;
        }
        case "native_refresh": {
          refreshRef.current();
          break;
        }
        default:
          break;
      }
    };

    const handleExtension = (request: PiExtensionRequest) => {
      if (request.method === "notify") {
        notify(request.notifyType === "error" ? "error" : "info", request.message ?? request.title ?? "");
        return;
      }
      if (request.method === "setStatus") {
        const key = request.statusKey ?? "default";
        setStatusLine((prev) => ({ ...prev, [key]: request.statusText ?? "" }));
        return;
      }
      if (!["select", "confirm", "input", "editor"].includes(request.method)) {
        return;
      }
      setIncomingDialogs((prev) => [...prev, request]);
    };

    return () => source.close();
  }, [instanceId, notify, ready, refreshMeta]);

  useEffect(() => {
    if (dialog !== null || incomingDialogs.length === 0) return;
    const [next, ...rest] = incomingDialogs;
    setIncomingDialogs(rest);
    setDialog(next);
    setDialogValue(next.prefill ?? next.options?.[0] ?? "");
  }, [dialog, incomingDialogs]);

  const closeDialog = useCallback((payload: Record<string, unknown>) => {
    const current = dialog;
    setDialog(null);
    if (current && instanceId) {
      void piApi.command(instanceId, {
        type: "extension_ui_response",
        id: current.id,
        ...payload,
      }).catch((e) => notify("error", messageOf(e)));
    }
  }, [dialog, instanceId, notify]);

  // Autoscroll while the user is near the bottom.
  useEffect(() => {
    const node = bottomRef.current;
    if (!node) return;
    const distance = node.getBoundingClientRect().bottom - window.innerHeight;
    if (distance < 160) node.scrollIntoView({ block: "end" });
  }, [messages, draft.text, draft.thinking]);

  // Keyboard: the panel's own pages use Ctrl+K for search; here it is the
  // command palette, which is the desktop convention this page follows.
  useEffect(() => {
    const onKey = (event: KeyboardEvent) => {
      const meta = event.ctrlKey || event.metaKey;
      if (meta && event.key.toLowerCase() === "k") {
        event.preventDefault();
        setPaletteOpen((value) => !value);
      } else if (meta && event.key === ",") {
        event.preventDefault();
        setSettingsOpen(true);
      } else if (meta && event.key.toLowerCase() === "l") {
        event.preventDefault();
        composerRef.current?.focus();
      } else if (event.key === "Escape") {
        setPaletteOpen(false);
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, []);

  const currentModel = state?.model;

  const filteredSessions = useMemo(() => {
    const term = search.trim().toLowerCase();
    if (!term) return sessions;
    return sessions.filter((session) =>
      session.name.toLowerCase().includes(term) || session.cwd.toLowerCase().includes(term));
  }, [search, sessions]);

  const send = async (mode: SendMode) => {
    const text = input.trim();
    if (!text || !instanceId || sending) return;
    if (text.startsWith("/")) {
      const match = /^\/([a-zA-Z0-9:_-]+)(?:\s+([\s\S]*))?$/.exec(text);
      if (match) {
        const command = builtinsRef.current.find((item) => item.name === match[1]);
        if (command) {
          setInput("");
          setImages([]);
          try {
            await command.run((match[2] ?? "").trim());
          } catch (e) {
            notify("error", messageOf(e));
          }
          return;
        }
      }
    }
    setSending(true);
    try {
      const body: Record<string, unknown> = { type: mode, message: text };
      if (images.length > 0) {
        body.images = images;
      }
      const response = await piApi.command(instanceId, body);
      if (!response.success) throw new Error(response.error ?? "发送失败");
      setInput("");
      setImages([]);
      if (mode === "prompt") setStreaming(true);
    } catch (e) {
      notify("error", messageOf(e));
    } finally {
      setSending(false);
    }
  };

  const abort = async () => {
    if (!instanceId) return;
    try {
      await piApi.command(instanceId, { type: "abort" });
    } catch (e) {
      notify("error", messageOf(e));
    }
  };

  const closeSidebarOnNarrow = () => {
    if (window.matchMedia("(max-width: 860px)").matches) {
      setSidebarOpen(false);
    }
  };

  const newSession = async () => {
    if (!instanceId) return;
    try {
      const response = await piApi.command<{ cancelled?: boolean }>(instanceId, { type: "new_session" });
      if (response.success && response.data?.cancelled) {
        notify("info", "扩展取消了新建会话。");
        return;
      }
      setMessages([]);
      setDraft({ text: "", thinking: "" });
      setTools(new Map());
      setActiveSession(null);
      await refresh();
      composerRef.current?.focus();
      closeSidebarOnNarrow();
    } catch (e) {
      notify("error", messageOf(e));
    }
  };

  const switchSession = async (session: PiSession) => {
    if (!instanceId) return;
    try {
      const response = await piApi.command<{ cancelled?: boolean }>(instanceId, {
        type: "switch_session",
        sessionPath: session.path,
      });
      if (response.success && response.data?.cancelled) {
        notify("info", "扩展取消了会话切换。");
        return;
      }
      setActiveSession(session.path);
      await refresh();
      closeSidebarOnNarrow();
    } catch (e) {
      notify("error", messageOf(e));
    }
  };

  const removeSession = async (session: PiSession) => {
    if (!instanceId) return;
    if (!window.confirm(`删除会话「${session.name}」？此操作不可恢复。`)) return;
    try {
      const result = await piApi.deleteSession(instanceId, session.path);
      setSessions(result.sessions);
      if (result.active || session.path === activeSession) {
        setMessages([]);
        setDraft({ text: "", thinking: "" });
        setTools(new Map());
        setActiveSession(null);
        await refresh();
      }
      notify("ok", "会话已删除。");
    } catch (e) {
      notify("error", messageOf(e));
    }
  };

  const changeModel = async (value: string) => {
    if (!instanceId || !value) return;
    const split = value.indexOf("::");
    const provider = value.slice(0, split);
    const modelId = value.slice(split + 2);
    try {
      const response = await piApi.command<PiModel & { model?: PiModel }>(instanceId, {
        type: "set_model",
        provider,
        modelId,
      });
      if (!response.success) throw new Error(response.error ?? "切换模型失败");
      const model = response.data?.model ?? response.data;
      if (model?.id) {
        setState((prev) => (prev ? { ...prev, model } : prev));
      }
      await refreshMeta();
    } catch (e) {
      notify("error", messageOf(e));
    }
  };

  const changeThinking = async (level: string) => {
    if (!instanceId) return;
    try {
      await piApi.command(instanceId, { type: "set_thinking_level", level });
      setState((prev) => (prev ? { ...prev, thinkingLevel: level } : prev));
    } catch (e) {
      notify("error", messageOf(e));
    }
  };

  const setDefault = async (provider: string, modelId: string) => {
    if (!instanceId) return;
    try {
      setDefaultModel(await piApi.defaultModel(instanceId, provider, modelId));
      notify("ok", "已设为默认模型。");
    } catch (e) {
      notify("error", messageOf(e));
    }
  };

  /// Applies a restarted agent and returns to the conversation the person was
  /// reading. A fresh RPC process always starts an empty session.
  const applyRestart = async (next: PiBootstrap) => {
    if (!instanceId) return;
    const previous = activeSession;
    applyBoot(next);
    if ((next.state?.messageCount ?? 0) === 0) {
      const target = next.sessions.find((session) => session.path === previous)
        ?? next.sessions[0];
      if (target && target.path !== next.state?.sessionFile) {
        const switched = await piApi.command<{ cancelled?: boolean }>(instanceId, {
          type: "switch_session",
          sessionPath: target.path,
        }).catch(() => null);
        if (switched?.success && !switched.data?.cancelled) {
          applyBoot(await piApi.bootstrap(instanceId));
        }
      }
    }
  };

  const restart = async () => {
    if (!instanceId) return;
    try {
      await applyRestart(await piApi.restart(instanceId));
      notify("ok", "Pi 已重启并重新注入账户。");
    } catch (e) {
      notify("error", messageOf(e));
    }
  };

  const saveProviderKey = async (provider: string, key: string) => {
    if (!instanceId) return;
    try {
      await applyRestart(await piApi.setProviderKey(instanceId, provider, key));
      notify("ok", `已保存 ${provider} 的密钥，模型已刷新。`);
    } catch (e) {
      notify("error", messageOf(e));
    }
  };

  const removeProviderKey = async (provider: string) => {
    if (!instanceId) return;
    try {
      await applyRestart(await piApi.removeProvider(instanceId, provider));
      notify("ok", `已移除 ${provider} 的凭据。`);
    } catch (e) {
      notify("error", messageOf(e));
    }
  };

  const addCustomProvider = async (body: Record<string, unknown>) => {
    if (!instanceId) return;
    try {
      await applyRestart(await piApi.addCustomProvider(instanceId, body));
      notify("ok", "已写入 models.json 并重启。");
    } catch (e) {
      notify("error", messageOf(e));
    }
  };

  const changeWorkspace = async (path: string) => {
    if (!instanceId) return;
    try {
      applyBoot(await piApi.setWorkspace(instanceId, path));
      notify("ok", "默认工作区已保存，新会话会使用它。");
    } catch (e) {
      notify("error", messageOf(e));
    }
  };

  const builtinCommands: BuiltinCommand[] = [
    { name: "new", description: "新建会话", run: () => newSession() },
    { name: "resume", description: "在左栏选择会话", run: () => setSidebarOpen(true) },
    { name: "tree", description: "打开会话列表", run: () => setSidebarOpen(true) },
    { name: "name", description: "设置会话名称", insertOnly: true, run: async (args) => {
      if (!args) {
        notify("info", `当前会话：${state?.sessionName || "未命名"}`);
        return;
      }
      await piApi.command(instanceId ?? "", { type: "set_session_name", name: args });
      await refreshMeta();
    } },
    { name: "compact", description: "压缩上下文（可带说明）", insertOnly: true, run: async (args) => {
      const response = await piApi.command(instanceId ?? "", {
        type: "compact",
        ...(args ? { customInstructions: args } : {}),
      });
      if (!response.success) throw new Error(response.error ?? "压缩失败");
      notify("ok", "上下文已压缩。");
      await refreshMeta();
    } },
    { name: "clone", description: "复制当前分支到新会话", run: async () => {
      const response = await piApi.command<{ cancelled?: boolean }>(instanceId ?? "", { type: "clone" });
      if (response.success && !response.data?.cancelled) {
        applyBoot(await piApi.bootstrap(instanceId ?? ""));
        notify("ok", "已复制当前会话。");
      }
    } },
    { name: "fork", description: "从最近一条用户消息创建分支", run: async () => {
      const entries = await piApi.command<{ entries?: Array<Record<string, unknown>> }>(
        instanceId ?? "", { type: "get_entries" });
      const list = entries.data?.entries ?? [];
      const lastUser = [...list].reverse().find((entry) => {
        const message = entry.message as { role?: string } | undefined;
        return entry.type === "message" && message?.role === "user";
      });
      if (!lastUser || typeof lastUser.id !== "string") {
        notify("info", "还没有可 fork 的用户消息。");
        return;
      }
      const response = await piApi.command<{ cancelled?: boolean }>(instanceId ?? "", {
        type: "fork", entryId: lastUser.id,
      });
      if (response.success && !response.data?.cancelled) {
        applyBoot(await piApi.bootstrap(instanceId ?? ""));
        notify("ok", "已创建分支会话。");
      }
    } },
    { name: "copy", description: "复制最后一条回复", run: async () => {
      const response = await piApi.command<{ text?: string }>(instanceId ?? "",
        { type: "get_last_assistant_text" });
      const text = response.data?.text ?? "";
      if (!text) {
        notify("info", "没有可复制的回复。");
        return;
      }
      await navigator.clipboard.writeText(text);
      notify("ok", "已复制最后一条回复。");
    } },
    { name: "undo", description: "撤回上一条用户消息", run: async () => {
      const response = await piApi.command<{ disposition?: string }>(instanceId ?? "",
        { type: "prompt", message: "/undo" });
      if (!response.success || response.data?.disposition !== "handled") {
        notify("info", "当前 Pi 实例没有加载 /undo 扩展，无法撤回。");
        return;
      }
      await refresh();
    } },
    { name: "delete", description: "删除当前会话", run: async () => {
      const current = sessions.find((session) => session.path === activeSession);
      if (!current) {
        notify("info", "当前还没有可删除的会话。");
        return;
      }
      await removeSession(current);
    } },
    { name: "export", description: "导出当前会话 HTML", run: () => exportSession() },
    { name: "session", description: "查看会话统计", run: () => {
      const usage = stats?.contextUsage;
      notify("info", `会话 ${state?.sessionName || "未命名"} · ${messages.length} 条消息`
        + (usage?.percent != null ? ` · 上下文 ${Math.round(usage.percent)}%` : ""));
    } },
    { name: "model", description: "选择模型", run: async (args) => {
      if (!args) {
        setModelPickerOpen(true);
        return;
      }
      const value = args.trim();
      const target = models.find((model) =>
        `${model.provider}/${model.id}` === value || model.id === value || model.name === value);
      if (!target) {
        notify("error", `没有找到模型 ${value}`);
        setModelPickerOpen(true);
        return;
      }
      await changeModel(`${target.provider}::${target.id}`);
    } },
    { name: "thinking", description: "设置思考档位", run: async (args) => {
      if (!args) {
        setThinkingPickerOpen(true);
        return;
      }
      const value = args.trim();
      if (!levels.includes(value)) {
        notify("error", `当前模型没有 ${value} 档；可用：${levels.join(" / ") || "off"}`);
        setThinkingPickerOpen(true);
        return;
      }
      await changeThinking(value);
    } },
    { name: "settings", description: "打开设置", run: () => { setSettingsTab("general"); setSettingsOpen(true); } },
    { name: "hotkeys", description: "查看快捷键", run: () => { setSettingsTab("shortcuts"); setSettingsOpen(true); } },
    { name: "login", description: "配置 Pi 供应商密钥", run: () => { setSettingsTab("models"); setSettingsOpen(true); } },
    { name: "logout", description: "管理 Pi 供应商凭据", run: () => { setSettingsTab("models"); setSettingsOpen(true); } },
    { name: "quit", description: "停止 Pi 进程", run: () => stopAgent() },
    { name: "reload", description: "重启 Pi 进程（重载扩展与设置）", run: () => restart() },
    { name: "bash", description: "在当前工作区执行命令", insertOnly: true, run: async (args) => {
      if (!args) {
        notify("info", "用法：/bash <命令>");
        return;
      }
      const response = await piApi.command<{ output?: string; exitCode?: number }>(
        instanceId ?? "", { type: "bash", command: args });
      if (!response.success) throw new Error(response.error ?? "命令执行失败");
      const data = response.data ?? {};
      setMessages((prev) => [...prev, {
        role: "bashExecution",
        command: args,
        output: data.output ?? "",
        exitCode: data.exitCode,
        timestamp: Date.now(),
      }]);
    } },
    { name: "help", description: "打开命令面板", run: () => setPaletteOpen(true) },
  ];
  builtinsRef.current = builtinCommands;

  const chooseCommand = (name: string) => {
    const command = builtinCommands.find((item) => item.name === name);
    if (command && !command.insertOnly) {
      setInput("");
      void Promise.resolve(command.run("")).catch((e) => notify("error", messageOf(e)));
      return;
    }
    setInput(`/${name} `);
    composerRef.current?.focus();
  };

  const exportSession = async () => {
    if (!instanceId) return;
    try {
      const response = await piApi.command<{ path?: string }>(instanceId, { type: "export_html" });
      if (!response.success) throw new Error(response.error ?? "导出失败");
      notify("ok", `已导出：${response.data?.path ?? "Pi 会话目录"}`);
    } catch (e) {
      notify("error", messageOf(e));
    }
  };

  const stopAgent = async () => {
    if (!instanceId) return;
    try {
      await piApi.stop(instanceId);
      setConnected(false);
      notify("info", "Pi 进程已停止。");
    } catch (e) {
      notify("error", messageOf(e));
    }
  };

  const legacyUrl = withBase(`/i/${instanceId ?? ""}/`);
  const openLegacy = () => window.open(legacyUrl, "_blank", "noopener");
  const openPanel = () => {
    window.location.href = withBase("/");
  };
  const openAccounts = () => {
    window.location.href = withBase("/accounts");
  };

  const paletteActions = [
    { id: "new", label: "新建会话", run: () => void newSession() },
    { id: "settings", label: "打开设置", run: () => { setSettingsTab("general"); setSettingsOpen(true); } },
    { id: "models", label: "切换模型", run: () => setModelPickerOpen(true) },
    { id: "restart", label: "重新注入并重启 Pi", run: () => void restart() },
    { id: "legacy", label: "打开旧版网页", run: openLegacy },
    { id: "panel", label: "回到面板", run: openPanel },
    ...builtinCommands.map((command) => ({
      id: `cmd-${command.name}`,
      label: `/${command.name} · ${command.description}`,
      run: () => {
        if (command.insertOnly) {
          setInput(`/${command.name} `);
          composerRef.current?.focus();
        } else {
          void Promise.resolve(command.run("")).catch((e) => notify("error", messageOf(e)));
        }
      },
    })),
  ].filter((action) => {
    const term = paletteQuery.trim().toLowerCase();
    return !term || action.label.toLowerCase().includes(term);
  });

  if (loading) {
    return (
      <div className="pi-boot">
        <div className="pi-spinner" />
        <p>正在启动 Pi…</p>
      </div>
    );
  }

  if (error || !boot) {
    return (
      <div className="pi-boot">
        <div className="pi-error-card">
          <h1>打不开这个 Pi 实例</h1>
          <p>{error ?? "实例不存在。"}</p>
          <div className="pi-actions">
            <button type="button" className="pi-btn" onClick={() => window.location.reload()}>重试</button>
            <button type="button" className="pi-btn subtle" onClick={() => {
              window.location.href = withBase("/instances?view=brands");
            }}>回到品牌实例</button>
          </div>
        </div>
      </div>
    );
  }

  const noModel = models.length === 0 || !currentModel || currentModel.id === "unknown";
  const hasMessages = messages.some((message) => message.role !== "system");

  return (
    <div className="pi-app">
      <header className="pi-topbar">
        <button
          type="button"
          className="pi-icon-btn pi-sidebar-toggle"
          aria-label="会话列表"
          onClick={() => setSidebarOpen((value) => !value)}
        >
          ☰
        </button>
        <div className="pi-brand">
          <span className="pi-brand-mark">π</span>
          <div>
            <div className="pi-brand-name">{boot.instance.name}</div>
            <div className="pi-brand-meta">Pi {boot.sdkVersion || boot.instance.version}</div>
          </div>
        </div>
        <div className="pi-topbar-spacer" />
        <span className={`pi-connection ${connected ? "on" : "off"}`} title={connected ? "已连接" : "未连接"} />
        <button
          type="button"
          className="pi-select pi-model-select"
          onClick={() => setModelPickerOpen(true)}
          title="切换模型（/model）"
        >
          {currentModel ? (currentModel.name || currentModel.id) : "选择模型"}
        </button>
        <button
          type="button"
          className="pi-select pi-thinking-select"
          onClick={() => setThinkingPickerOpen(true)}
          title="思考档位（/thinking）"
        >
          {state?.thinkingLevel ?? "off"}
        </button>
        <button
          type="button"
          className={`pi-icon-btn pi-inspector-toggle${inspectorOpen ? " active" : ""}`}
          title="运行信息"
          aria-label="运行信息"
          aria-pressed={inspectorOpen}
          onClick={() => {
            setInspectorOpen((value) => {
              localStorage.setItem("hdsl.pi.inspector", value ? "0" : "1");
              return !value;
            });
          }}
        >
          ▤
        </button>
        <button type="button" className="pi-icon-btn" title="命令面板（Ctrl/Cmd+K）" onClick={() => setPaletteOpen(true)}>
          ⌘K
        </button>
        <button type="button" className="pi-icon-btn" title="设置（Ctrl/Cmd+,）" onClick={() => {
          setSettingsTab("general");
          setSettingsOpen(true);
        }}>
          ⚙
        </button>
        <button type="button" className="pi-btn subtle pi-back" onClick={openPanel}>面板</button>
      </header>

      <div className={`pi-main${sidebarOpen ? "" : " collapsed"}${inspectorOpen ? " with-inspector" : ""}`}>
        <aside className="pi-sidebar">
          <div className="pi-sidebar-head">
            <span>会话</span>
            <button type="button" className="pi-btn small" onClick={() => void newSession()}>新建</button>
          </div>
          <input
            className="pi-search"
            placeholder="搜索会话…"
            value={search}
            onChange={(event) => setSearch(event.target.value)}
          />
          <div className="pi-session-list">
            {filteredSessions.length === 0 ? (
              <div className="pi-sidebar-empty">{search ? "没有匹配的会话" : "还没有会话"}</div>
            ) : (
              filteredSessions.map((session) => (
                <div
                  key={session.path}
                  className={`pi-session${activeSession === session.path ? " active" : ""}`}
                >
                  <button
                    type="button"
                    className="pi-session-open"
                    onClick={() => void switchSession(session)}
                    title={session.cwd}
                  >
                    <span className="pi-session-name">{session.name}</span>
                    <span className="pi-session-time">{relativeTime(session.updatedAt)}</span>
                  </button>
                  <button
                    type="button"
                    className="pi-session-del"
                    title="删除会话"
                    aria-label="删除会话"
                    onClick={(event) => {
                      event.stopPropagation();
                      void removeSession(session);
                    }}
                  >
                    ×
                  </button>
                </div>
              ))
            )}
          </div>
          <div className="pi-sidebar-foot">
            {boot.account ? (
              <span title={`${boot.account.vendor} · ${boot.account.model || "未设模型"}`}>
                账户：{boot.account.label}
              </span>
            ) : (
              <span>未绑定面板账户</span>
            )}
          </div>
        </aside>

        <main className="pi-chat">
          {noModel && (
            <div className="pi-banner warn">
              <div>
                <strong>这个实例还没有可用的模型。</strong>
                <span>绑定账户并填写默认模型后，这里才能开始对话。</span>
              </div>
              <div className="pi-banner-actions">
                <button type="button" className="pi-btn small" onClick={openAccounts}>去账户页</button>
                <button type="button" className="pi-btn small subtle" onClick={() => void restart()}>重新注入</button>
              </div>
            </div>
          )}
          {!connected && (
            <div className="pi-banner">
              <div>
                <strong>Pi 进程没有响应。</strong>
                <span>可能已退出，或被面板停止。</span>
              </div>
              <button type="button" className="pi-btn small" onClick={() => void restart()}>重启 Pi</button>
            </div>
          )}
          <div className="pi-timeline">
            {!hasMessages && !streaming && (
              <div className="pi-welcome">
                <div className="pi-welcome-mark">π</div>
                <h1>开始和 {boot.instance.name} 对话</h1>
                <p>这是面板原生的 Pi 界面。会话、模型和账户都在实例里，TUI 打开的是同一批历史。</p>
                <ol className="pi-checklist">
                  <li className={boot.workspace ? "done" : ""}>
                    <span>工作区</span>
                    <code>{boot.workspace}</code>
                  </li>
                  <li className={currentModel ? "done" : ""}>
                    <span>模型</span>
                    <code>{currentModel ? `${currentModel.provider}/${currentModel.id}` : "未配置"}</code>
                  </li>
                  <li>
                    <span>下一步</span>
                    <span>在下面的输入框里发第一条消息</span>
                  </li>
                </ol>
                <button type="button" className="pi-btn" onClick={() => composerRef.current?.focus()}>
                  开始输入
                </button>
              </div>
            )}

            {messages.map((message, index) => (
              <MessageView key={`${message.role}-${message.timestamp ?? index}-${index}`} message={message} tools={tools} />
            ))}

            {(streaming || draft.text || draft.thinking) && (
              <div className="pi-message assistant">
                <div className="pi-message-role">Pi</div>
                <div className="pi-message-body">
                  {draft.thinking && (
                    <details className="pi-thinking" open>
                      <summary>思考</summary>
                      <Markdown content={draft.thinking} streaming />
                    </details>
                  )}
                  {draft.text ? <Markdown content={draft.text} streaming /> : (
                    <div className="pi-working"><span className="pi-dot" />正在思考…</div>
                  )}
                  <RunningTools tools={tools} messages={messages} />
                </div>
              </div>
            )}

            {!streaming && <div ref={bottomRef} />}
          </div>

          <Composer
            textareaRef={composerRef}
            value={input}
            onChange={setInput}
            images={images}
            onAddImages={(next) => setImages((prev) => [...prev, ...next])}
            onRemoveImage={(index) => setImages((prev) => prev.filter((_, i) => i !== index))}
            onError={(text) => notify("error", text)}
            builtins={builtinCommands.map(({ name, description }) => ({ name, description }))}
            onChooseCommand={chooseCommand}
            onSend={send}
            onAbort={abort}
            streaming={streaming}
            sending={sending}
            disabled={noModel}
            queue={queue}
            commands={commands}
          />
        </main>

        {inspectorOpen && (
          <Inspector
            workspace={boot.workspace}
            state={state}
            stats={stats}
            account={boot.account}
            sessionName={state?.sessionName
              ?? sessions.find((session) => session.path === activeSession)?.name}
            sessionFile={state?.sessionFile}
            sessions={sessions.length}
            tools={tools}
            queue={queue}
            connected={connected}
            streaming={streaming}
            onOpenLegacy={openLegacy}
          />
        )}
      </div>

      <footer className="pi-statusbar">
        <span className="pi-status-item" title={boot.workspace}>{shortPath(boot.workspace)}</span>
        {stats?.contextUsage?.percent != null && (
          <span className="pi-status-item">上下文占用 {Math.round(stats.contextUsage.percent)}%</span>
        )}
        {state?.isCompacting && <span className="pi-status-item warn">压缩中…</span>}
        {queue.followUp + queue.steering > 0 && (
          <span className="pi-status-item">队列 {queue.followUp + queue.steering}</span>
        )}
        {Object.entries(statusLine).map(([key, text]) => (
          text ? <span key={key} className="pi-status-item">{text}</span> : null
        ))}
        <span className="pi-status-spacer" />
        <span className={`pi-status-item ${connected ? "ok" : "bad"}`}>{connected ? "已连接" : "已断开"}</span>
        <span className="pi-status-item muted">Ctrl/Cmd+K 命令 · Ctrl/Cmd+, 设置</span>
      </footer>

      <SettingsDialog
        open={settingsOpen}
        initialTab={settingsTab}
        onClose={() => setSettingsOpen(false)}
        instanceName={boot.instance.name}
        workspace={boot.workspace}
        sdkVersion={boot.sdkVersion}
        version={boot.instance.version}
        account={boot.account}
        models={models}
        levels={levels}
        state={state}
        defaultModel={defaultModel}
        legacyUrl={legacyUrl}
        busy={sending}
        onSetDefault={(provider, modelId) => void setDefault(provider, modelId)}
        onRestart={() => void restart()}
        onStop={() => void stopAgent()}
        onOpenLegacy={openLegacy}
        onOpenPanel={openPanel}
        onExport={() => void exportSession()}
        providers={boot.providers?.providers ?? []}
        workspaceRoot={boot.workspaceRoot ?? boot.workspace}
        workspaceRelative={boot.workspaceRelative ?? ""}
        onSaveProviderKey={(provider, key) => void saveProviderKey(provider, key)}
        onRemoveProvider={(provider) => void removeProviderKey(provider)}
        onAddCustomProvider={(body) => void addCustomProvider(body)}
        onSetWorkspace={(path) => void changeWorkspace(path)}
      />

      <ModelPicker
        open={modelPickerOpen}
        models={models}
        current={currentModel}
        defaultModel={defaultModel}
        onClose={() => setModelPickerOpen(false)}
        onSelect={(model) => {
          setModelPickerOpen(false);
          void changeModel(`${model.provider}::${model.id}`);
        }}
      />

      <ThinkingPicker
        open={thinkingPickerOpen}
        levels={levels}
        current={state?.thinkingLevel}
        onClose={() => setThinkingPickerOpen(false)}
        onSelect={(level) => {
          setThinkingPickerOpen(false);
          void changeThinking(level);
        }}
      />

      {dialog && (
        <ExtensionDialog
          request={dialog}
          value={dialogValue}
          onChange={setDialogValue}
          onRespond={closeDialog}
        />
      )}

      {paletteOpen && (
        <CommandPalette
          query={paletteQuery}
          onQuery={setPaletteQuery}
          actions={paletteActions}
          onClose={() => {
            setPaletteOpen(false);
            setPaletteQuery("");
          }}
        />
      )}

      <div className="pi-toasts">
        {toasts.map((toast) => (
          <div key={toast.id} className={`pi-toast ${toast.kind}`}>{toast.text}</div>
        ))}
      </div>
    </div>
  );
}

/* ------------------------------------------------------------------ chat -- */

const Composer = (() => {
  type Props = {
    textareaRef: { current: HTMLTextAreaElement | null };
    value: string;
    onChange: (value: string) => void;
    images: PiImage[];
    onAddImages: (images: PiImage[]) => void;
    onRemoveImage: (index: number) => void;
    onError: (text: string) => void;
    builtins: { name: string; description: string }[];
    onChooseCommand: (name: string) => void;
    onSend: (mode: SendMode) => void;
    onAbort: () => void;
    streaming: boolean;
    sending: boolean;
    disabled: boolean;
    queue: { steering: number; followUp: number };
    commands: PiCommandInfo[];
  };
  return function ComposerInner({ ...props }: Props) {
    const ref = props.textareaRef;
    const fileRef = useRef<HTMLInputElement | null>(null);
    const [showCommands, setShowCommands] = useState(false);
    const [menuIndex, setMenuIndex] = useState(0);
    const menuRef = useRef<HTMLDivElement | null>(null);
    const activeMenuRef = useRef<HTMLButtonElement | null>(null);
    const term = props.value.split(" ")[0] ?? "";
    const candidates = props.value.startsWith("/")
      ? [
          ...props.builtins,
          ...props.commands.map((command) => ({ name: command.name, description: command.description ?? command.source ?? "" })),
        ].filter((command, index, all) => all.findIndex((item) => item.name === command.name) === index)
      : [];
    const matches = candidates.filter((command) => `/${command.name}`.startsWith(term));
    const activeIndex = Math.min(menuIndex, Math.max(0, matches.length - 1));

    useEffect(() => {
      const node = ref.current;
      if (!node) return;
      node.style.height = "0px";
      node.style.height = `${Math.min(220, node.scrollHeight)}px`;
    }, [props.value]);

    useEffect(() => {
      activeMenuRef.current?.scrollIntoView({ block: "nearest" });
    }, [menuIndex, props.value]);

    const choose = (command: { name: string }, execute: boolean) => {
      if (execute) {
        props.onChooseCommand(command.name);
      } else {
        props.onChange(`/${command.name} `);
        ref.current?.focus();
      }
      setShowCommands(false);
      setMenuIndex(0);
    };

    const addFiles = async (files: FileList | File[]) => {
      const accepted: PiImage[] = [];
      for (const file of Array.from(files)) {
        if (!file.type.startsWith("image/")) continue;
        if (file.size > 5 * 1024 * 1024) {
          props.onError(`${file.name} 超过 5 MB，未添加。`);
          continue;
        }
        try {
          accepted.push(await readImage(file));
        } catch {
          props.onError(`${file.name} 读取失败。`);
        }
      }
      if (accepted.length > 0) props.onAddImages(accepted);
    };

    return (
      <div
        className="pi-composer-wrap"
        onDragOver={(event) => event.preventDefault()}
        onDrop={(event) => {
          event.preventDefault();
          if (event.dataTransfer.files.length > 0) void addFiles(event.dataTransfer.files);
        }}
      >
        {showCommands && matches.length > 0 && (
          <div className="pi-command-menu" ref={menuRef}>
            {matches.map((command, index) => (
              <button
                key={command.name}
                type="button"
                ref={index === activeIndex ? activeMenuRef : undefined}
                className={index === activeIndex ? "active" : ""}
                onMouseEnter={() => setMenuIndex(index)}
                onClick={() => choose(command, true)}
              >
                <span>/{command.name}</span>
                <small>{command.description ?? ""}</small>
              </button>
            ))}
            <div className="pi-command-foot">↑↓ 选择 · Enter 执行 · Tab 补全 · Esc 关闭</div>
          </div>
        )}
        {props.images.length > 0 && (
          <div className="pi-attachments">
            {props.images.map((image, index) => (
              <span className="pi-attachment" key={index}>
                <img src={`data:${image.mimeType};base64,${image.data}`} alt="待发送图片" />
                <button type="button" aria-label="移除图片" onClick={() => props.onRemoveImage(index)}>×</button>
              </span>
            ))}
          </div>
        )}
        <div className="pi-composer">
          <input
            ref={fileRef}
            type="file"
            accept="image/*"
            multiple
            hidden
            onChange={(event) => {
              if (event.target.files) void addFiles(event.target.files);
              event.target.value = "";
            }}
          />
          <button
            type="button"
            className="pi-icon-btn pi-attach"
            title="添加图片"
            disabled={props.disabled}
            onClick={() => fileRef.current?.click()}
          >
            ＋
          </button>
          <textarea
            ref={ref}
            rows={1}
            value={props.value}
            placeholder={props.disabled ? "绑定模型后才能发送" : "给 Pi 发消息…  / 查看命令"}
            disabled={props.disabled}
            onChange={(event) => {
              props.onChange(event.target.value);
              setMenuIndex(0);
              setShowCommands(event.target.value.startsWith("/") && !event.target.value.includes(" "));
            }}
            onPaste={(event) => {
              const files = Array.from(event.clipboardData.items)
                .filter((item) => item.kind === "file")
                .map((item) => item.getAsFile())
                .filter((file): file is File => file !== null);
              if (files.length > 0) {
                event.preventDefault();
                void addFiles(files);
              }
            }}
            onKeyDown={(event) => {
              if (showCommands && matches.length > 0) {
                if (event.key === "ArrowDown") {
                  event.preventDefault();
                  setMenuIndex((index) => (index + 1) % matches.length);
                  return;
                }
                if (event.key === "ArrowUp") {
                  event.preventDefault();
                  setMenuIndex((index) => (index - 1 + matches.length) % matches.length);
                  return;
                }
                if (event.key === "Tab") {
                  event.preventDefault();
                  choose(matches[activeIndex], false);
                  return;
                }
                if (event.key === "Enter" && !event.shiftKey) {
                  event.preventDefault();
                  choose(matches[activeIndex], true);
                  return;
                }
                if (event.key === "Escape") {
                  event.preventDefault();
                  setShowCommands(false);
                  return;
                }
              }
              if (event.key === "Enter" && !event.shiftKey) {
                event.preventDefault();
                props.onSend(props.streaming ? "follow_up" : "prompt");
                setShowCommands(false);
              }
            }}
          />
          <div className="pi-composer-actions">
            {props.streaming && (
              <>
                <span className="pi-queue-hint">
                  {props.queue.followUp > 0 ? `排队 ${props.queue.followUp} · ` : ""}
                  正在运行
                </span>
                <button type="button" className="pi-btn small subtle" onClick={() => props.onSend("steer")}>
                  插入
                </button>
                <button type="button" className="pi-btn small danger" onClick={props.onAbort}>
                  停止
                </button>
              </>
            )}
            <button
              type="button"
              className="pi-btn primary"
              disabled={props.disabled || props.sending || !props.value.trim()}
              onClick={() => props.onSend(props.streaming ? "follow_up" : "prompt")}
            >
              {props.streaming ? "排队" : "发送"}
            </button>
          </div>
        </div>
      </div>
    );
  };
})();

function MessageView({ message, tools }: { message: PiMessage; tools: Map<string, PiToolRun> }) {
  if (message.role === "system") return null;
  if (message.role === "custom" && !message.display) return null;

  if (message.role === "toolResult") {
    const run = message.toolCallId ? tools.get(message.toolCallId) : undefined;
    if (run) return null; // already drawn inside the assistant tool card
    return (
      <div className="pi-message tool">
        <div className="pi-message-role">工具结果 · {message.toolName ?? ""}</div>
        <pre className={`pi-tool-output${message.isError ? " error" : ""}`}>{contentText(message.content)}</pre>
      </div>
    );
  }

  if (message.role === "bashExecution") {
    return (
      <div className="pi-message tool">
        <div className="pi-message-role">终端</div>
        <pre className="pi-tool-output">{message.output ?? ""}</pre>
      </div>
    );
  }

  const assistant = message.role === "assistant";
  return (
    <div className={`pi-message ${assistant ? "assistant" : "user"}`}>
      <div className="pi-message-role">{assistant ? "Pi" : "你"}</div>
      <div className="pi-message-body">
        {blocksOf(message).map((block, index) => {
          if (block.type === "text") {
            return <Markdown key={index} content={block.text ?? ""} />;
          }
          if (block.type === "thinking") {
            return (
              <details key={index} className="pi-thinking">
                <summary>思考</summary>
                <Markdown content={block.thinking ?? ""} />
              </details>
            );
          }
          if (block.type === "toolCall") {
            return <ToolCard key={index} call={block} run={block.id ? tools.get(block.id) : undefined} />;
          }
          if (block.type === "image" && block.data) {
            return (
              <img
                key={index}
                className="pi-image"
                src={`data:${block.mimeType ?? "image/png"};base64,${block.data}`}
                alt="附件"
              />
            );
          }
          return null;
        })}
        {message.isError && <div className="pi-error-line">这条回复出错了。</div>}
      </div>
    </div>
  );
}

function RunningTools({ tools, messages }: { tools: Map<string, PiToolRun>; messages: PiMessage[] }) {
  const referenced = new Set<string>();
  for (const message of messages) {
    for (const block of blocksOf(message)) {
      if (block.type === "toolCall" && block.id) referenced.add(block.id);
    }
  }
  const running = [...tools.values()].filter((run) => !referenced.has(run.id) && run.status === "running");
  if (running.length === 0) return null;
  return (
    <div className="pi-running-tools">
      {running.map((run) => (
        <ToolCard key={run.id} call={{ type: "toolCall", id: run.id, name: run.name, arguments: run.args }} run={run} />
      ))}
    </div>
  );
}

function ToolCard({ call, run }: { call: PiContentBlock; run?: PiToolRun }) {
  const [open, setOpen] = useState(false);
  const name = run?.name ?? call.name ?? "tool";
  const args = run?.args ?? call.arguments ?? {};
  const output = run?.output ?? "";
  const status = run?.status ?? "running";
  const summary = toolSummary(name, args);
  return (
    <div className={`pi-tool ${status}`}>
      <button type="button" className="pi-tool-head" onClick={() => setOpen((value) => !value)}>
        <span className={`pi-tool-dot ${status}`} />
        <span className="pi-tool-name">{name}</span>
        <span className="pi-tool-summary">{summary}</span>
        <span className="pi-tool-status">
          {status === "running" ? "运行中" : status === "error" ? "失败" : "完成"}
        </span>
        <span className="pi-tool-chevron">{open ? "▾" : "▸"}</span>
      </button>
      {open && (
        <div className="pi-tool-body">
          <div className="pi-tool-section">
            <span>参数</span>
            <pre>{JSON.stringify(args, null, 2)}</pre>
          </div>
          {output && (
            <div className="pi-tool-section">
              <span>输出</span>
              <pre className={status === "error" ? "error" : ""}>{output}</pre>
            </div>
          )}
        </div>
      )}
    </div>
  );
}

function Inspector({
  workspace,
  state,
  stats,
  account,
  sessionName,
  sessionFile,
  sessions,
  tools,
  queue,
  connected,
  streaming,
  onOpenLegacy,
}: {
  workspace: string;
  state: PiState | null;
  stats: PiStats | null;
  account: PiBootstrap["account"];
  sessionName?: string;
  sessionFile?: string;
  sessions: number;
  tools: Map<string, PiToolRun>;
  queue: { steering: number; followUp: number };
  connected: boolean;
  streaming: boolean;
  onOpenLegacy: () => void;
}) {
  const model = state?.model;
  const runningTools = [...tools.values()].filter((run) => run.status === "running").length;
  const percent = stats?.contextUsage?.percent;
  return (
    <aside className="pi-inspector">
      <h3>运行</h3>
      <div className="pi-kv"><span>状态</span><span className={connected ? "ok" : "bad"}>{connected ? "已连接" : "已断开"}</span></div>
      <div className="pi-kv"><span>活动</span><span>{streaming ? "运行中" : state?.isCompacting ? "压缩中" : "空闲"}</span></div>
      <div className="pi-kv"><span>队列</span><span>{queue.steering + queue.followUp > 0 ? `${queue.steering + queue.followUp} 条` : "空"}</span></div>
      <div className="pi-kv"><span>工具</span><span>{runningTools > 0 ? `${runningTools} 个运行中` : "无"}</span></div>

      <h3>模型</h3>
      <div className="pi-kv"><span>当前</span><span>{model ? `${model.provider}/${model.id}` : "未选择"}</span></div>
      <div className="pi-kv"><span>思考</span><span>{state?.thinkingLevel ?? "off"}</span></div>
      {model?.contextWindow ? (
        <div className="pi-kv"><span>上下文窗口</span><span>{formatTokens(model.contextWindow)}</span></div>
      ) : null}
      {model?.maxTokens ? (
        <div className="pi-kv"><span>输出上限</span><span>{formatTokens(model.maxTokens)}</span></div>
      ) : null}
      {percent != null && (
        <div className="pi-meter" title={`上下文占用 ${Math.round(percent)}%`}>
          <span style={{ width: `${Math.max(1, Math.min(100, percent))}%` }} />
        </div>
      )}
      {stats?.tokens && (
        <div className="pi-kv"><span>累计 Token</span><span>{stats.tokens.total.toLocaleString()}</span></div>
      )}
      {typeof stats?.cost === "number" && stats.cost > 0 && (
        <div className="pi-kv" title="Pi 按模型价格估算的累计花费">
          <span>花费（估算）</span><span>{stats.cost.toFixed(4)}</span>
        </div>
      )}

      <h3>账户</h3>
      {account ? (
        <div className="pi-card compact">
          <div className="pi-card-title">{account.label}</div>
          <div className="pi-card-meta">{account.vendor} · {account.model || "未设默认模型"}</div>
          <div className="pi-card-meta">密钥只在 Pi 进程环境里</div>
        </div>
      ) : (
        <div className="pi-empty-block">未绑定面板账户</div>
      )}

      <h3>工作区</h3>
      <div className="pi-path">{workspace}</div>
      <div className="pi-kv"><span>当前会话</span><span>{sessionName || "未命名"}</span></div>
      <div className="pi-kv"><span>历史</span><span>{sessions} 个</span></div>
      {sessionFile && (
        <div className="pi-path small" title={sessionFile}>
          {sessionFile.split("/").pop()}
        </div>
      )}

      <div className="pi-inspector-foot">
        <button type="button" className="pi-btn small subtle" onClick={onOpenLegacy}>旧版网页</button>
      </div>
    </aside>
  );
}

function formatTokens(value: number): string {
  if (value >= 1_000_000) return `${(value / 1_000_000).toFixed(1)}M`;
  if (value >= 1000) return `${Math.round(value / 1000)}K`;
  return String(value);
}

/* --------------------------------------------------------------- pickers -- */

function ModelPicker({
  open,
  models,
  current,
  defaultModel,
  onClose,
  onSelect,
}: {
  open: boolean;
  models: PiModel[];
  current?: PiModel;
  defaultModel: { provider?: string; model?: string };
  onClose: () => void;
  onSelect: (model: PiModel) => void;
}) {
  const [query, setQuery] = useState("");
  const [index, setIndex] = useState(0);
  const activeRow = useRef<HTMLButtonElement | null>(null);

  useEffect(() => {
    if (!open) return;
    setQuery("");
    setIndex(0);
  }, [open]);

  useEffect(() => {
    activeRow.current?.scrollIntoView({ block: "nearest" });
  }, [index, query, open]);

  if (!open) return null;

  const term = query.trim().toLowerCase();
  const filtered = models.filter((model) => {
    if (!term) return true;
    return model.id.toLowerCase().includes(term)
      || (model.name ?? "").toLowerCase().includes(term)
      || model.provider.toLowerCase().includes(term);
  });
  const active = Math.min(index, Math.max(0, filtered.length - 1));

  return (
    <div className="pi-modal-backdrop" onMouseDown={(event) => {
      if (event.target === event.currentTarget) onClose();
    }}>
      <div className="pi-picker" role="dialog" aria-label="选择模型">
        <input
          autoFocus
          className="pi-picker-search"
          placeholder="搜索 provider / 模型…"
          value={query}
          onChange={(event) => {
            setQuery(event.target.value);
            setIndex(0);
          }}
          onKeyDown={(event) => {
            if (filtered.length > 0 && event.key === "ArrowDown") {
              event.preventDefault();
              setIndex((value) => (value + 1) % filtered.length);
            } else if (filtered.length > 0 && event.key === "ArrowUp") {
              event.preventDefault();
              setIndex((value) => (value - 1 + filtered.length) % filtered.length);
            } else if (event.key === "Home" && filtered.length > 0) {
              event.preventDefault();
              setIndex(0);
            } else if (event.key === "End" && filtered.length > 0) {
              event.preventDefault();
              setIndex(filtered.length - 1);
            } else if (event.key === "Enter" && filtered[active]) {
              event.preventDefault();
              onSelect(filtered[active]);
            } else if (event.key === "Escape") {
              onClose();
            }
          }}
        />
        <div className="pi-picker-list">
          {filtered.length === 0 && <div className="pi-sidebar-empty">没有匹配的模型</div>}
          {filtered.map((model, position) => {
            const isCurrent = current?.provider === model.provider && current?.id === model.id;
            const isDefault = defaultModel.provider === model.provider
              && defaultModel.model === model.id;
            const showHeader = position === 0 || filtered[position - 1].provider !== model.provider;
            return (
              <div key={`${model.provider}/${model.id}`}>
                {showHeader && <div className="pi-picker-group">{model.provider}</div>}
                <button
                  type="button"
                  ref={position === active ? activeRow : undefined}
                  className={`pi-picker-row${position === active ? " active" : ""}`}
                  onMouseEnter={() => setIndex(position)}
                  onClick={() => onSelect(model)}
                >
                  <span className="pi-picker-name">
                    {model.name || model.id}
                    {isCurrent && <span className="pi-tag">当前</span>}
                    {isDefault && <span className="pi-tag default">默认</span>}
                  </span>
                  <span className="pi-picker-meta">
                    {model.id}
                    {model.contextWindow ? ` · ${formatTokens(model.contextWindow)}` : ""}
                    {model.reasoning ? " · 思考" : ""}
                  </span>
                </button>
              </div>
            );
          })}
        </div>
      </div>
    </div>
  );
}

function ThinkingPicker({
  open,
  levels,
  current,
  onClose,
  onSelect,
}: {
  open: boolean;
  levels: string[];
  current?: string;
  onClose: () => void;
  onSelect: (level: string) => void;
}) {
  const options = levels.length > 0 ? levels : ["off"];
  const [index, setIndex] = useState(0);
  const listRef = useRef<HTMLDivElement | null>(null);
  const activeRow = useRef<HTMLButtonElement | null>(null);

  useEffect(() => {
    if (!open) return;
    const start = Math.max(0, options.indexOf(current ?? "off"));
    setIndex(start);
    // The list itself owns the keyboard, not a search input: focus it so
    // arrows work immediately after the picker opens.
    listRef.current?.focus();
  }, [open, current, options.length]);

  useEffect(() => {
    activeRow.current?.scrollIntoView({ block: "nearest" });
  }, [index, open]);

  if (!open) return null;
  const active = Math.min(index, Math.max(0, options.length - 1));

  return (
    <div className="pi-modal-backdrop" onMouseDown={(event) => {
      if (event.target === event.currentTarget) onClose();
    }}>
      <div className="pi-picker small" role="dialog" aria-label="选择思考档位">
        <div className="pi-picker-title">思考档位</div>
        <div
          ref={listRef}
          className="pi-picker-list"
          tabIndex={0}
          onKeyDown={(event) => {
            if (event.key === "ArrowDown") {
              event.preventDefault();
              setIndex((value) => (value + 1) % options.length);
            } else if (event.key === "ArrowUp") {
              event.preventDefault();
              setIndex((value) => (value - 1 + options.length) % options.length);
            } else if (event.key === "Enter" && options[active]) {
              event.preventDefault();
              onSelect(options[active]);
            } else if (event.key === "Escape") {
              event.preventDefault();
              onClose();
            }
          }}
        >
          {options.map((level, position) => (
            <button
              key={level}
              type="button"
              ref={position === active ? activeRow : undefined}
              className={`pi-picker-row${position === active ? " active" : ""}`}
              onMouseEnter={() => setIndex(position)}
              onClick={() => onSelect(level)}
            >
              <span className="pi-picker-name">{level}</span>
              {level === current && <span className="pi-tag">当前</span>}
            </button>
          ))}
        </div>
        <div className="pi-command-foot">↑↓ 选择 · Enter 确认 · Esc 关闭</div>
      </div>
    </div>
  );
}

/* --------------------------------------------------------------- dialogs -- */

function ExtensionDialog({
  request,
  value,
  onChange,
  onRespond,
}: {
  request: PiExtensionRequest;
  value: string;
  onChange: (value: string) => void;
  onRespond: (payload: Record<string, unknown>) => void;
}) {
  return (
    <div className="pi-modal-backdrop">
      <div className="pi-dialog" role="dialog" aria-label={request.title ?? "扩展请求"}>
        <h2>{request.title ?? "Pi 需要确认"}</h2>
        {request.message && <p>{request.message}</p>}
        {request.method === "select" && (
          <div className="pi-dialog-options">
            {(request.options ?? []).map((option) => (
              <button key={option} type="button" className="pi-btn" onClick={() => onRespond({ value: option })}>
                {option}
              </button>
            ))}
          </div>
        )}
        {request.method === "confirm" && (
          <div className="pi-dialog-options row">
            <button type="button" className="pi-btn" onClick={() => onRespond({ confirmed: true })}>确认</button>
            <button type="button" className="pi-btn subtle" onClick={() => onRespond({ confirmed: false })}>取消</button>
          </div>
        )}
        {(request.method === "input" || request.method === "editor") && (
          <>
            {request.method === "editor" ? (
              <textarea className="pi-dialog-editor" value={value} onChange={(event) => onChange(event.target.value)} />
            ) : (
              <input
                className="pi-dialog-input"
                placeholder={request.placeholder}
                value={value}
                onChange={(event) => onChange(event.target.value)}
              />
            )}
            <div className="pi-dialog-options row">
              <button type="button" className="pi-btn" onClick={() => onRespond({ value })}>提交</button>
              <button type="button" className="pi-btn subtle" onClick={() => onRespond({ cancelled: true })}>取消</button>
            </div>
          </>
        )}
        {request.method === "select" && (
          <button type="button" className="pi-btn subtle" onClick={() => onRespond({ cancelled: true })}>取消</button>
        )}
      </div>
    </div>
  );
}

function CommandPalette({
  query,
  onQuery,
  actions,
  onClose,
}: {
  query: string;
  onQuery: (value: string) => void;
  actions: { id: string; label: string; run: () => void }[];
  onClose: () => void;
}) {
  const [index, setIndex] = useState(0);
  const activeRow = useRef<HTMLButtonElement | null>(null);

  useEffect(() => {
    setIndex(0);
  }, [query]);

  useEffect(() => {
    activeRow.current?.scrollIntoView({ block: "nearest" });
  }, [index, query]);

  const active = Math.min(index, Math.max(0, actions.length - 1));

  return (
    <div className="pi-modal-backdrop" onMouseDown={(event) => {
      if (event.target === event.currentTarget) onClose();
    }}>
      <div className="pi-palette">
        <input
          autoFocus
          value={query}
          placeholder="输入命令…"
          onChange={(event) => onQuery(event.target.value)}
          onKeyDown={(event) => {
            if (event.key === "ArrowDown" && actions.length > 0) {
              event.preventDefault();
              setIndex((value) => (value + 1) % actions.length);
            } else if (event.key === "ArrowUp" && actions.length > 0) {
              event.preventDefault();
              setIndex((value) => (value - 1 + actions.length) % actions.length);
            } else if (event.key === "Enter" && actions[active]) {
              event.preventDefault();
              actions[active].run();
              onClose();
            } else if (event.key === "Escape") {
              event.preventDefault();
              onClose();
            }
          }}
        />
        <div className="pi-palette-list">
          {actions.length === 0 ? <div className="pi-hint">没有匹配的命令</div> : actions.map((action, position) => (
            <button
              key={action.id}
              type="button"
              ref={position === active ? activeRow : undefined}
              className={position === active ? "active" : ""}
              onMouseEnter={() => setIndex(position)}
              onClick={() => {
                action.run();
                onClose();
              }}
            >
              {action.label}
            </button>
          ))}
        </div>
        <div className="pi-command-foot">↑↓ 选择 · Enter 执行 · Esc 关闭</div>
      </div>
    </div>
  );
}

/* ----------------------------------------------------------------- utils -- */

function blocksOf(message: PiMessage): PiContentBlock[] {
  if (typeof message.content === "string") {
    return message.content ? [{ type: "text", text: message.content }] : [];
  }
  return message.content ?? [];
}

function contentText(content: PiMessage["content"]): string {
  if (typeof content === "string") return content;
  if (!content) return "";
  return content
    .map((block) => (block.type === "text" ? block.text ?? "" : ""))
    .filter(Boolean)
    .join("\n");
}

function toolText(result: unknown): string {
  if (result == null) return "";
  if (typeof result === "string") return result;
  if (typeof result === "object") {
    const content = (result as { content?: unknown }).content;
    if (Array.isArray(content)) {
      return content
        .map((item) => (item && typeof item === "object"
          ? String((item as { text?: unknown }).text ?? "")
          : ""))
        .filter(Boolean)
        .join("\n");
    }
    const details = (result as { details?: unknown }).details;
    if (details != null) {
      try {
        return JSON.stringify(details, null, 2);
      } catch {
        return String(details);
      }
    }
  }
  try {
    return JSON.stringify(result, null, 2);
  } catch {
    return String(result);
  }
}

function appendMessage(previous: PiMessage[], message: PiMessage): PiMessage[] {
  const key = (item: PiMessage) => `${item.role}:${item.timestamp ?? ""}:${item.toolCallId ?? ""}`;
  if (previous.some((item) => key(item) === key(message))) {
    return previous;
  }
  return [...previous, message];
}

function toolSummary(name: string, args: Record<string, unknown>): string {
  if (name === "bash" && typeof args.command === "string") return args.command;
  if ((name === "read" || name === "write" || name === "edit") && typeof args.path === "string") return args.path;
  const value = args.path ?? args.file ?? args.query ?? args.pattern;
  return typeof value === "string" ? value : "";
}

function relativeTime(value: number): string {
  const diff = Date.now() - value;
  if (diff < 60_000) return "刚刚";
  if (diff < 3_600_000) return `${Math.floor(diff / 60_000)} 分钟前`;
  if (diff < 86_400_000) return `${Math.floor(diff / 3_600_000)} 小时前`;
  return new Date(value).toLocaleDateString();
}

function shortPath(path: string): string {
  const parts = path.split("/").filter(Boolean);
  return parts.length <= 2 ? path : `…/${parts.slice(-2).join("/")}`;
}

function readImage(file: File): Promise<PiImage> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onerror = () => reject(reader.error ?? new Error("read failed"));
    reader.onload = () => {
      const result = String(reader.result ?? "");
      const comma = result.indexOf(",");
      if (comma < 0) {
        reject(new Error("not a data URL"));
        return;
      }
      resolve({ data: result.slice(comma + 1), mimeType: file.type || "image/png" });
    };
    reader.readAsDataURL(file);
  });
}

function messageOf(error: unknown): string {
  if (error instanceof PiApiError) return error.message;
  if (error instanceof Error) return error.message;
  return String(error);
}
