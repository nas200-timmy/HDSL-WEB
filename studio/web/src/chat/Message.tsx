import { useEffect, useMemo, useRef, useState } from "react";
import { api, Asset, fmtCents } from "../api";
import Markdown from "../components/Markdown";
import Icon from "../components/ui/Icon";
import { useToast } from "../components/ui";

export interface ToolEvent {
  name: string;
  result: Record<string, unknown>;
}

export interface DisplayMessage {
  id?: string;
  role: "user" | "assistant";
  content: string;
  reasoning?: string;
  tools?: ToolEvent[];
}

/** 流式 Markdown 节流：每 120ms 更新一次，长回复不用每 delta 重排。 */
function useStreamText(value: string, streaming: boolean, intervalMs = 120): string {
  const [shown, setShown] = useState(value);
  const latest = useRef(value);
  latest.current = value;
  useEffect(() => {
    if (!streaming) {
      setShown(value);
      return;
    }
    setShown(value);
    const timer = window.setInterval(() => {
      setShown((previous) => (previous === latest.current ? previous : latest.current));
    }, intervalMs);
    return () => window.clearInterval(timer);
  }, [streaming, intervalMs]);
  return streaming ? shown : value;
}

function Reasoning({ text, live }: { text: string; live: boolean }) {
  const [expanded, setExpanded] = useState(live);
  useEffect(() => {
    if (live) setExpanded(true);
  }, [live]);
  return (
    <div className="chat-thinking-block">
      <button
        type="button"
        className="chat-thinking-head"
        onClick={() => setExpanded((value) => !value)}
      >
        <span>{live ? "思考中" : "思考过程"}</span>
        <span className="dim">{text.length} 字</span>
        <span className="chat-thinking-toggle">{expanded ? "收起" : "展开"}</span>
      </button>
      {expanded && <div className="chat-thinking-body">{text}</div>}
    </div>
  );
}

/** image_generate 的工具卡：显示任务状态，完成后再把产物图拉进来。 */
function JobTool({ result }: { result: Record<string, unknown> }) {
  const toast = useToast();
  const jobId = result.jobId ? String(result.jobId) : null;
  const [state, setState] = useState(result.state ? String(result.state) : "");
  const [assets, setAssets] = useState<Asset[]>([]);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [queue, setQueue] = useState<number | null>(null);

  useEffect(() => {
    if (!jobId) return;
    let stopped = false;
    let timer: number | undefined;
    const poll = async () => {
      try {
        const job = await api.get<{
          state: string;
          errorMessage?: string | null;
          queuePosition?: number | null;
        }>(`jobs/${jobId}`);
        if (stopped) return;
        setState(job.state);
        setQueue(job.queuePosition ?? null);
        if (job.state === "DONE") {
          const list = await api.get<Asset[]>(`assets?job=${jobId}&limit=8`);
          if (!stopped) setAssets(list);
          return;
        }
        if (["FAILED", "CANCELLED", "REJECTED", "BLOCKED"].includes(job.state)) {
          setError(job.errorMessage ?? null);
          return;
        }
      } catch {
        /* 任务可能刚被清理，安静停止 */
      }
      timer = window.setTimeout(poll, 2500);
    };
    void poll();
    return () => {
      stopped = true;
      if (timer) window.clearTimeout(timer);
    };
  }, [jobId]);

  const decide = async (action: "approve" | "reject") => {
    if (!jobId) return;
    setBusy(true);
    try {
      const job = await api.post<{ state: string }>(`jobs/${jobId}/${action}`);
      setState(job.state);
      toast(action === "approve" ? "ok" : "info", action === "approve" ? "已批准，入队" : "已拒绝");
    } catch (error) {
      toast("error", error instanceof Error ? error.message : "操作失败");
    } finally {
      setBusy(false);
    }
  };

  const label =
    state === "AWAITING_APPROVAL"
      ? "待审批"
      : state === "QUEUED"
        ? queue != null && queue > 0 ? `排队中 · 第 ${queue} 位` : "排队中"
        : state === "RUNNING"
          ? "生成中"
          : state === "DONE"
            ? "已完成"
            : state === "FAILED"
              ? "失败"
              : state === "BLOCKED"
                ? "未通过审核"
                : state === "REJECTED"
                  ? "已拒绝"
                  : state || "已提交";

  return (
    <div className="chat-tool-card">
      <div className="chat-tool-head">
        <span className="chat-tool-icon">{result.kind === "T2V" ? "影" : "图"}</span>
        <span className="chat-tool-title">
          {result.kind === "T2V" ? "生成视频" : "生成图片"}
        </span>
        <span className="chat-tool-detail">
          {result.provider ? `${String(result.provider)}/${String(result.model ?? "")} · ` : ""}
          {result.n ? `×${String(result.n)}` : ""}
          {result.costCents !== undefined ? ` · ${fmtCents(Number(result.costCents))}` : ""}
          {" · "}
          {label}
        </span>
        {state === "AWAITING_APPROVAL" && (
          <span className="chat-tool-actions">
            <button type="button" className="btn btn-sm btn-primary" disabled={busy} onClick={() => void decide("approve")}>
              批准
            </button>
            <button type="button" className="btn btn-sm btn-danger" disabled={busy} onClick={() => void decide("reject")}>
              拒绝
            </button>
          </span>
        )}
      </div>
      {assets.length > 0 && (
        <div className="chat-tool-assets">
          {assets.map((asset) =>
            asset.mime.startsWith("video/") || asset.mime.startsWith("audio/") ? (
              <a
                key={asset.id}
                className="chat-tool-file"
                href={`api/assets/${asset.id}/file`}
                target="_blank"
                rel="noreferrer"
              >
                {asset.mime.split("/")[0]} · {asset.mime.split("/")[1]}
              </a>
            ) : (
              <a key={asset.id} href={`api/assets/${asset.id}/file`} target="_blank" rel="noreferrer">
                <img src={`api/assets/${asset.id}/thumb`} alt={asset.prompt ?? ""} loading="lazy" />
              </a>
            )
          )}
        </div>
      )}
      {error && <div className="chat-tool-error">{error.slice(0, 400)}</div>}
    </div>
  );
}

function toolSummary(name: string, result: Record<string, unknown>): string {
  if (name === "image_generate") return "";
  if (name === "prompt_enhance") return "已改写成结构化提示词";
  if (name === "asset_search") return `${result.count ?? 0} 个结果`;
  if (name === "asset_view") {
    const size = result.width && result.height ? `${result.width}×${result.height}` : "";
    const vision = result.visionAttached === true ? "已附图像" : "模型无视觉能力";
    return [size, vision].filter(Boolean).join(" · ");
  }
  if (name === "style_apply") return String(result.name ?? result.style ?? "样式档案");
  if (name === "character_apply") return String(result.name ?? "角色卡");
  if (name === "storyboard_plan") return `${(result.scenes as unknown[])?.length ?? 0} 个分镜`;
  if (name === "shell_exec") {
    if (result.error === "permission_denied") return "被权限拒绝";
    return String(result.command ?? result.stdout ?? "命令已执行").slice(0, 80);
  }
  if (result.error) return String(result.message ?? result.error).slice(0, 80);
  return "";
}

function runningDetail(name: string, args: Record<string, unknown>): string {
  if (name === "image_generate") {
    const target = [args.provider, args.model].filter(Boolean).join("/");
    if (target) return target;
    return String(args.prompt ?? "").slice(0, 60);
  }
  if (name === "shell_exec") return String(args.command ?? "").slice(0, 80);
  if (name === "asset_search") return String(args.query ?? args.q ?? "").slice(0, 60);
  if (name === "asset_view") return String(args.assetId ?? "").slice(0, 40);
  if (name === "storyboard_plan") return String(args.brief ?? args.topic ?? "").slice(0, 60);
  return String(args.prompt ?? args.query ?? "").slice(0, 60);
}

function ToolCard({ tool }: { tool: ToolEvent }) {
  if (tool.result.running) {
    const args = (tool.result.args ?? {}) as Record<string, unknown>;
    return (
      <div className="chat-tool-card plain running">
        <span className="chat-tool-icon">工</span>
        <span className="chat-tool-title">{tool.name}</span>
        <span className="chat-tool-detail">调用中… {runningDetail(tool.name, args)}</span>
      </div>
    );
  }
  if (tool.result.jobId) {
    return <JobTool result={tool.result} />;
  }
  const summary = toolSummary(tool.name, tool.result);
  const note = tool.result.note ? String(tool.result.note) : "";
  return (
    <div className="chat-tool-card plain">
      <span className="chat-tool-icon">工</span>
      <span className="chat-tool-title">{tool.name}</span>
      {summary && <span className="chat-tool-detail">{summary}</span>}
      {note && <span className="chat-tool-note">{note}</span>}
    </div>
  );
}

/** 一条消息：用户右侧、助手左侧；助手带头像、思考过程与工具卡。 */
export default function Message({
  message,
  streaming,
}: {
  message: DisplayMessage;
  streaming?: boolean;
}) {
  const shown = useStreamText(message.content, !!streaming);
  const tools = useMemo(() => message.tools ?? [], [message.tools]);

  if (message.role === "user") {
    return (
      <div className="chat-msg user">
        <div className="chat-msg-body">
          <div className="chat-bubble user">{message.content}</div>
        </div>
      </div>
    );
  }

  return (
    <div className="chat-msg assistant">
      <div className="chat-msg-avatar">艺</div>
      <div className="chat-msg-body">
        <div className="chat-msg-name">美术 agent</div>
        {message.reasoning && <Reasoning text={message.reasoning} live={!!streaming && !message.content} />}
        {tools.length > 0 && (
          <div className="chat-tool-list">
            {tools.map((tool, index) => (
              <ToolCard key={index} tool={tool} />
            ))}
          </div>
        )}
        {message.content ? (
          <div className="chat-bubble">
            <Markdown text={shown} />
            {streaming && <span className="chat-cursor" />}
          </div>
        ) : streaming ? (
          <div className="chat-bubble chat-thinking">
            <span className="chat-dot" />
            <span className="chat-dot" />
            <span className="chat-dot" />
          </div>
        ) : null}
      </div>
    </div>
  );
}

export function NewSessionHero({ onPick }: { onPick: (prompt: string) => void }) {
  const ideas = [
    { title: "写一段分镜", sub: "把短片需求拆成镜头逐镜生成", prompt: "帮我写一个 15 秒短片的分镜，主题是：" },
    { title: "优化提示词", sub: "中文口语 → 结构化出图提示词", prompt: "帮我把下面的描述优化成出图提示词：" },
    { title: "找参考素材", sub: "在素材库按主题/风格检索", prompt: "在素材库里找一些可以参考的素材，主题是：" },
    { title: "批量出图", sub: "同一角色，不同场景试探方向", prompt: "用同一个角色，生成一组不同场景的草图：" },
  ];
  return (
    <div className="chat-hero">
      <div className="chat-hero-avatar">艺</div>
      <h1>美术 agent</h1>
      <p className="dim">说一句中文想法，我来拆需求、选模型、出图或视频，产物自动归档到素材库。</p>
      <div className="chat-hero-grid">
        {ideas.map((idea) => (
          <button key={idea.title} type="button" className="chat-hero-card" onClick={() => onPick(idea.prompt)}>
            <span className="chat-hero-title">
              <Icon name="pen" />
              {idea.title}
            </span>
            <span className="chat-hero-sub">{idea.sub}</span>
          </button>
        ))}
      </div>
    </div>
  );
}
