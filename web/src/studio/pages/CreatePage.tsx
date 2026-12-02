// Studio 创作页——面板聊天布局：左侧会话栏、右侧消息流、底部结构化输入条。
// 输入条保留旧 Studio 的“画幅 / 张数 / 草稿正式 / 估价”chips，并带标签说明。

import { useEffect, useRef, useState } from "react";
import { useNavigate } from "react-router-dom";
import { useStudio } from "../StudioContext";
import {
  assetList,
  fmtCents,
  llmModelCaps,
  llmModels,
  modelsFor,
  providerLabel,
  streamChat,
  type Asset,
  type ChatMessage,
  type ChatSession,
  type Job,
  type LlmCapabilities,
  type LlmProfileInfo,
  type ProviderInfo,
} from "../studioApi";
import {
  AddIcon,
  ArrowForwardIcon,
  DeleteIcon,
  EditIcon,
  StyleIcon,
  TuneIcon,
} from "../../components/icons";
import { Markdown } from "../../pages/chat/Markdown";
import { ModelPicker, type ModelGroup } from "../../pages/chat/ModelPicker";

interface DisplayMessage {
  id: string;
  role: "user" | "assistant";
  content: string;
  /// 这条用户输入走的是哪条路：Agent 对话还是直接生成。
  /// 直出结果不写会话，所以刷新后靠请求里的 direct- 前缀重建，这里标记出来给用户看。
  mode?: "agent" | "direct";
  reasoning?: string;
  approval?: { jobId: string; prompt?: string; model?: string };
  tools?: { name: string; result: Record<string, unknown> }[];
  images?: string[];
  videos?: string[];
}

const TOOL_LABEL: Record<string, string> = {
  image_generate: "生成图片",
  video_generate: "生成视频",
  prompt_enhance: "优化提示词",
  asset_search: "检索素材",
  asset_view: "查看素材",
  style_apply: "套用风格",
  character_apply: "套用角色",
  storyboard_plan: "拆解分镜",
  shell_exec: "执行命令",
};

/// 后端已经给出完整能力；旧实例只回 vision/reasoning/tools 时补保守默认值。
function normalizeCapabilities(caps?: Partial<LlmCapabilities>): LlmCapabilities {
  return {
    vision: caps?.vision ?? false,
    files: caps?.files ?? false,
    reasoning: caps?.reasoning ?? false,
    tools: caps?.tools ?? false,
    maxContext: caps?.maxContext ?? 0,
    maxOutput: caps?.maxOutput ?? 0,
    source: caps?.source ?? "unknown",
  };
}

/// 任务轮询上限：视频可能跑几分钟，但挂死的任务不能留下永久定时器。
const JOB_POLL_TIMEOUT_MS = 10 * 60_000;

const RATIOS: { key: string; label: string; size: string }[] = [
  { key: "1:1", label: "1:1", size: "1024x1024" },
  { key: "16:9", label: "16:9", size: "1280x720" },
  { key: "9:16", label: "9:16", size: "720x1280" },
  { key: "3:4", label: "3:4", size: "864x1152" },
];

function parseTools(raw: string | null): { name: string; result: Record<string, unknown> }[] {
  if (!raw) return [];
  try {
    const arr = JSON.parse(raw) as { name: string; result: Record<string, unknown> }[];
    return Array.isArray(arr) ? arr : [];
  } catch {
    return [];
  }
}

export default function StudioCreatePage() {
  const { api, instanceId } = useStudio();
  const navigate = useNavigate();

  const [sessions, setSessions] = useState<ChatSession[]>([]);
  const [sessionId, setSessionId] = useState<string | null>(null);
  const [messages, setMessages] = useState<DisplayMessage[]>([]);
  const [directHistory, setDirectHistory] = useState<DisplayMessage[]>([]);
  const [text, setText] = useState("");
  const [sending, setSending] = useState(false);
  const [mode, setMode] = useState<"image" | "video">("image");
  const [genMode, setGenMode] = useState<"agent" | "direct">("agent");

  const [llmGroups, setLlmGroups] = useState<ModelGroup[]>([]);
  const modelCache = useRef<Record<string, string[]>>({});
  const [providers, setProviders] = useState<ProviderInfo[]>([]);
  const [llmService, setLlmService] = useState("");
  const [llmModel, setLlmModel] = useState("");
  const [effort, setEffort] = useState("");
  const [mediaPick, setMediaPick] = useState("");

  // 生成参数（对应旧 Studio 输入条上的 chips）
  const [ratio, setRatio] = useState("1:1");
  const [count, setCount] = useState(4);
  const [quality, setQuality] = useState<"draft" | "final">("final");
  const [estimate, setEstimate] = useState<number | null>(null);

  const abortRef = useRef<AbortController | null>(null);
  const scrollRef = useRef<HTMLDivElement | null>(null);
  const timers = useRef<number[]>([]);
  /// jobId → 轮询定时器：批准/拒绝时能精确停掉对应任务，不用碰别的消息。
  const jobTimers = useRef<Map<string, number>>(new Map());

  const stopJobPoll = (jobId: string) => {
    const timer = jobTimers.current.get(jobId);
    if (timer !== undefined) window.clearInterval(timer);
    jobTimers.current.delete(jobId);
  };

  const trackJobPoll = (jobId: string, timer: number) => {
    stopJobPoll(jobId);
    jobTimers.current.set(jobId, timer);
    timers.current.push(timer);
  };

  useEffect(() => () => {
    for (const timer of timers.current) window.clearInterval(timer);
    jobTimers.current.clear();
  }, []);

  const size = RATIOS.find((item) => item.key === ratio)?.size ?? "1024x1024";

  // ------------------------------------------------------------ 数据加载

  const loadSessions = () =>
    api
      .get<ChatSession[]>("chat/conversations")
      .then((list) => {
        const items = Array.isArray(list) ? list : [];
        setSessions(items);
        setSessionId((current) => current ?? items[0]?.id ?? null);
      })
      .catch(() => {});

  const loadConfig = () =>
    Promise.all([
      api.get<LlmProfileInfo[]>("llm/services").catch(() => [] as LlmProfileInfo[]),
      api.get<ProviderInfo[]>("providers").catch(() => [] as ProviderInfo[]),
    ]).then(async ([ss, ps]) => {
      const all = Array.isArray(ss) ? ss : [];
      setProviders(Array.isArray(ps) ? ps : []);
      const configured = all.find((s) => s.configured);
      if (configured) {
        setLlmService((current) => current || configured.id);
        setLlmModel((current) => current || configured.model || "");
      }
      // 面板式选择器：每个账户一组，模型列表按需拉取（读缓存，空才走网络）。
      const groups: ModelGroup[] = [];
      for (const service of all.filter((item) => item.configured)) {
        let ids = modelCache.current[service.id];
        if (!ids) {
          try {
            ids = (await llmModels(api, service.id)).models;
          } catch {
            ids = [];
          }
          if (!ids.length && service.model) ids = [service.model];
          modelCache.current[service.id] = ids;
        }
        // 能力继承：逐模型查 models.dev（服务端已有 /llm/models/caps），
        // 查不到时退回该服务默认模型的能力；仍没有就保守 unknown。
        let capsByModel: Record<string, LlmCapabilities> = {};
        try {
          capsByModel = await llmModelCaps(api, service.id);
        } catch {
          capsByModel = {};
        }
        groups.push({
          name: service.id,
          label: service.label || service.id,
          vendor: "panel",
          models: ids.map((id) => ({
            id,
            capabilities: normalizeCapabilities(
              capsByModel[id] ?? (id === service.model ? service.capabilities : undefined)
            ),
          })),
        });
      }
      setLlmGroups(groups);
    });

  // 直出结果不写会话，刷新后靠任务记录重建（clientRequestId 以 direct- 开头）。
  const loadDirectHistory = async () => {
    try {
      const jobs = await api.get<Job[]>("jobs?limit=50");
      const list = (Array.isArray(jobs) ? jobs : [])
        .filter((job) => (job.clientRequestId ?? "").startsWith("direct-"))
        .slice(0, 20)
        .reverse();
      const out: DisplayMessage[] = [];
      for (const job of list) {
        let prompt = "";
        try {
          const parsed = JSON.parse(job.requestJson) as { prompt?: string };
          prompt = parsed.prompt ?? "";
        } catch {
          /* 配方不是 JSON 就留空 */
        }
        out.push({ id: `hist-u-${job.id}`, role: "user", content: prompt, mode: "direct" });
        if (job.state === "DONE") {
          const res = await api.get<Asset[] | { assets?: Asset[] }>(`assets?job=${job.id}`);
          const images: string[] = [];
          const videos: string[] = [];
          for (const asset of assetList(res)) {
            const url = api.assetUrl(`api/assets/${asset.id}/file`);
            if (asset.kind === "video") videos.push(url); else images.push(url);
          }
          out.push({
            id: `hist-a-${job.id}`,
            role: "assistant",
            content: `已完成（${fmtCents(job.costActual ?? job.costEstimate)}）`,
            images: images.length > 0 ? images : undefined,
            videos: videos.length > 0 ? videos : undefined,
          });
        } else if (["FAILED", "BLOCKED", "CANCELLED", "REJECTED"].includes(job.state)) {
          out.push({ id: `hist-a-${job.id}`, role: "assistant", content: `失败：${job.errorMessage ?? job.state}` });
        } else {
          out.push({ id: `hist-a-${job.id}`, role: "assistant", content: job.state });
        }
      }
      setDirectHistory(out);
    } catch {
      /* 实例没起时忽略 */
    }
  };

  useEffect(() => {
    void loadSessions();
    void loadConfig();
    void loadDirectHistory();
  }, [api]);

  useEffect(() => {
    if (!sessionId) {
      setMessages([]);
      return;
    }
    api
      .get<{ messages: ChatMessage[] }>(`chat/conversations/${sessionId}`)
      .then((detail) => {
        setMessages(
          (detail.messages ?? [])
            .filter((m) => m.role === "user" || m.role === "assistant")
            .map((m) => {
              const tools = parseTools(m.toolCalls);
              const media = extractMedia(tools);
              return {
                id: m.id,
                role: m.role as "user" | "assistant",
                mode: m.role === "user" ? ("agent" as const) : undefined,
                content: m.content ?? "",
                reasoning: m.reasoning ?? undefined,
                tools: tools.length > 0 ? tools : undefined,
                images: media.images.length > 0 ? media.images : undefined,
                videos: media.videos.length > 0 ? media.videos : undefined,
              };
            })
        );
      })
      .catch(() => setMessages([]));
  }, [sessionId, api]);

  useEffect(() => {
    const el = scrollRef.current;
    if (el) el.scrollTop = el.scrollHeight;
  }, [messages]);

  // 预估价：选了媒体模型才问供应商
  useEffect(() => {
    const [provider, model] = mediaPick ? mediaPick.split("|") : [];
    if (!provider || !model) {
      setEstimate(null);
      return;
    }
    let cancelled = false;
    api
      .post<{ cents: number }>("estimate", {
        provider,
        model,
        kind: mode === "image" ? "T2I" : "T2V",
        params: mode === "image" ? { size, n: count } : { size },
      })
      .then((result) => {
        if (!cancelled) setEstimate(typeof result.cents === "number" ? result.cents : null);
      })
      .catch(() => {
        if (!cancelled) setEstimate(null);
      });
    return () => {
      cancelled = true;
    };
  }, [api, mediaPick, size, count, mode]);

  const extractMedia = (tools: { name: string; result: Record<string, unknown> }[]) => {
    const images: string[] = [];
    const videos: string[] = [];
    for (const tool of tools) {
      const assetId = typeof tool.result?.assetId === "string" ? tool.result.assetId : null;
      if (!assetId) continue;
      if (tool.name === "image_generate") images.push(api.assetUrl(`api/assets/${assetId}/file`));
      if (tool.name === "video_generate") videos.push(api.assetUrl(`api/assets/${assetId}/file`));
    }
    return { images, videos };
  };

  // ------------------------------------------------------------ 交互

  const newSession = async () => {
    try {
      const res = await api.post<{ id: string }>("chat/conversations", { title: "新创作" });
      setSessionId(res.id);
      setMessages([]);
      await loadSessions();
    } catch {
      /* 实例没起时页面自身报错 */
    }
  };

  const deleteSession = async (id: string) => {
    try {
      await api.delete(`chat/conversations/${id}`);
      if (sessionId === id) {
        setSessionId(null);
        setMessages([]);
      }
      await loadSessions();
    } catch {
      /* 同上 */
    }
  };

  /// agent 的工具只回 `jobId`（提交即返回，见 ImageGenerateTool），产物要等任务跑完才有。
  /// 先轮询任务状态：DONE 之后才去 `assets?job=` 取产物（用 assetList 兼容数组/包一层），
  /// 把落地后的图/视频补进那条助手消息。审批期间保持轮询，批准后自然接着跑。
  const pollJobMedia = (msgId: string, jobId: string) => {
    if (jobTimers.current.has(jobId)) return;
    const started = Date.now();
    let finished = false;
    const stop = () => {
      finished = true;
      stopJobPoll(jobId);
    };
    const timer = window.setInterval(async () => {
      if (finished) return;
      try {
        const job = await api.get<Job>(`jobs/${jobId}`);
        if (job.state === "DONE") {
          try {
            const res = await api.get<Asset[] | { assets?: Asset[] }>(`assets?job=${jobId}`);
            const list = assetList(res);
            if (list.length > 0) {
              setMessages((prev) => prev.map((m) => {
                if (m.id !== msgId) return m;
                const images = [...(m.images ?? [])];
                const videos = [...(m.videos ?? [])];
                for (const asset of list) {
                  const url = api.assetUrl(`api/assets/${asset.id}/file`);
                  const bucket = asset.kind === "video" ? videos : images;
                  if (!bucket.includes(url)) bucket.push(url);
                }
                return {
                  ...m,
                  images: images.length > 0 ? images : undefined,
                  videos: videos.length > 0 ? videos : undefined,
                };
              }));
            }
          } catch {
            /* 产物落库有延迟；DONE 后读不到就放弃，最多留一条无图消息。 */
          }
          stop();
          return;
        }
        if (["FAILED", "CANCELLED", "BLOCKED", "REJECTED"].includes(job.state)) {
          stop();
          return;
        }
      } catch {
        /* 任务还没完成或实例暂时读不到，继续等 */
      }
      if (Date.now() - started > JOB_POLL_TIMEOUT_MS) stop();
    }, 2500);
    trackJobPoll(jobId, timer);
  };

  /// 直接生成：不经过语言模型，按输入条的参数建任务，轮询到完成后把产物拉回对话。
  const directSend = async (prompt: string) => {
    const [provider, model] = mediaPick ? mediaPick.split("|") : [];
    const asstId = `direct-${Date.now()}`;
    const userMsg: DisplayMessage = { id: `user-${Date.now()}`, role: "user", content: prompt, mode: "direct" };
    if (!provider || !model) {
      setMessages((prev) => [...prev, userMsg, { id: asstId, role: "assistant", content: "先在下面选一个媒体模型，再点生成。" }]);
      return;
    }
    setSending(true);
    setText("");
    setMessages((prev) => [...prev, userMsg, {
      id: asstId, role: "assistant", mode: "direct",
      content: `已提交任务（${providerLabel(provider)} / ${model}）…`,
    }]);
    try {
      const params: Record<string, unknown> = { prompt, size, quality };
      if (mode === "image") params.n = count;
      const job = await api.post<Job>("jobs", {
        clientRequestId: `direct-${crypto.randomUUID()}`,
        kind: mode === "image" ? "T2I" : "T2V",
        provider,
        model,
        params,
      });
      const timer = window.setInterval(async () => {
        try {
          const current = await api.get<Job>(`jobs/${job.id}`);
          const label = current.state === "QUEUED" ? "排队中…"
            : current.state === "RUNNING" ? "生成中…"
            : current.state === "AWAITING_APPROVAL" ? "等待审批…"
            : current.state;
          setMessages((prev) => prev.map((m) => {
            if (m.id !== asstId) return m;
            if (current.state === "AWAITING_APPROVAL") {
              let prompt = "";
              try {
                prompt = (JSON.parse(current.requestJson) as { prompt?: string }).prompt ?? "";
              } catch { /* 非 JSON 配方 */ }
              return { ...m, content: "等待批准…", approval: {
                jobId: current.id, prompt, model: current.model ?? undefined } };
            }
            return { ...m, content: label };
          }));
          if (current.state === "DONE") {
            stopJobPoll(job.id);
            const res = await api.get<Asset[] | { assets?: Asset[] }>(`assets?job=${job.id}`);
            const images: string[] = [];
            const videos: string[] = [];
            for (const asset of assetList(res)) {
              const url = api.assetUrl(`api/assets/${asset.id}/file`);
              if (asset.kind === "video") videos.push(url); else images.push(url);
            }
            setMessages((prev) => prev.map((m) => m.id === asstId ? {
              ...m,
              content: `生成完成（${fmtCents(current.costActual ?? current.costEstimate)}）`,
              images: images.length > 0 ? images : undefined,
              videos: videos.length > 0 ? videos : undefined,
            } : m));
            setSending(false);
          } else if (["FAILED", "CANCELLED", "BLOCKED", "REJECTED"].includes(current.state)) {
            stopJobPoll(job.id);
            setMessages((prev) => prev.map((m) => m.id === asstId
              ? { ...m, content: `生成失败：${current.errorMessage ?? current.state}` } : m));
            setSending(false);
          }
        } catch {
          /* 暂时读不到就继续轮询 */
        }
      }, 2500);
      trackJobPoll(job.id, timer);
    } catch (error) {
      setMessages((prev) => prev.map((m) => m.id === asstId
        ? { ...m, content: `提交失败：${(error as Error).message}` } : m));
      setSending(false);
    }
  };

  const send = async () => {
    const prompt = text.trim();
    if (!prompt || sending) return;
    if (genMode === "direct") {
      await directSend(prompt);
      return;
    }
    setSending(true);
    setText("");

    const asstId = `assistant-${Date.now()}`;
    setMessages((prev) => [
      ...prev,
      { id: `user-${Date.now()}`, role: "user", content: prompt, mode: "agent" },
      { id: asstId, role: "assistant", content: "" },
    ]);

    const abort = new AbortController();
    abortRef.current = abort;

    try {
      const [mediaProvider, mediaModel] = mediaPick ? mediaPick.split("|") : [undefined, undefined];
      await streamChat(
        api.apiUrl,
        {
          conversationId: sessionId,
          content: prompt,
          llm: llmService || undefined,
          model: llmModel || undefined,
          reasoningEffort: effort || undefined,
          mediaProvider,
          mediaModel,
          size,
          n: mode === "image" ? count : undefined,
          quality,
        },
        (event, data) => {
          const d = data as Record<string, unknown>;
          if (event === "meta" && typeof d.conversationId === "string") {
            // 第一次发送时后端才建会话；记住它，否则每条消息都会另起一个会话。
            setSessionId(d.conversationId);
            return;
          }
          if (event === "reasoning" && typeof d.text === "string") {
            setMessages((prev) => {
              const last = prev[prev.length - 1];
              if (last?.role !== "assistant") return prev;
              return [...prev.slice(0, -1), { ...last, reasoning: (last.reasoning ?? "") + d.text }];
            });
            return;
          }
          if (event === "delta" && typeof d.text === "string") {
            setMessages((prev) => {
              const last = prev[prev.length - 1];
              if (last?.role !== "assistant") return prev;
              return [...prev.slice(0, -1), { ...last, content: last.content + d.text }];
            });
            return;
          }
          if (event === "error") {
            const message = typeof d.message === "string" ? d.message : "生成失败";
            setMessages((prev) => {
              const last = prev[prev.length - 1];
              if (last?.role !== "assistant") return prev;
              return [...prev.slice(0, -1), { ...last, content: `生成失败：${message}` }];
            });
            return;
          }
          if (event === "tool" && d.tool) {
            const tool = d.tool as { name: string; result: Record<string, unknown> };
            const jobId = typeof tool.result?.jobId === "string" ? tool.result.jobId : null;
            if (jobId) pollJobMedia(asstId, jobId);
            if (jobId && tool.result?.state === "AWAITING_APPROVAL") {
              setMessages((prev) => prev.map((m) => m.id === asstId ? { ...m, approval: {
                jobId,
                prompt: typeof tool.result?.prompt === "string" ? tool.result.prompt : "",
                model: typeof tool.result?.model === "string" ? tool.result.model : undefined,
              } } : m));
            }
            setMessages((prev) => {
              const last = prev[prev.length - 1];
              if (last?.role !== "assistant") return prev;
              const tools = [...(last.tools ?? []), tool];
              const media = extractMedia(tools);
              return [
                ...prev.slice(0, -1),
                {
                  ...last,
                  tools,
                  images: media.images.length > 0 ? media.images : last.images,
                  videos: media.videos.length > 0 ? media.videos : last.videos,
                },
              ];
            });
          }
        },
        abort.signal
      );
    } catch (err) {
      if ((err as Error).name !== "AbortError") {
        setMessages((prev) => {
          const last = prev[prev.length - 1];
          if (last?.role === "assistant" && !last.content) {
            return [...prev.slice(0, -1), { ...last, content: `生成失败：${(err as Error).message}` }];
          }
          return prev;
        });
      }
    } finally {
      setSending(false);
      abortRef.current = null;
      void loadSessions();
    }
  };

  // 图片和视频模型一起列出来（分组标注），选中视频模型会自动切到视频模式。
  const mediaModels = providers.flatMap((provider) => {
    const pulledImage = (provider.pulled ?? []).filter((model) => model.kind === "image");
    const pulledVideo = (provider.pulled ?? []).filter((model) => model.kind === "video");
    const imageIds = pulledImage.length > 0
      ? pulledImage.map((model) => model.id)
      : modelsFor(provider, "T2I").map((model) => model.id);
    const videoIds = pulledVideo.length > 0
      ? pulledVideo.map((model) => model.id)
      : modelsFor(provider, "T2V").map((model) => model.id);
    return [
      ...imageIds.map((id) => ({
        key: `${provider.id}|${id}`,
        label: `${providerLabel(provider.id)} / ${id} · 图片`,
        kind: "image" as const,
      })),
      ...videoIds.map((id) => ({
        key: `${provider.id}|${id}`,
        label: `${providerLabel(provider.id)} / ${id} · 视频`,
        kind: "video" as const,
      })),
    ];
  });

  const pickMedia = (key: string) => {
    setMediaPick(key);
    const option = mediaModels.find((model) => model.key === key);
    if (option) setMode(option.kind);
  };

  // ------------------------------------------------------------ 渲染

  return (
    <div style={{ display: "flex", height: "100%", minHeight: 0 }}>
      {/* 左：会话栏 */}
      <div className="chat-sidebar-wrap" style={{ width: 176, flexShrink: 0 }}>
        <aside className="chat-sidebar">
          <div className="chat-sidebar-head">
            <button
              className="chat-assistant-switch"
              onClick={() => setMode(mode === "image" ? "video" : "image")}
              title="切换图片 / 视频"
            >
              <span className="chat-avatar-ring">
                <span className="chat-avatar">
                  <StyleIcon size={18} />
                </span>
              </span>
              <span className="chat-assistant-text">
                <span className="chat-assistant-name">{mode === "image" ? "图片创作" : "视频创作"}</span>
                <span className="chat-assistant-sub">点击切换图片 / 视频</span>
              </span>
              <span className="chat-caret">▾</span>
            </button>
          </div>

          <div className="chat-sidebar-actions">
            <button className="chat-new-btn ripple-host" onClick={newSession}>
              <AddIcon size={16} />
              新建创作
            </button>
          </div>

          <div className="chat-session-list scroll">
            {sessions.length === 0 ? (
              <div className="chat-session-empty">
                <span className="chat-session-empty-icon">
                  <StyleIcon size={22} />
                </span>
                <span>还没有创作会话</span>
                <span className="chat-session-empty-hint">描述一句想法，或点上面的「新建创作」。</span>
              </div>
            ) : (
              sessions.map((session) => (
                <div
                  key={session.id}
                  className={`chat-session-item${session.id === sessionId ? " selected" : ""}`}
                  onClick={() => setSessionId(session.id)}
                  role="button"
                  tabIndex={0}
                  onKeyDown={(event) => {
                    if (event.key === "Enter" || event.key === " ") {
                      event.preventDefault();
                      setSessionId(session.id);
                    }
                  }}
                >
                  <div className="chat-session-main">
                    <div className="chat-session-title">{session.title || "新创作"}</div>
                    <div className="chat-session-preview">
                      {session.updatedAt ? new Date(session.updatedAt).toLocaleString() : ""}
                    </div>
                  </div>
                  <button
                    className="chat-session-more"
                    title="删除会话"
                    onClick={(event) => {
                      event.stopPropagation();
                      void deleteSession(session.id);
                    }}
                  >
                    <DeleteIcon size={16} />
                  </button>
                </div>
              ))
            )}
          </div>

          <div className="chat-sidebar-foot">
            <button
              className="chat-foot-btn ripple-host"
              onClick={() => setMode(mode === "image" ? "video" : "image")}
            >
              {mode === "image" ? <TuneIcon size={16} /> : <EditIcon size={16} />}
              {mode === "image" ? "切到视频" : "切到图片"}
            </button>
          </div>
        </aside>
      </div>

      {/* 右：消息流 + 输入条 */}
      <div className="studio-main" style={{ flex: 1 }}>
        <div className="chat-scroll" ref={scrollRef} style={{ flex: 1, overflow: "auto", padding: "16px 0" }}>
          {(messages.length > 0 ? messages : directHistory).length === 0 ? (
            <div className="chat-session-empty" style={{ paddingTop: 64 }}>
              <span className="chat-session-empty-icon">
                <StyleIcon size={40} />
              </span>
              <span>{mode === "image" ? "开始一张图" : "开始一段视频"}</span>
              <span className="chat-session-empty-hint">
                描述画面、风格或镜头；agent 会先拆需求、选模型，产物自动进素材库。
              </span>
            </div>
          ) : (
            (messages.length > 0 ? messages : directHistory).map((msg) => (
              <div key={msg.id} className={`chat-msg ${msg.role}`}>
                <div className="chat-msg-avatar studio-avatar-wrap">
                  <span
                    className={`studio-avatar${msg.role === "user" && msg.mode ? ` is-${msg.mode}` : ""}`}
                    title={msg.role === "user" && msg.mode
                      ? (msg.mode === "agent" ? "Agent 模式提交" : "直接生成提交")
                      : undefined}
                  >
                    {msg.role === "user" ? "你" : <StyleIcon size={18} />}
                  </span>
                  {msg.role === "user" && msg.mode && (
                    <span className={`studio-avatar-mode is-${msg.mode}`}>
                      {msg.mode === "agent" ? "Agent" : "直出"}
                    </span>
                  )}
                </div>
                <div className="chat-msg-body">
                  <div className="chat-msg-name">{msg.role === "user" ? "你" : "美术 agent"}</div>
                  {msg.approval && (
                    <div className="studio-approval">
                      <div className="studio-approval-title">准备提交生成任务</div>
                      {msg.approval.prompt && (
                        <div className="studio-approval-prompt">{msg.approval.prompt}</div>
                      )}
                      <div className="studio-approval-meta">
                        模型：{msg.approval.model ?? "—"} · 任务 {msg.approval.jobId.slice(0, 8)}
                      </div>
                      <div className="studio-approval-actions">
                        <button
                          className="btn btn-primary"
                          onClick={async () => {
                            const jobId = msg.approval!.jobId;
                            try {
                              await api.post(`jobs/${jobId}/approve`, {});
                              // 先清审批卡；轮询在批准前就在跑，若已超时则在这里重新接上。
                              setMessages((prev) => prev.map((m) => m.id === msg.id
                                ? { ...m, content: "已批准，生成中…", approval: undefined } : m));
                              pollJobMedia(msg.id, jobId);
                            } catch (error) {
                              setMessages((prev) => prev.map((m) => m.id === msg.id
                                ? { ...m, content: `批准失败：${(error as Error).message}` } : m));
                            }
                          }}
                        >
                          批准
                        </button>
                        <button
                          className="btn btn-text"
                          onClick={async () => {
                            const jobId = msg.approval!.jobId;
                            try {
                              await api.post(`jobs/${jobId}/reject`, {});
                              // 拒绝后任务不会再产出：停掉这条任务的轮询，别留长命定时器。
                              stopJobPoll(jobId);
                              // 直出模式用 sending 锁发送按钮；拒绝后必须解锁。
                              if (msg.mode === "direct") setSending(false);
                              setMessages((prev) => prev.map((m) => m.id === msg.id
                                ? { ...m, content: "已拒绝", approval: undefined } : m));
                            } catch (error) {
                              setMessages((prev) => prev.map((m) => m.id === msg.id
                                ? { ...m, content: `拒绝失败：${(error as Error).message}` } : m));
                            }
                          }}
                        >
                          拒绝
                        </button>
                      </div>
                    </div>
                  )}
                  {msg.role === "assistant" && msg.reasoning && (
                    <details className="chat-reasoning">
                      <summary>思考过程</summary>
                      <div className="chat-reasoning-body">{msg.reasoning}</div>
                    </details>
                  )}
                  {msg.content ? (
                    <div className="chat-bubble">
                      <Markdown content={msg.content} />
                    </div>
                  ) : (
                    <div className="chat-bubble chat-thinking">
                      <span className="chat-dot" />
                      <span className="chat-dot" />
                      <span className="chat-dot" />
                    </div>
                  )}

                  {msg.role === "assistant" && msg.tools && msg.tools.length > 0 && (
                    <div className="studio-steps">
                      <div className="studio-steps-head">执行步骤 · {msg.tools.length}</div>
                      {msg.tools.map((tool, index) => (
                        <details className="studio-step" key={index}>
                          <summary>
                            <span className="studio-step-index">{index + 1}</span>
                            <span className="studio-step-name">{TOOL_LABEL[tool.name] ?? tool.name}</span>
                            <span className="studio-step-state">完成 · 查看结果</span>
                          </summary>
                          <pre className="studio-step-result">
                            {JSON.stringify(tool.result ?? {}, null, 2)}
                          </pre>
                        </details>
                      ))}
                    </div>
                  )}

                  {msg.images && msg.images.length > 0 && (
                    <div className="studio-media-grid">
                      {msg.images.map((url, index) => (
                        <img key={index} className="studio-media-image" src={url} alt={`生成图 ${index + 1}`} loading="lazy" />
                      ))}
                    </div>
                  )}
                  {msg.videos && msg.videos.length > 0 && (
                    <div className="studio-media-grid">
                      {msg.videos.map((url, index) => (
                        <video key={index} className="studio-media-video" src={url} controls />
                      ))}
                    </div>
                  )}
                </div>
              </div>
            ))
          )}
        </div>

        {/* 输入条：标签 + 参数 chips + 估价 + 发送 */}
        <div className="studio-composer">
          <div className="studio-composer-top">
            <div className="studio-mode-switch" role="group" aria-label="生成方式">
              <button
                type="button"
                className={genMode === "agent" ? "is-active" : ""}
                onClick={() => setGenMode("agent")}
              >
                Agent 模式
              </button>
              <button
                type="button"
                className={genMode === "direct" ? "is-active" : ""}
                onClick={() => setGenMode("direct")}
              >
                直接生成
              </button>
            </div>
            <span className="studio-muted" style={{ fontSize: 12 }}>
              {genMode === "agent" ? "语言模型拆解需求，自动选模型并调用工具" : "不经过语言模型，按下面的参数直接出图 / 视频"}
            </span>
          </div>
          <textarea
            className="studio-composer-input"
            value={text}
            rows={3}
            placeholder={
              mode === "image"
                ? "描述画面…（Enter 生成，Shift+Enter 换行）"
                : "描述镜头与动作…（Enter 生成，Shift+Enter 换行）"
            }
            disabled={sending}
            onChange={(event) => setText(event.target.value)}
            onKeyDown={(event) => {
              if (event.key === "Enter" && !event.shiftKey) {
                event.preventDefault();
                void send();
              }
            }}
          />

          <div className="studio-composer-row">
            {genMode === "agent" && (
              <div className="studio-field">
                <span>语言模型</span>
                <ModelPicker
                  groups={llmGroups}
                  account={llmService || null}
                  model={llmModel || null}
                  disabled={sending}
                  onPick={(account, model) => {
                    setLlmService(account);
                    setLlmModel(model);
                  }}
                  onManage={() => navigate(`/studio/${instanceId}/settings`)}
                  onAdd={() => navigate(`/studio/${instanceId}/settings`)}
                />
              </div>
            )}
            {genMode === "agent" && (
            <label className="studio-field">
              <span>思考强度</span>
              <select value={effort} onChange={(event) => setEffort(event.target.value)}>
                <option value="">默认</option>
                <option value="low">低</option>
                <option value="medium">中</option>
                <option value="high">高</option>
              </select>
            </label>
            )}

            <label className="studio-field">
              <span>媒体模型</span>
              <select value={mediaPick} onChange={(event) => pickMedia(event.target.value)}>
                <option value="">默认{mode === "image" ? "图片" : "视频"}模型</option>
                {mediaModels.map((model) => (
                  <option key={model.key} value={model.key}>
                    {model.label}
                  </option>
                ))}
              </select>
            </label>

            <span className="studio-composer-spacer" />

            {mode === "image" && (
              <div className="studio-chip-group" role="group" aria-label="画幅">
                {RATIOS.map((item) => (
                  <button
                    key={item.key}
                    type="button"
                    className={`studio-chip-btn${ratio === item.key ? " is-active" : ""}`}
                    onClick={() => setRatio(item.key)}
                  >
                    {item.label}
                  </button>
                ))}
              </div>
            )}

            {mode === "image" && (
              <div className="studio-chip-group" role="group" aria-label="张数">
                {[1, 2, 3, 4].map((value) => (
                  <button
                    key={value}
                    type="button"
                    className={`studio-chip-btn${count === value ? " is-active" : ""}`}
                    onClick={() => setCount(value)}
                  >
                    ×{value}
                  </button>
                ))}
              </div>
            )}

            <div className="studio-chip-group" role="group" aria-label="档位">
              <button
                type="button"
                className={`studio-chip-btn${quality === "draft" ? " is-active" : ""}`}
                onClick={() => setQuality("draft")}
              >
                草稿
              </button>
              <button
                type="button"
                className={`studio-chip-btn${quality === "final" ? " is-active" : ""}`}
                onClick={() => setQuality("final")}
              >
                正式
              </button>
            </div>

            <span className="studio-estimate" title="按所选模型与参数预估">
              ≈ {estimate != null ? `¥${(estimate / 100).toFixed(2)}` : "—"}
            </span>

            <button className="btn btn-raised studio-send" onClick={() => void send()} disabled={sending || !text.trim()}>
              {sending ? "生成中…" : genMode === "direct" ? "生成" : "发送"}
              {!sending && <ArrowForwardIcon size={16} />}
            </button>
          </div>
        </div>
      </div>
    </div>
  );
}
