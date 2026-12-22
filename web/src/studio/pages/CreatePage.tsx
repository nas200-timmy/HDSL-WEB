// Studio 创作页——面板聊天布局：左侧会话栏、右侧消息流、底部结构化输入条。
// 输入条保留旧 Studio 的“画幅 / 张数 / 草稿正式 / 估价”，分段控件沿用面板样式。

import { useCallback, useEffect, useLayoutEffect, useRef, useState } from "react";
import { useNavigate } from "react-router-dom";
import { StudioSecondary, useStudio, useStudioMobile } from "../StudioContext";
import { ChatAvatar, useChatAvatars } from "../ChatAvatar";
import {
  ToolApprovalDock,
  type ApprovalChoice,
  type ToolApprovalRequest,
} from "../ToolApprovalDock";
import {
  assetList,
  fmtCents,
  llmModels,
  modelsFor,
  providerLabel,
  streamChat,
  type Asset,
  type ChatSession,
  type ChatSessionDetail,
  type Job,

  type LlmProfileInfo,
  type ProviderInfo,
} from "../studioApi";
import {
  chatAttachmentDownloadUrl,
  chatAttachmentText,
  chatAttachmentUrl,
  uploadChatAttachment,
} from "../studioApi";
import type {
  ChatAttachment, ChatModelCapabilities, ChatModelInfo, ChatSearchHit, ChatSearchStatus,
} from "../../types";
import { api as panelApi } from "../../api";
import {
  isJobArtifact, jobMediaGroups, mediaFromAssets, messageMedia,
  type JobMedia, type JobMediaGroup,
} from "../jobMedia";
import { MediaViewer, type MediaViewerItem } from "../MediaViewer";
import { MediaModelPicker, type MediaModelOption } from "../MediaModelPicker";
import { ShellStep, shellCommandSummary, shellStepState } from "../ShellStep";
import { copyText, markdownToPlainText } from "../copyText";
import {
  AssistantTimeline, dropUnstartedTools, parseTimeline, prepareTimelineTool,
  pushTimelineText, settleTimelineTool, startTimelineTool, type TimelineEntry,
} from "../AssistantTimeline";
import { AttachmentChips } from "../../pages/chat/AttachmentChips";
import { AttachmentPreview } from "../../pages/chat/AttachmentPreview";
import { readAttachmentPreview } from "../../pages/chat/attachmentPreviewSetting";
import { isImageFile, prepareImage } from "../../pages/chat/attachmentFiles";
import {
  CHAT_ATTACHMENT_ACCEPT,
  LONG_TEXT_ATTACH_CHARS,
  MAX_ATTACHMENTS,
  TEXT_PAGE_MAX_CHARS,
  maxAttachmentBytes,
} from "../../pages/chat/attachmentLimits";
import {
  AddIcon,
  ArrowForwardIcon,
  AttachFileIcon,
  CloseIcon,
  EditIcon,
  MoreVertIcon,
  SearchIcon,
  StyleIcon,
  TuneIcon,
} from "../../components/icons";
import { PopupItem, PopupMenu, PopupSep } from "../../components/PopupMenu";
import { Markdown } from "../../pages/chat/Markdown";
import { ModelPicker, type ModelGroup } from "../../pages/chat/ModelPicker";

/// 一条待审批任务：单任务时 index/total 都是 1；分镜/批量工具会一次推多条。
interface ApprovalTask {
  jobId: string;
  prompt?: string;
  model?: string;
  costEstimate?: number;
  /// 批量结果里的位置（1 起）与总数，用来合成批量审批卡。
  index?: number;
  total?: number;
  /// 分镜号（storyboard_plan 的场景序号）；没有时退回 index。
  shot?: number;
}

interface DisplayMessage {
  id: string;
  role: "user" | "assistant";
  content: string;
  /// 这条用户输入走的是哪条路：Agent 对话还是直接生成。
  /// 直出消息现在也落会话，读回来靠 tool_calls_json 里的 direct 标记识别。
  mode?: "agent" | "direct";
  reasoning?: string;
  /// 同一消息里的待审批任务合成一张卡；逐条批准/拒绝后从这里移除。
  approvals?: ApprovalTask[];
  /// pending=true 表示这一步刚开始跑（tool_start 到了、结果还没回来）：
  /// 让它先出现在时间线上，别等跑完才冒出来。
  tools?: { name: string; result: Record<string, unknown>; pending?: boolean;
            args?: Record<string, unknown> }[];
  /// 工具轮次进度（第几轮 / 上限）：长排查时让用户知道还在跑，不是卡死。
  round?: { round: number; max: number };
  /// 正文/思考/工具按发生顺序的时间线；有它就按交错方式渲染。
  timeline?: TimelineEntry[];
  /// 输入条附件（图片/视频/文本）与这条消息的关联；刷新后由服务端读回。
  attachments?: ChatAttachment[];
  images?: string[];
  videos?: string[];
  /// 直出任务 id：既用于刷新后从 directHistory 兜底去重，也方便排查。
  directJobId?: string;
  /// 用户主动停止：保留已生成的部分，单独标「已停止」，不再当生成中。
  stopped?: boolean;
  /// 这条消息涉及的全部任务（流式 tool/approval 事件累积；刷新后由服务端带回）。
  jobIds?: string[];
  /// jobId → 该任务 DONE 后的产物；一个任务一组，轮询完成时整组替换。
  jobMedia?: Record<string, JobMedia>;
}

/// 服务端落库的消息 id 是 UUID；前端乐观消息用 `user-`/`assistant-`/`direct-` 前缀。
function isServerMessageId(id: string): boolean {
  return /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(id);
}

function lastIndexWhere<T>(items: T[], match: (item: T) => boolean): number {
  for (let i = items.length - 1; i >= 0; i--) {
    if (match(items[i])) return i;
  }
  return -1;
}

/// 审批卡里的提示词摘要：压平空白并截断，完整内容留在 title 里。
function promptSummary(text: string | undefined, max = 80): string {
  const flat = (text ?? "").replace(/\s+/g, " ").trim();
  if (!flat) return "（无提示词）";
  return flat.length <= max ? flat : `${flat.slice(0, max)}…`;
}

/// 联网搜索工具返回的来源；面板 hit 形状是 {id,title,url,snippet,site,publishedAt}。
interface SearchSource {
  id?: string;
  title: string;
  url: string;
  snippet?: string;
  site?: string;
  publishedAt?: string;
}

/// 从执行步骤里抽出所有 web_search 结果（可能同一轮搜索多次）。
function searchSourcesOf(
  tools?: { name: string; result: Record<string, unknown> }[]
): SearchSource[] {
  const out: SearchSource[] = [];
  for (const tool of tools ?? []) {
    if (tool.name !== "web_search" && tool.name !== "search_web") continue;
    const raw = tool.result?.results ?? tool.result?.hits;
    if (!Array.isArray(raw)) continue;
    for (const item of raw) {
      if (!item || typeof item !== "object") continue;
      const hit = item as Record<string, unknown>;
      if (typeof hit.url !== "string" || !hit.url) continue;
      out.push({
        id: typeof hit.id === "string" ? hit.id : undefined,
        title: typeof hit.title === "string" && hit.title ? hit.title : hit.url,
        url: hit.url,
        snippet: typeof hit.snippet === "string" ? hit.snippet : undefined,
        site: typeof hit.site === "string" ? hit.site : undefined,
        publishedAt: typeof hit.publishedAt === "string"
          ? hit.publishedAt
          : typeof hit.publishedDate === "string" ? hit.publishedDate : undefined,
      });
    }
  }
  return out;
}

/// 本轮搜索用的服务商（博查 / DeepSeek…），来自 web_search 结果里的 providerName。
function searchProviderOf(
  tools?: { name: string; result: Record<string, unknown> }[]
): string | null {
  for (const tool of tools ?? []) {
    if (tool.name !== "web_search" && tool.name !== "search_web") continue;
    const name = tool.result?.providerName ?? tool.result?.provider;
    if (typeof name === "string" && name) return name;
  }
  return null;
}

/// 与面板 MessageItem 同一套引用替换：短 id / 展示序号都能落到真实 URL。
function citationMap(sources: SearchSource[]): Record<string, string> {
  const map: Record<string, string> = {};
  sources.forEach((source, index) => {
    if (source.id) map[source.id] = source.url;
    map[String(index + 1)] = source.url;
  });
  return map;
}

/// 直出消息写在 tool_calls_json 里的标记：{"direct":true,"jobId":...,"assets":[...]}
interface DirectMarker {
  direct?: boolean;
  jobId?: string;
  assets?: { id: string; kind?: string }[];
}

/// 审批占位文案（等待批准/已批准…）不应盖掉 agent 的正文；只有正文为空
/// 或本来就是占位时，才把它换成结果提示。
function isApprovalPlaceholder(content: string): boolean {
  const text = content.trim();
  return text === "" || text.startsWith("等待批准")
    || text.startsWith("已批准，生成中") || text.startsWith("已全部批准")
    || text.startsWith("已拒绝") || text.startsWith("已全部拒绝");
}

const TOOL_LABEL: Record<string, string> = {
  image_generate: "生成图片",
  video_generate: "生成视频",
  prompt_enhance: "优化提示词",
  web_search: "联网搜索",
  asset_search: "检索素材",
  asset_view: "查看素材",
  style_apply: "套用风格",
  character_apply: "套用角色",
  style_create: "创建风格档案",
  character_create: "创建角色卡",
  storyboard_plan: "拆解分镜",
  shell_exec: "执行命令",
};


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
  type ToolLine = { name: string; result: Record<string, unknown> };
  try {
    const parsed = JSON.parse(raw) as ToolLine[] | { tools?: ToolLine[] };
    if (Array.isArray(parsed)) return parsed;
    // 新版 assistant 消息把工具步骤放进 {"direct":false,"jobId":...,"tools":[...]}。
    return Array.isArray(parsed?.tools) ? parsed.tools : [];
  } catch {
    return [];
  }
}

/// 直出消息的标记是 JSON 对象（agent 消息的 toolCalls 是数组），两者不会混淆。
function parseDirectMarker(raw: string | null | undefined): DirectMarker | null {
  if (!raw) return null;
  try {
    const parsed = JSON.parse(raw) as DirectMarker;
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) return null;
    return parsed.direct ? parsed : null;
  } catch {
    return null;
  }
}

/// 面板没给能力时的保守值：布尔全 false，且与面板 unknown 同口径。
const UNKNOWN_LLM_CAPS: ChatModelCapabilities = {
  vision: false, files: false, reasoning: false, tools: false,
  maxContext: 32768, maxOutput: 4096, source: "unknown",
};

/// 选择器数据：面板账户直接用交接里的模型 + 能力；本地服务退回默认模型。
function modelsOf(service: LlmProfileInfo): ChatModelInfo[] {
  if (service.models && service.models.length > 0) return service.models;
  if (!service.model) return [];
  return [{ id: service.model, capabilities: service.capabilities ?? UNKNOWN_LLM_CAPS }];
}

/// 消息里的图片/视频：桌面网格，窄屏多图横向 scroll-snap 轮播 + 页码。
function MessageImageGrid({
  urls,
  mobile,
  onOpen,
}: {
  urls: string[];
  mobile: boolean;
  onOpen: (index: number) => void;
}) {
  const trackRef = useRef<HTMLDivElement | null>(null);
  const [active, setActive] = useState(0);
  // 新一批产物 / 切换桌面/手机版式时回到第一张，别让页码停在上一次的 4/4。
  useEffect(() => {
    setActive(0);
    if (trackRef.current) trackRef.current.scrollLeft = 0;
  }, [mobile, urls.join("|")]);
  if (urls.length === 0) return null;
  const trackIndex = () => {
    const el = trackRef.current;
    if (!el) return;
    const center = el.scrollLeft + el.clientWidth / 2;
    let best = 0;
    let bestDistance = Number.POSITIVE_INFINITY;
    for (let index = 0; index < el.children.length; index += 1) {
      const tile = el.children[index] as HTMLElement;
      const tileCenter = tile.offsetLeft + tile.offsetWidth / 2;
      const distance = Math.abs(tileCenter - center);
      if (distance < bestDistance) {
        bestDistance = distance;
        best = index;
      }
    }
    setActive(best);
  };
  return (
    <div className="studio-media-carousel">
      <div
        ref={trackRef}
        className={`studio-media-grid${mobile && urls.length > 1 ? " is-carousel" : ""}${
          urls.length === 1 ? " is-single" : ""
        }`}
        onScroll={mobile && urls.length > 1 ? trackIndex : undefined}
      >
        {urls.map((url, index) => (
          <button
            key={url}
            type="button"
            className="studio-media-tile"
            title={`查看第 ${index + 1} 张`}
            onClick={() => onOpen(index)}
          >
            <img
              className="studio-media-image"
              src={url}
              alt={`生成图 ${index + 1}`}
              loading="lazy"
            />
          </button>
        ))}
      </div>
      {mobile && urls.length > 1 && (
        <span className="studio-media-page">{active + 1}/{urls.length}</span>
      )}
    </div>
  );
}

function assetIdFromUrl(url: string): string | null {
  const match = url.match(/\/api\/assets\/([^/?#]+)\/file/);
  return match ? decodeURIComponent(match[1]) : null;
}

function itemFallbackId(url: string): string {
  return assetIdFromUrl(url) ?? url;
}

/// 单个任务（一个 job）的产物：图片网格/轮播 + 视频缩略图。
function MessageMediaGroupView({
  group,
  mobile,
  posterOf,
  onOpen,
}: {
  group: JobMediaGroup;
  mobile: boolean;
  posterOf: (url: string) => string | undefined;
  onOpen: (urls: string[], kinds: ("image" | "video")[], index: number) => void;
}) {
  const { images, videos } = group.media;
  const urls = [...images, ...videos];
  const kinds = [
    ...images.map(() => "image" as const),
    ...videos.map(() => "video" as const),
  ];
  return (
    <>
      {images.length > 0 && (
        <MessageImageGrid
          urls={images}
          mobile={mobile}
          onOpen={(index) => onOpen(urls, kinds, index)}
        />
      )}
      {videos.length > 0 && (
        <div className="studio-media-grid">
          {videos.map((url, index) => (
            <button
              key={url}
              type="button"
              className="studio-media-tile is-video"
              title="打开视频查看器"
              onClick={() => onOpen(urls, kinds, images.length + index)}
            >
              <video
                src={url}
                poster={posterOf(url)}
                preload="metadata"
                muted
                playsInline
              />
              <span className="studio-media-play">▶</span>
            </button>
          ))}
        </div>
      )}
    </>
  );
}

/// 一条消息的产物区：按 jobId 分段；最新一组展开，旧批次折叠进「历史生成」。
function MessageMediaBlock({
  msg,
  mobile,
  posterOf,
  onOpen,
}: {
  msg: DisplayMessage;
  mobile: boolean;
  posterOf: (url: string) => string | undefined;
  onOpen: (urls: string[], kinds: ("image" | "video")[], index: number) => void;
}) {
  const groups = jobMediaGroups(msg);
  if (groups.length === 0) {
    const legacy = messageMedia(msg);
    if (legacy.images.length === 0 && legacy.videos.length === 0) return null;
    return (
      <MessageMediaGroupView
        group={{ jobId: "legacy", order: 1, media: legacy }}
        mobile={mobile}
        posterOf={posterOf}
        onOpen={onOpen}
      />
    );
  }
  const latest = groups[groups.length - 1];
  const older = groups.slice(0, -1);
  return (
    <div className="studio-media-groups">
      {older.length > 0 && (
        <details className="studio-media-history">
          <summary>历史生成 · {older.length} 批</summary>
          {older.map((group) => (
            <div className="studio-media-group" key={group.jobId}>
              <div className="studio-media-group-head">第 {group.order} 次生成</div>
              <MessageMediaGroupView
                group={group}
                mobile={mobile}
                posterOf={posterOf}
                onOpen={onOpen}
              />
            </div>
          ))}
        </details>
      )}
      <div className="studio-media-group is-latest">
        {groups.length > 1 && (
          <div className="studio-media-group-head">最新生成 · 第 {latest.order} 次</div>
        )}
        <MessageMediaGroupView
          group={latest}
          mobile={mobile}
          posterOf={posterOf}
          onOpen={onOpen}
        />
      </div>
    </div>
  );
}


export default function StudioCreatePage() {
  const { api, instanceId } = useStudio();
  const navigate = useNavigate();
  const isMobile = useStudioMobile();

  // 联网搜索用的是面板的服务：读一次状态，让开关能说清搜的是哪家、配没配 key。
  useEffect(() => {
    let alive = true;
    panelApi.chat
      .searchStatus()
      .then((status) => { if (alive) setSearchStatus(status); })
      .catch(() => { if (alive) setSearchStatus(null); });
    return () => { alive = false; };
  }, []);

  const [sessions, setSessions] = useState<ChatSession[]>([]);
  const [sessionId, setSessionId] = useState<string | null>(null);
  /// 面板「聊天设置 → 联网搜索」的状态：用哪个服务商、配没配 key。
  /// Studio 自己不管搜索 key，这里只读出来告诉用户搜的是什么。
  const [searchStatus, setSearchStatus] = useState<ChatSearchStatus | null>(null);
  /// 手机端：生成参数收进右侧滑出抽屉。
  const [paramsOpen, setParamsOpen] = useState(false);
  /// 消息里的图片/视频用与素材页同一个全屏查看器打开。
  const [messageViewer, setMessageViewer] = useState<{ items: MediaViewerItem[]; index: number } | null>(null);
  /// 素材详情缓存：同一张图反复点开不重复请求。
  const assetDetailCache = useRef<Map<string, Asset | null>>(new Map());
  /// 用户消息操作行：复制后的短暂反馈。
  const [copiedMessageId, setCopiedMessageId] = useState<string | null>(null);
  const composerRef = useRef<HTMLTextAreaElement | null>(null);
  /// 会话级联网搜索开关；agent 在这个会话里据此看到 web_search。
  const [webSearch, setWebSearch] = useState(false);
  /// 这一轮用哪个搜索源；null = 跟随面板默认。与面板聊天一样按请求带，不落会话库。
  const [searchProvider, setSearchProvider] = useState<string | null>(
    () => localStorage.getItem("studio.searchProvider") || null
  );
  const [searchMenu, setSearchMenu] = useState<HTMLElement | null>(null);
  const [messages, setMessages] = useState<DisplayMessage[]>([]);
  const [directHistory, setDirectHistory] = useState<DisplayMessage[]>([]);
  const [text, setText] = useState("");
  const [sending, setSending] = useState(false);
  /// 这一轮不是本页面发起的（刷新/换设备进来的）：服务端还在跑，跟着读。
  const [remoteStreaming, setRemoteStreaming] = useState(false);
  /// 等人工授权的工具调用（shell 敏感命令）。卡在输入框上方，键盘可全程操作。
  const [toolApprovals, setToolApprovals] = useState<ToolApprovalRequest[]>([]);
  /// 聊天头像（美术 agent / 你）：没设就画默认图标与「你」。
  const { avatarState } = useChatAvatars(api);
  /// 正在提交批准/拒绝的任务 id：按钮据此禁用，避免连点重复请求。
  const [approvalBusy, setApprovalBusy] = useState<Set<string>>(new Set());
  const [mode, setMode] = useState<"image" | "video">("image");
  const [genMode, setGenMode] = useState<"agent" | "direct">("agent");
  /// 附件沿用面板 Contract：ChatAttachment（id 就是素材 id）。
  const [pending, setPending] = useState<ChatAttachment[]>([]);
  const [preview, setPreview] = useState<ChatAttachment | null>(null);
  const [previewEnabled] = useState(readAttachmentPreview);
  const [uploading, setUploading] = useState(false);
  const [composing, setComposing] = useState(false);
  const [attachError, setAttachError] = useState<string | null>(null);
  /// 长文本转附件时把原文留在本地，发送时并进 prompt（面板是把附件交给聊天后端）。
  const attachmentTexts = useRef<Map<string, string>>(new Map());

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

  /// 会话操作（重命名/撤回/分叉/重新生成）失败时的提示；成功时自动清掉。
  const [actionError, setActionError] = useState<string | null>(null);
  /// 会话列表里的行内重命名。
  const [renamingId, setRenamingId] = useState<string | null>(null);
  const [renameDraft, setRenameDraft] = useState("");
  /// 消息「更多」菜单：锚点是那条消息的按钮，弹出后由 PopupMenu 定位。
  const [messageMenu, setMessageMenu] = useState<{ msgId: string; anchor: HTMLElement } | null>(null);
  /// 会话列表项的「更多」菜单（重命名 / 删除）。
  const [sessionMenu, setSessionMenu] = useState<{ sessionId: string; anchor: HTMLElement } | null>(null);
  /// 行内重命名的一次性提交锁：Enter 与 blur 都会触发，不能重名提交两次。
  const renameDone = useRef(false);

  const abortRef = useRef<AbortController | null>(null);
  /// 当前这一轮生成：停止时据此 abort 流或停掉直出轮询，并标记对应消息。
  const activeRef = useRef<{
    kind: "agent" | "direct";
    msgId: string;
    jobId?: string;
    conversationId?: string | null;
  } | null>(null);
  /// 已点过「停止」的消息：直出轮询/异步回调看到后不再覆盖「已停止」。
  const stoppedMessages = useRef<Set<string>>(new Set());
  /// 直出的「已停止」消息只落库一次，避免停止与轮询回调重复写入。
  const stoppedPersisted = useRef<Set<string>>(new Set());
  const scrollRef = useRef<HTMLDivElement | null>(null);
  /// 跟滚开关：用户往上翻就交出滚动权，拖回末尾才恢复；流式期间不再硬拽。
  const followRef = useRef(true);
  /// 跟滚写入的 scrollTop：onScroll 里用它区分「程序跟滚」和「用户滚动」。
  const expectedTopRef = useRef(0);
  /// 上次内容高度：收缩（思考/工具组收起）时当帧贴底，修正在 paint 之前完成。
  const lastHeightRef = useRef(0);
  const fileRef = useRef<HTMLInputElement | null>(null);
  /// 直出新建的会话要跳过紧接着的那次消息重载：本地已经先把用户消息和
  /// 「已提交」占位画出来了，而服务端此刻可能才只写了一条用户消息。
  const directSessionRef = useRef<string | null>(null);
  const timers = useRef<number[]>([]);
  /// jobId → 轮询定时器：批准/拒绝时能精确停掉对应任务，不用碰别的消息。
  const jobTimers = useRef<Map<string, number>>(new Map());
  /// 已批准/拒绝的 jobId：同一条流里迟到的重复 approval 事件不再把卡加回来。
  const settledApprovals = useRef<Set<string>>(new Set());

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
      const configuredServices = all.filter((item) => item.configured);
      // 面板账户的模型与能力随启动交接到达，首屏直接渲染，不再逐个账户
      // 请求 /models，也不查 models.dev。
      setLlmGroups(configuredServices.map((service) => ({
        name: service.id,
        label: service.label || service.id,
        vendor: service.panel ? "panel" : "local",
        models: modelsOf(service),
      })));
      // 只有 Studio 自己配置的服务在缓存清单为空时才后台补一次；补完合并
      // 回对应分组，不覆盖面板账户已经渲染好的数据。
      const localMissing = configuredServices.filter(
        (service) => !service.panel && (service.models?.length ?? 0) === 0
      );
      void Promise.all(localMissing.map(async (service) => {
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
        return { id: service.id, ids };
      })).then((pairs) => {
        if (pairs.length === 0) return;
        setLlmGroups((current) => current.map((group) => {
          const pair = pairs.find((item) => item.id === group.name);
          return pair
            ? { ...group, models: pair.ids.map((id) => ({ id, capabilities: UNKNOWN_LLM_CAPS })) }
            : group;
        }));
      }).catch(() => {});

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

  // 回到桌面宽度时收起手机参数抽屉，避免状态残留。
  useEffect(() => {
    if (!isMobile) setParamsOpen(false);
  }, [isMobile]);

  // 直出任务还在跑时切到别的会话：取消「刚建的会话」标记，回来时正常从
  // 服务端读，而不是继续用内存里别的会话的消息。
  useEffect(() => {
    if (directSessionRef.current && directSessionRef.current !== sessionId) {
      directSessionRef.current = null;
    }
  }, [sessionId]);

  /// 工具结果里的图片/视频地址（刷新/实时都走同一套 asset URL）。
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

  /// 服务端会话详情 → 本地消息列表；撤回/分叉/重新生成后都靠它回到服务端真值。
  const applySessionDetail = (detail: ChatSessionDetail) => {
    // 联网搜索开关跟着会话走：切回来时输入条上的按钮保持上次状态。
    setWebSearch(Boolean(detail.webSearch));
    // 会话自己记住的媒体模型要回填输入条：agent 用 media_model 切换过、
    // 或用户上次在这个会话里选过，重新打开时不丢。
    if (detail.mediaProvider && detail.mediaModel) {
      setMediaPick(`${detail.mediaProvider}|${detail.mediaModel}`);
      if (detail.mediaKind === "video") setMode("video");
      else if (detail.mediaKind === "image") setMode("image");
    }
    setMessages(
      (detail.messages ?? [])
        .filter((m) => m.role === "user" || m.role === "assistant")
        .map((m) => {
          const tools = parseTools(m.toolCalls);
          const timeline = parseTimeline(m.toolCalls);
          const media = extractMedia(tools);
          const direct = parseDirectMarker(m.toolCalls);
          // 服务端落库的附件关联：刷新/切会话后气泡里仍有缩略图。
          const attachments = (m.attachments ?? [])
            .map((raw) => {
              const id = raw.assetId ?? raw.id ?? "";
              if (!id) return null;
              return {
                id,
                name: raw.name ?? id,
                mime: raw.mime ?? "",
                kind: raw.kind ?? "image",
                size: raw.size ?? 0,
                extractStatus: "skipped",
                url: chatAttachmentUrl(api, id),
              } as ChatAttachment;
            })
            .filter((item): item is ChatAttachment => item !== null);
          const urlOf = (asset: { id: string }) =>
            api.assetUrl(`api/assets/${asset.id}/file`);
          // 服务端按 jobId 对账出的 assets 是刷新后的主来源；marker/assets
          // 只是旧数据的兜底，同一 URL 去重。
          const serverMedia = (m.assets ?? []).map((asset) => ({
            kind: asset.kind,
            url: urlOf(asset),
          }));
          // 服务端已经按 jobId 对账过就以它为准（含空结果，避免展示已删素材）；
          // 只有在服务端没给 assets 字段时才用 marker 里的旧兜底。
          const directMedia = m.assets == null
            ? (direct?.assets ?? []).map((asset) => ({
                kind: asset.kind ?? "image",
                url: urlOf(asset),
              }))
            : [];
          const allMedia = [...media.images.map((url) => ({ kind: "image", url })),
            ...media.videos.map((url) => ({ kind: "video", url })),
            ...serverMedia, ...directMedia];
          const images = Array.from(new Set(
            allMedia.filter((item) => item.kind !== "video").map((item) => item.url)
          ));
          const videos = Array.from(new Set(
            allMedia.filter((item) => item.kind === "video").map((item) => item.url)
          ));
          const failed = m.jobError != null
            && ["FAILED", "BLOCKED", "REJECTED", "CANCELLED"].includes(m.jobState ?? "");
          const content = failed && !(m.content ?? "").includes(m.jobError!)
            ? `${m.content ?? ""}

生成失败：${m.jobError}`.trim()
            : (m.content ?? "");
          // 审批卡不能只靠流里的 approval 事件：流结束后这里会用服务端消息
          // 覆盖本地消息，卡会跟着消失。服务端在 pendingApprovals 里补回
          // 仍在 AWAITING_APPROVAL 的任务；本页刚批准/拒绝的任务按 settled 跳过。
          // 老消息只有 jobId/jobState 时也兜底出一张单任务卡。
          const pendingForMessage = m.pendingApprovals && m.pendingApprovals.length > 0
            ? m.pendingApprovals
            : m.jobState === "AWAITING_APPROVAL" && m.jobId
              ? [{ jobId: m.jobId }]
              : [];
          const approvals = pendingForMessage
            .filter((item) => item.jobId && !settledApprovals.current.has(item.jobId))
            .map((item) => ({
              jobId: item.jobId,
              prompt: item.prompt ?? "",
              model: item.model || undefined,
              costEstimate: item.costEstimate,
              index: item.index,
              total: item.total,
              shot: item.shot,
            }));
          // 任务 id 全量保留：流式轮询在 reloadSession 之后还要靠它认领消息
          // （乐观消息 id 会被服务端 UUID 换掉）。
          const jobIds = m.jobIds && m.jobIds.length > 0
            ? m.jobIds
            : m.jobId ? [m.jobId] : [];
          // 服务端 jobAssets 已按 jobId 分组；老响应只有第一个 job 的 assets
          // 时退回单组。两者都只在该任务自己的组里渲染，绝不跨 job 混排。
          const jobMedia = jobIds.length === 0
            ? undefined
            : m.jobAssets && Object.keys(m.jobAssets).length > 0
              ? Object.fromEntries(
                  Object.entries(m.jobAssets).map(([jobId, list]) => [
                    jobId,
                    mediaFromAssets(
                      (list ?? []).map((asset) => ({ ...asset, createdAt: 0 })),
                      urlOf
                    ),
                  ])
                )
              : m.assets != null
                ? {
                    [jobIds[0]]: mediaFromAssets(
                      m.assets.map((asset) => ({ ...asset, createdAt: 0 })),
                      urlOf
                    ),
                  }
                : undefined;
          return {
            id: m.id,
            role: m.role as "user" | "assistant",
            mode: m.role === "user" ? (direct ? "direct" as const : "agent" as const) : undefined,
            content,
            reasoning: m.reasoning ?? undefined,
            tools: tools.length > 0 ? tools : undefined,
            timeline: timeline ?? undefined,
            attachments: attachments.length > 0 ? attachments : undefined,
            images: images.length > 0 ? images : undefined,
            videos: videos.length > 0 ? videos : undefined,
            approvals: approvals.length > 0 ? approvals : undefined,
            directJobId: direct?.jobId ?? (direct ? m.jobId ?? undefined : undefined),
            jobIds: jobIds.length > 0 ? jobIds : undefined,
            jobMedia,
          };
        })
    );
  };

  const reloadSession = async (id: string) => {
    try {
      const detail = await api.get<ChatSessionDetail>(`chat/conversations/${id}`);
      applySessionDetail(detail);
      setRemoteStreaming(detail.streaming === true);
    } catch {
      setMessages([]);
      setRemoteStreaming(false);
    }
  };

  /// 把用户的选择送回后端；成功才把卡撤掉，失败留着让用户重试（agent 还在等）。
  const resolveToolApproval = async (
    item: ToolApprovalRequest, choice: ApprovalChoice, reason: string
  ) => {
    const approve = choice === 1 || choice === 2;
    try {
      // 离开工作区时，选项 2 是「允许全部权限，不再管理」：scope=all 会在
      // AgentLoop 里把 agent.shell.sandbox 持久化成 all。普通审批仍按本会话记。
      const outside = item.context?.outsideWorkspace === true;
      await api.post(`approvals/${item.id}/${approve ? "approve" : "reject"}`, {
        scope: choice === 2 ? (outside ? "all" : "session") : "",
        feedback: choice === 4 ? reason : "",
      });
      setToolApprovals((prev) => prev.filter((entry) => entry.id !== item.id));
      // 焦点还给输入框，接着打字。
      composerRef.current?.focus();
    } catch {
      // 卡留着：agent 仍在等这个决定，撤掉就成了永久挂起。
    }
  };

  /// 刷新后找回还挂着的审批：SSE 断了，但服务端那边还在等。
  const refreshToolApprovals = async () => {
    try {
      const res = await api.get<{ approvals?: ToolApprovalRequest[] }>("approvals");
      setToolApprovals(Array.isArray(res.approvals) ? res.approvals : []);
    } catch {
      /* 实例没起时忽略 */
    }
  };

  // 刷新时这一轮还在服务端跑：内容是边流边落库的，跟着读就能看到它继续长，
  // 而不是停在刷新那一刻（以前刷新等于把流式内容整段丢掉）。
  useEffect(() => {
    // 本页面自己发起了新一轮就停手：否则轮询会用服务端快照盖掉本地正在流的消息。
    if (!remoteStreaming || !sessionId || sending) return;
    const timer = window.setInterval(() => {
      void reloadSession(sessionId);
      void refreshToolApprovals();
    }, 1500);
    return () => window.clearInterval(timer);
    // reloadSession 只依赖 api；这里只要「还在跑 + 哪个会话」变化时重启。
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [remoteStreaming, sessionId, sending]);

  useEffect(() => {
    if (!sessionId) {
      setMessages([]);
      return;
    }
    // 直出刚建出来的会话且任务还在跑：本地消息是准的，别让还来不及落库的
    // 服务端结果盖掉（StrictMode 下 effect 会跑两次，不能只跳过一次）。
    if (directSessionRef.current === sessionId) {
      return;
    }
    void reloadSession(sessionId);
    // reloadSession 只依赖 sessionId/api；这里保持与旧逻辑一致的重载时机。
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [sessionId, api]);

  // 切会话/加载历史后要落在最新消息：重置跟滚，滚动交给下面的 effect。
  useEffect(() => {
    followRef.current = true;
    // 审批卡属于具体那一轮；换会话先清掉，还在跑的话轮询会把它找回来。
    setToolApprovals([]);
  }, [sessionId]);

  // 内容收缩（思考/工具组收起、快照替换）时当帧贴底：修正在 paint 之前完成，
  // 用户看不到「先被顶上去、再滑回尾巴」。流式增长交给下面的 rAF 缓动。
  useLayoutEffect(() => {
    const el = scrollRef.current;
    if (!el) return;
    const height = el.scrollHeight;
    const shrank = height < lastHeightRef.current;
    lastHeightRef.current = height;
    if (!followRef.current) return;
    if (!shrank && sending) return;
    el.scrollTop = el.scrollHeight;
    expectedTopRef.current = el.scrollTop;
  }, [messages, sending]);

  // 流式跟滚：只有用户没上翻时，才用 rAF 缓动追尾巴；缩回去（块收起）也平滑
  // 拉回末尾。不用 scroll-behavior: smooth —— 每次 delta 都会重启动画，动画自己
  // 的 scroll 事件又会被当成用户滚动，跟滚于是时断时续，表现为上下拉扯。
  useEffect(() => {
    if (!sending) return;
    let frame = 0;
    const tick = () => {
      const el = scrollRef.current;
      if (el && followRef.current) {
        const distance = el.scrollHeight - el.clientHeight - el.scrollTop;
        if (distance > 0.5) {
          // 越近步长越小，最后一段平滑收尾；最小 1px，避免长尾停在半路。
          el.scrollTop += Math.max(1, distance * 0.35);
          expectedTopRef.current = el.scrollTop;
        } else if (distance < -0.5) {
          // 内容缩回去了（思考/工具组收起），平滑拉回末尾，别硬跳。
          el.scrollTop += distance * 0.35;
          expectedTopRef.current = el.scrollTop;
        }
      }
      frame = requestAnimationFrame(tick);
    };
    frame = requestAnimationFrame(tick);
    return () => cancelAnimationFrame(frame);
    // 只在「有没有在流」时起停；delta 不需要重启循环。
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [sending]);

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

  // ------------------------------------------------------------ 附件

  const removePending = (id: string) => {
    setPending((prev) => prev.filter((item) => item.id !== id));
    attachmentTexts.current.delete(id);
  };

  /// 附件上传复用面板的 /api/chat/attachments 契约（见 studioApi.uploadChatAttachment）：
  /// 图片先按面板规则压到 2048，返回的 id 直接就是 Studio 素材 id。
  const addFiles = async (list: FileList | File[] | null) => {
    if (!list) return;
    setUploading(true);
    setAttachError(null);
    for (const file of Array.from(list)) {
      // 与面板聊天同一个阈值：图片 20MB、其他 50MB。
      const maxBytes = maxAttachmentBytes(isImageFile(file) ? "image/*" : file.type);
      if (file.size > maxBytes) {
        setAttachError(`「${file.name}」超过 ${maxBytes / (1024 * 1024)} MB`);
        continue;
      }
      try {
        const uploaded = await uploadChatAttachment(api, await prepareImage(file));
        setPending((prev) => (prev.length >= MAX_ATTACHMENTS ? prev : [...prev, uploaded]));
      } catch (error) {
        setAttachError(`「${file.name}」上传失败：${(error as Error).message}`);
      }
    }
    setUploading(false);
  };

  /// 长文本粘贴与面板同一条规则：超过 1800 字包成 .txt 附件。
  const uploadText = async (value: string) => {
    const name = `粘贴文本-${value.length}字.txt`;
    const file = new File([value], name, { type: "text/plain" });
    try {
      const uploaded = await uploadChatAttachment(api, file);
      attachmentTexts.current.set(uploaded.id, value);
      setPending((prev) => (prev.length >= MAX_ATTACHMENTS ? prev : [...prev, uploaded]));
    } catch (error) {
      setAttachError(`长文本转附件失败：${(error as Error).message}`);
    }
  };

  const openAttachment = (attachment: ChatAttachment) => {
    if (previewEnabled) setPreview(attachment);
    else window.open(chatAttachmentUrl(api, attachment.id), "_blank", "noopener,noreferrer");
  };

  /// 消息/请求里的附件元数据：与后端 message.attachments_json 同形状。
  const attachmentPayload = (item: ChatAttachment) => ({
    assetId: item.id,
    name: item.name,
    mime: item.mime,
    kind: item.kind,
    size: item.size,
  });

  /// 附件作为参考素材传给生成：视频当首帧（first），图片当主体（subject）。
  const referencesFrom = (items: ChatAttachment[]) =>
    items
      .filter((item) => item.kind === "image" || item.kind === "video")
      .map((item) => ({
        role: item.kind === "video" ? "first" : "subject",
        ...attachmentPayload(item),
      }));

  const attachmentReferences = () => referencesFrom(pending);

  /// 文本附件的内容：发送时并进 prompt，历史里也就带得走。
  const loadAttachmentText = useCallback(
    (id: string, offset: number, limit: number) =>
      chatAttachmentText(api, id, offset, limit),
    [api]
  );

  const collectAttachmentText = async (): Promise<string> => {
    const parts: string[] = [];
    for (const item of pending) {
      if (item.kind !== "text") continue;
      let value = attachmentTexts.current.get(item.id);
      if (value == null) {
        try {
          value = (await chatAttachmentText(api, item.id, 0, TEXT_PAGE_MAX_CHARS)).text;
        } catch {
          value = "";
        }
      }
      if (value) parts.push(`\n\n【附件：${item.name}】\n${value}`);
    }
    return parts.join("");
  };

  /// 直出消息落会话（message 表），刷新后还能看到。
  const persistMessage = async (
    conversationId: string,
    role: "user" | "assistant",
    content: string,
    marker?: DirectMarker,
    attachments?: ChatAttachment[]
  ) => {
    try {
      await api.post(`chat/conversations/${conversationId}/messages`, {
        role,
        content,
        ...(marker ? { toolCallsJson: JSON.stringify(marker) } : {}),
        ...(attachments && attachments.length > 0
          ? { attachments: attachments.map(attachmentPayload) }
          : {}),
      });
    } catch {
      /* 落档失败不影响本地展示；directHistory 仍能兜底 */
    }
  };

  /// 直出第一次发送时才建会话；已有会话直接复用。
  const ensureDirectSession = async (prompt: string): Promise<string | null> => {
    if (sessionId) return sessionId;
    try {
      const created = await api.post<{ id: string }>("chat/conversations", {
        title: prompt.slice(0, 24) || "新创作",
      });
      directSessionRef.current = created.id;
      setSessionId(created.id);
      await loadSessions();
      return created.id;
    } catch {
      return null;
    }
  };

  // ------------------------------------------------------------ 交互

  /// 联网搜索用的是面板的哪个服务商：providers 里有中文名，退化时用 id。
  const activeSearchProvider = searchProvider ?? searchStatus?.provider ?? null;
  const searchProviderName = searchStatus
    ? searchStatus.providers?.find((item) => item.id === activeSearchProvider)?.name
      ?? activeSearchProvider
    : null;
  const searchToggleTitle = searchStatus == null
    ? "联网搜索：走面板「聊天设置 → 联网搜索」的服务与 key"
    : !searchStatus.configured
      ? `联网搜索未配置：${searchProviderName ?? "面板搜索"} 还没有 key，`
        + "到面板「聊天设置 → 联网搜索」填一个才能搜"
      : webSearch
        ? `当前搜索源：${searchProviderName}（最多 ${searchStatus.maxResults} 条）；`
          + "点击更换或关闭"
        : `开启联网搜索：agent 走${searchProviderName}搜索（最多 `
          + `${searchStatus.maxResults} 条）`;

  /// 选一个搜索源：记住选择并确保开关是开的。null = 关闭联网搜索。
  const pickSearchProvider = (id: string | null) => {
    if (id === null) {
      if (webSearch) toggleWebSearch();
      return;
    }
    setSearchProvider(id);
    try {
      localStorage.setItem("studio.searchProvider", id);
    } catch {
      /* 存储被禁用也不影响本次选择 */
    }
    if (!webSearch) toggleWebSearch();
  };

  /// 联网搜索开关：立即更新 UI；已有会话时落库，失败回滚并说明原因。
  const toggleWebSearch = () => {
    const next = !webSearch;
    setWebSearch(next);
    setActionError(null);
    if (!sessionId) return;
    api.post(`chat/conversations/${sessionId}/search`, { enabled: next })
      .catch((error) => {
        setWebSearch(!next);
        setActionError(`联网搜索设置保存失败：${(error as Error).message}`);
      });
  };

  const newSession = async () => {
    try {
      const res = await api.post<{ id: string }>("chat/conversations", { title: "新创作" });
      setSessionId(res.id);
      setMessages([]);
      setWebSearch(false);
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
        setWebSearch(false);
      }
      await loadSessions();
    } catch {
      /* 同上 */
    }
  };

  /// agent 的工具只回 `jobId`（提交即返回，见 ImageGenerateTool），产物要等任务跑完才有。
  /// 先轮询任务状态：DONE 之后才去 `assets?job=` 取产物（用 assetList 兼容数组/包一层），
  /// 把落地后的图/视频补进那条助手消息。媒体按 jobId 归组，DONE 时整组替换。
  const pollJobMedia = (msgId: string, jobId: string) => {
    if (jobTimers.current.has(jobId)) return;
    const started = Date.now();
    let finished = false;
    let emptyTries = 0;
    const stop = () => {
      finished = true;
      stopJobPoll(jobId);
    };
    const timer = window.setInterval(async () => {
      if (finished) return;
      try {
        const job = await api.get<Job>(`jobs/${jobId}`);
        if (job.state === "DONE") {
          let list: Asset[] = [];
          try {
            const res = await api.get<Asset[] | { assets?: Asset[] }>(`assets?job=${jobId}`);
            list = assetList(res).filter((asset) => isJobArtifact(asset, jobId));
          } catch {
            // 产物落库/读库时序可能晚一拍：读失败不放弃，等下一轮。
            if (Date.now() - started > JOB_POLL_TIMEOUT_MS) stop();
            return;
          }
          // DONE 时资产已先写入（JobEngine.complete 先插 asset 再置 DONE），
          // 但读连接偶尔晚一拍；空结果再拉两次，避免停在无图状态。
          if (list.length === 0 && emptyTries < 2) {
            emptyTries += 1;
            return;
          }
          const media = mediaFromAssets(
            list,
            (asset) => api.assetUrl(`api/assets/${asset.id}/file`),
            jobId
          );
          setMessages((prev) => prev.map((m) => {
            // reloadSession 会把乐观消息 id 换成服务端 UUID；按 jobId 认领，
            // 否则轮询结果找不到那条消息，会话就永远停在旧图上。
            const owns = m.id === msgId
              || m.directJobId === jobId
              || (m.jobIds ?? []).includes(jobId);
            if (!owns) return m;
            const jobIds = (m.jobIds ?? []).includes(jobId)
              ? m.jobIds
              : [...(m.jobIds ?? []), jobId];
            return {
              ...m,
              jobIds,
              jobMedia: { ...(m.jobMedia ?? {}), [jobId]: media },
              // 产物统一从 jobMedia 渲染；清掉可能残留的上一轮/工具预览 URL。
              images: undefined,
              videos: undefined,
            };
          }));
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

  // ------------------------------------------------- 审批卡（单条 / 批量）

  const markApprovalBusy = (ids: string[], busy: boolean) => {
    setApprovalBusy((prev) => {
      const next = new Set(prev);
      for (const id of ids) {
        if (busy) next.add(id); else next.delete(id);
      }
      return next;
    });
  };

  /// 逐条批准：成功后从审批卡移除该任务，并立即接上产物轮询。
  const approveTask = async (msg: DisplayMessage, task: ApprovalTask) => {
    markApprovalBusy([task.jobId], true);
    try {
      await api.post(`jobs/${task.jobId}/approve`, {});
      settledApprovals.current.add(task.jobId);
      setMessages((prev) => prev.map((m) => {
        if (m.id !== msg.id) return m;
        const remaining = (m.approvals ?? []).filter((item) => item.jobId !== task.jobId);
        return {
          ...m,
          approvals: remaining.length > 0 ? remaining : undefined,
          content: isApprovalPlaceholder(m.content) ? "已批准，生成中…" : m.content,
        };
      }));
      pollJobMedia(msg.id, task.jobId);
    } catch (error) {
      setMessages((prev) => prev.map((m) => m.id === msg.id
        ? { ...m, content: `批准失败：${(error as Error).message}` } : m));
    } finally {
      markApprovalBusy([task.jobId], false);
    }
  };

  /// 逐条拒绝：停掉该任务的轮询；直出模式还要解锁发送按钮。
  const rejectTask = async (msg: DisplayMessage, task: ApprovalTask) => {
    markApprovalBusy([task.jobId], true);
    try {
      await api.post(`jobs/${task.jobId}/reject`, {});
      settledApprovals.current.add(task.jobId);
      stopJobPoll(task.jobId);
      if (msg.mode === "direct") setSending(false);
      setMessages((prev) => prev.map((m) => {
        if (m.id !== msg.id) return m;
        const remaining = (m.approvals ?? []).filter((item) => item.jobId !== task.jobId);
        return {
          ...m,
          approvals: remaining.length > 0 ? remaining : undefined,
          content: isApprovalPlaceholder(m.content) ? "已拒绝" : m.content,
        };
      }));
    } catch (error) {
      setMessages((prev) => prev.map((m) => m.id === msg.id
        ? { ...m, content: `拒绝失败：${(error as Error).message}` } : m));
    } finally {
      markApprovalBusy([task.jobId], false);
    }
  };

  /// 全部批准：并行提交，只把成功的任务从卡片里拿掉；失败的留在卡上可重试。
  const approveAll = async (msg: DisplayMessage) => {
    const tasks = msg.approvals ?? [];
    if (tasks.length === 0) return;
    const ids = tasks.map((task) => task.jobId);
    markApprovalBusy(ids, true);
    const results = await Promise.allSettled(
      tasks.map((task) => api.post(`jobs/${task.jobId}/approve`, {}))
    );
    const done = new Set<string>();
    results.forEach((result, index) => {
      if (result.status === "fulfilled") done.add(tasks[index].jobId);
    });
    for (const jobId of done) {
      settledApprovals.current.add(jobId);
      pollJobMedia(msg.id, jobId);
    }
    setMessages((prev) => prev.map((m) => {
      if (m.id !== msg.id) return m;
      const remaining = (m.approvals ?? []).filter((task) => !done.has(task.jobId));
      const failed = tasks.length - done.size;
      return {
        ...m,
        approvals: remaining.length > 0 ? remaining : undefined,
        content: failed > 0
          ? `${m.content}\n\n> 批准成功 ${done.size} 个，失败 ${failed} 个；剩余任务可重试`
          : (isApprovalPlaceholder(m.content) ? "已全部批准，生成中…" : m.content),
      };
    }));
    markApprovalBusy(ids, false);
  };

  /// 全部拒绝：失败的留在卡上；成功的停轮询，直出模式解锁发送按钮。
  const rejectAll = async (msg: DisplayMessage) => {
    const tasks = msg.approvals ?? [];
    if (tasks.length === 0) return;
    const ids = tasks.map((task) => task.jobId);
    markApprovalBusy(ids, true);
    const results = await Promise.allSettled(
      tasks.map((task) => api.post(`jobs/${task.jobId}/reject`, {}))
    );
    const done = new Set<string>();
    results.forEach((result, index) => {
      if (result.status === "fulfilled") done.add(tasks[index].jobId);
    });
    for (const jobId of done) {
      settledApprovals.current.add(jobId);
      stopJobPoll(jobId);
    }
    if (msg.mode === "direct" && done.size > 0) setSending(false);
    setMessages((prev) => prev.map((m) => {
      if (m.id !== msg.id) return m;
      const remaining = (m.approvals ?? []).filter((task) => !done.has(task.jobId));
      const failed = tasks.length - done.size;
      return {
        ...m,
        approvals: remaining.length > 0 ? remaining : undefined,
        content: failed > 0
          ? `${m.content}\n\n> 拒绝成功 ${done.size} 个，失败 ${failed} 个；剩余任务可重试`
          : (isApprovalPlaceholder(m.content) ? "已全部拒绝" : m.content),
      };
    }));
    markApprovalBusy(ids, false);
  };

  /// 直出停止后补一条「已停止」消息：任务本身不取消（用户可去任务队列处理），
  /// 但这一轮的轮询已经停掉，刷新后仍能看到停止状态。
  const persistDirectStopped = async (
    conversationId: string,
    msgId: string,
    jobId?: string
  ) => {
    if (stoppedPersisted.current.has(msgId)) return;
    stoppedPersisted.current.add(msgId);
    const content = jobId
      ? "已停止（任务继续在后台运行，可在任务队列查看）"
      : "已停止";
    await persistMessage(conversationId, "assistant", content,
      { direct: true, ...(jobId ? { jobId } : {}), assets: [] });
  };

  /// 直接生成：不经过语言模型，按输入条的参数建任务，轮询到完成后把产物拉回对话。
  /// 用户提示词与最终结果各写一条 message——刷新后从会话里读回，不再只靠 directHistory。
  /// appendUser=false 用于「重新生成」：沿用会话里已有的 user 消息，只补新 assistant。
  const directSend = async (
    prompt: string,
    references: { assetId: string; role: string }[],
    options: {
      appendUser?: boolean;
      attachments?: ChatAttachment[];
      conversationId?: string | null;
    } = {}
  ) => {
    const appendUser = options.appendUser ?? true;
    const [provider, model] = mediaPick ? mediaPick.split("|") : [];
    const asstId = `direct-${Date.now()}`;
    // 先把附件快照下来：下面清空输入条后，消息气泡与落库仍要带上这一轮的附件。
    const outgoingAttachments = options.attachments ?? [...pending];
    const userMsg: DisplayMessage = {
      id: `user-${Date.now()}`, role: "user", content: prompt, mode: "direct",
      attachments: outgoingAttachments.length > 0 ? outgoingAttachments : undefined,
    };
    if (!provider || !model) {
      setMessages((prev) => [
        ...prev,
        ...(appendUser ? [userMsg] : []),
        { id: asstId, role: "assistant", content: "先在下面选一个媒体模型，再点生成。" },
      ]);
      return;
    }
    setSending(true);
    setRemoteStreaming(false);
    // 新一轮开始：恢复跟滚。
    followRef.current = true;
    activeRef.current = {
      kind: "direct", msgId: asstId, conversationId: options.conversationId ?? sessionId,
    };
    if (appendUser) {
      setText("");
      setPending([]);
      attachmentTexts.current.clear();
      setAttachError(null);
    }
    setMessages((prev) => [
      ...prev,
      ...(appendUser ? [userMsg] : []),
      {
        id: asstId, role: "assistant", mode: "direct",
        content: `已提交任务（${providerLabel(provider)} / ${model}）…`,
      },
    ]);

    const conversationId = options.conversationId ?? await ensureDirectSession(prompt);
    if (conversationId) {
      if (activeRef.current?.msgId === asstId) {
        activeRef.current = { ...activeRef.current, conversationId };
      }
      if (appendUser) {
        await persistMessage(conversationId, "user", prompt, { direct: true },
          outgoingAttachments);
      }
    }
    // 用户在建会话/提交任务之前就点了停止：不再提交新任务，只补一条停止记录。
    if (stoppedMessages.current.has(asstId)) {
      if (conversationId) await persistDirectStopped(conversationId, asstId);
      if (activeRef.current?.msgId === asstId) activeRef.current = null;
      directSessionRef.current = null;
      return;
    }

    try {
      const params: Record<string, unknown> = { prompt, size, quality };
      if (mode === "image") params.n = count;
      const job = await api.post<Job>("jobs", {
        clientRequestId: `direct-${crypto.randomUUID()}`,
        kind: mode === "image" ? "T2I" : "T2V",
        provider,
        model,
        params,
        ...(references.length > 0 ? { references } : {}),
      });
      if (activeRef.current?.msgId === asstId) {
        activeRef.current = { kind: "direct", msgId: asstId, jobId: job.id, conversationId };
      }
      setMessages((prev) => prev.map((m) => (m.id === asstId ? { ...m, directJobId: job.id } : m)));
      if (stoppedMessages.current.has(asstId)) {
        stopJobPoll(job.id);
        if (conversationId) await persistDirectStopped(conversationId, asstId, job.id);
        if (activeRef.current?.msgId === asstId) activeRef.current = null;
        directSessionRef.current = null;
        return;
      }
      let finalized = false;
      const timer = window.setInterval(async () => {
        if (finalized) return;
        // 停止之后不再轮询、不再改文案：任务本身没取消，结果去任务队列看。
        if (stoppedMessages.current.has(asstId)) {
          finalized = true;
          stopJobPoll(job.id);
          if (conversationId) await persistDirectStopped(conversationId, asstId, job.id);
          if (activeRef.current?.msgId === asstId) activeRef.current = null;
          directSessionRef.current = null;
          return;
        }
        try {
          const current = await api.get<Job>(`jobs/${job.id}`);
          // 停止请求可能在这次请求飞行途中到达：拿到结果也不能再改这条消息。
          if (stoppedMessages.current.has(asstId)) {
            finalized = true;
            stopJobPoll(job.id);
            return;
          }
          const label = current.state === "QUEUED" ? "排队中…"
            : current.state === "RUNNING" ? "生成中…"
            : current.state === "AWAITING_APPROVAL" ? "等待审批…"
            : current.state;
          setMessages((prev) => prev.map((m) => {
            if (m.id !== asstId) return m;
            if (current.state === "AWAITING_APPROVAL") {
              let requestPrompt = "";
              try {
                requestPrompt = (JSON.parse(current.requestJson) as { prompt?: string }).prompt ?? "";
              } catch { /* 非 JSON 配方 */ }
              return { ...m, content: "等待批准…", approvals: [{
                jobId: current.id, prompt: requestPrompt, model: current.model ?? undefined }] };
            }
            return { ...m, content: label };
          }));
          if (current.state === "DONE") {
            finalized = true;
            stopJobPoll(job.id);
            const res = await api.get<Asset[] | { assets?: Asset[] }>(`assets?job=${job.id}`);
            const images: string[] = [];
            const videos: string[] = [];
            const assets: { id: string; kind: string }[] = [];
            for (const asset of assetList(res)) {
              const url = api.assetUrl(`api/assets/${asset.id}/file`);
              if (asset.kind === "video") videos.push(url); else images.push(url);
              assets.push({ id: asset.id, kind: asset.kind });
            }
            const content = `生成完成（${fmtCents(current.costActual ?? current.costEstimate)}）· 任务 ${job.id}`;
            setMessages((prev) => prev.map((m) => m.id === asstId ? {
              ...m,
              content,
              images: images.length > 0 ? images : undefined,
              videos: videos.length > 0 ? videos : undefined,
            } : m));
            setSending(false);
            if (conversationId) {
              await persistMessage(conversationId, "assistant", content,
                { direct: true, jobId: job.id, assets });
            }
            if (activeRef.current?.msgId === asstId) activeRef.current = null;
            directSessionRef.current = null;
            void loadSessions();
            // 用服务端消息 id 同步本地乐观消息，之后才能撤回/分叉/重新生成。
            if (conversationId) await reloadSession(conversationId);
          } else if (["FAILED", "CANCELLED", "BLOCKED", "REJECTED"].includes(current.state)) {
            finalized = true;
            stopJobPoll(job.id);
            const content = `生成失败：${current.errorMessage ?? current.state}`;
            setMessages((prev) => prev.map((m) => m.id === asstId
              ? { ...m, content } : m));
            setSending(false);
            if (conversationId) {
              await persistMessage(conversationId, "assistant", content,
                { direct: true, jobId: job.id, assets: [] });
            }
            if (activeRef.current?.msgId === asstId) activeRef.current = null;
            directSessionRef.current = null;
            void loadSessions();
            if (conversationId) await reloadSession(conversationId);
          }
        } catch {
          /* 暂时读不到就继续轮询 */
        }
      }, 2500);
      trackJobPoll(job.id, timer);
    } catch (error) {
      if (stoppedMessages.current.has(asstId)) {
        if (conversationId) await persistDirectStopped(conversationId, asstId);
      } else {
        const content = `提交失败：${(error as Error).message}`;
        setMessages((prev) => prev.map((m) => m.id === asstId
          ? { ...m, content } : m));
        if (conversationId) {
          await persistMessage(conversationId, "assistant", content, { direct: true });
        }
      }
      setSending(false);
      if (activeRef.current?.msgId === asstId) activeRef.current = null;
      directSessionRef.current = null;
    }
  };

  /// agent 流式发送。appendUser=false 是「重新生成」：后端 regenerate 标记会复用
  /// 最后一条 user，不再重复落库。
  const runAgentChat = async (
    prompt: string,
    outgoingAttachments: ChatAttachment[],
    references: { assetId: string; role: string }[],
    options: { appendUser: boolean; conversationId: string | null }
  ) => {
    setSending(true);
    // 本页面接管这一轮：别再按「服务端还在跑」去轮询。
    setRemoteStreaming(false);
    // 新一轮开始：恢复跟滚，让用户看到这条回复从头往下长。
    followRef.current = true;
    const asstId = `assistant-${Date.now()}`;
    const attachmentBodies = outgoingAttachments.map(attachmentPayload);
    setMessages((prev) => [
      ...prev,
      ...(options.appendUser ? [{
        id: `user-${Date.now()}`, role: "user" as const, content: prompt,
        mode: "agent" as const,
        attachments: outgoingAttachments.length > 0 ? outgoingAttachments : undefined,
      }] : []),
      { id: asstId, role: "assistant" as const, content: "" },
    ]);

    const abort = new AbortController();
    abortRef.current = abort;
    let failedInStream = false;
    let activeConversationId = options.conversationId;
    activeRef.current = {
      kind: "agent", msgId: asstId, conversationId: options.conversationId,
    };

    try {
      const [mediaProvider, mediaModel] = mediaPick ? mediaPick.split("|") : [undefined, undefined];
      await streamChat(
        api.apiUrl,
        {
          conversationId: options.conversationId,
          content: prompt,
          llm: llmService || undefined,
          model: llmModel || undefined,
          reasoningEffort: effort || undefined,
          mediaProvider,
          mediaModel,
          size,
          n: mode === "image" ? count : undefined,
          quality,
          webSearch,
          // 没选就传 undefined，面板按它自己的默认服务商搜。
          searchProvider: webSearch ? searchProvider ?? undefined : undefined,
          ...(!options.appendUser ? { regenerate: true } : {}),
          ...(references.length > 0 ? { references } : {}),
          ...(attachmentBodies.length > 0 ? { attachments: attachmentBodies } : {}),
        },
        (event, data) => {
          const d = data as Record<string, unknown>;
          if (event === "meta" && typeof d.conversationId === "string") {
            // 第一次发送时后端才建会话；记住它，否则每条消息都会另起一个会话。
            activeConversationId = d.conversationId;
            setSessionId(d.conversationId);
            return;
          }
          if (event === "reasoning" && typeof d.text === "string") {
            const delta = d.text;
            setMessages((prev) => {
              const last = prev[prev.length - 1];
              if (last?.role !== "assistant") return prev;
              return [...prev.slice(0, -1),
                { ...last, timeline: pushTimelineText(last.timeline ?? [], "thinking", delta) }];
            });
            setMessages((prev) => {
              const last = prev[prev.length - 1];
              if (last?.role !== "assistant") return prev;
              return [...prev.slice(0, -1), { ...last, reasoning: (last.reasoning ?? "") + d.text }];
            });
            return;
          }
          if (event === "delta" && typeof d.text === "string") {
            const delta = d.text;
            setMessages((prev) => {
              const last = prev[prev.length - 1];
              if (last?.role !== "assistant") return prev;
              return [...prev.slice(0, -1),
                { ...last, timeline: pushTimelineText(last.timeline ?? [], "text", delta) }];
            });
            setMessages((prev) => {
              const last = prev[prev.length - 1];
              if (last?.role !== "assistant") return prev;
              return [...prev.slice(0, -1), { ...last, content: last.content + d.text }];
            });
            return;
          }
          if (event === "round") {
            const round = typeof d.round === "number" ? d.round : null;
            const max = typeof d.max === "number" ? d.max : null;
            if (round != null && max != null) {
              setMessages((prev) => {
                const last = prev[prev.length - 1];
                if (last?.role !== "assistant") return prev;
                return [...prev.slice(0, -1), { ...last, round: { round, max } }];
              });
            }
            return;
          }
          if (event === "error") {
            failedInStream = true;
            const message = typeof d.message === "string" ? d.message : "生成失败";
            const alreadyPrefix = message.startsWith("生成失败");
            setMessages((prev) => {
              const last = prev[prev.length - 1];
              if (last?.role !== "assistant") return prev;
              return [...prev.slice(0, -1), {
                ...last,
                content: alreadyPrefix ? message : `生成失败：${message}`,
                timeline: last.timeline ? dropUnstartedTools(last.timeline) : undefined,
              }];
            });
            return;
          }
          // 审批统一由 JobEngine 产生：tool 事件之后紧跟 approval。
          // 分镜/批量工具会连续推多条 approval，这里按 jobId 去重后合并进
          // 同一条助手消息的审批列表；渲染时合成一张批量审批卡。
          if (event === "approval") {
            const jobId = typeof d.jobId === "string" ? d.jobId : null;
            if (!jobId || settledApprovals.current.has(jobId)) return;
            const task: ApprovalTask = {
              jobId,
              prompt: typeof d.prompt === "string" ? d.prompt : "",
              model: typeof d.model === "string" ? d.model : undefined,
              costEstimate: typeof d.costEstimate === "number" ? d.costEstimate : undefined,
              index: typeof d.index === "number" ? d.index : undefined,
              total: typeof d.total === "number" ? d.total : undefined,
              shot: typeof d.shot === "number" ? d.shot : undefined,
            };
            setMessages((prev) => prev.map((m) => {
              if (m.id !== asstId) return m;
              const list = m.approvals ?? [];
              if (list.some((item) => item.jobId === jobId)) return m;
              return {
                ...m,
                content: m.content || ((task.total ?? 1) > 1
                  ? "已提交批量任务，等待批准…" : "已提交任务，等待批准…"),
                approvals: [...list, task],
                jobIds: (m.jobIds ?? []).includes(jobId)
                  ? m.jobIds
                  : [...(m.jobIds ?? []), jobId],
              };
            }));
            pollJobMedia(asstId, jobId);
            return;
          }
          if (event === "tool_approval" && typeof d.id === "string") {
            // 工具挂起等授权：弹卡，等用户选完再 POST 回 /api/approvals。
            const request = d as unknown as ToolApprovalRequest;
            setToolApprovals((prev) => prev.some((item) => item.id === request.id)
              ? prev : [...prev, request]);
            return;
          }
          if (event === "tool_prepare" && typeof d.name === "string") {
            const name = d.name;
            setMessages((prev) => {
              const last = prev[prev.length - 1];
              if (last?.role !== "assistant") return prev;
              return [...prev.slice(0, -1),
                { ...last, timeline: prepareTimelineTool(last.timeline ?? [], name) }];
            });
            return;
          }
          if (event === "tool_start") {
            // 后端发的是扁平的 {name, args}（ChatServlet.send 直接写 data），
            // 不是 {tool:{...}}。此前判 d.tool 从来没成立过，这个事件一直是死的。
            const started = ((d as { tool?: unknown }).tool ?? d) as
              { name?: string; args?: Record<string, unknown> };
            if (typeof started.name !== "string") return;
            setMessages((prev) => {
              const last = prev[prev.length - 1];
              if (last?.role !== "assistant") return prev;
              return [
                ...prev.slice(0, -1),
                {
                  ...last,
                  tools: [...(last.tools ?? []),
                    { name: started.name as string, result: {}, pending: true,
                      args: started.args }],
                  timeline: startTimelineTool(
                    last.timeline ?? [], started.name as string, started.args),
                },
              ];
            });
            return;
          }
          if (event === "tool") {
            // 同上：扁平的 {name, result, ms}。这个事件此前也一直是死的，
            // 步骤全靠一轮结束后 reloadSession 从库里读回来才显示。
            const tool = ((d as { tool?: unknown }).tool ?? d) as {
              name?: string; result?: Record<string, unknown>; ms?: number;
            };
            if (typeof tool.name !== "string" || !tool.result) return;
            const toolResult = tool.result;
            const toolName = tool.name;
            // media_model 切换会写会话字段；输入条立即跟着切，后续发送就用新模型。
            if (toolName === "media_model" && toolResult.updated === true) {
              const provider = typeof toolResult.provider === "string"
                ? toolResult.provider : null;
              const model = typeof toolResult.model === "string" ? toolResult.model : null;
              const kind = typeof toolResult.kind === "string" ? toolResult.kind : null;
              if (provider && model) {
                setMediaPick(`${provider}|${model}`);
                if (kind === "video") setMode("video");
                else if (kind === "image") setMode("image");
              }
            }
            const jobId = typeof toolResult.jobId === "string" ? toolResult.jobId : null;
            if (jobId) pollJobMedia(asstId, jobId);
            setMessages((prev) => {
              const last = prev[prev.length - 1];
              if (last?.role !== "assistant") return prev;
              // tool_start 已经放过一条 pending，这里把它落成结果；
              // 没有对应的 pending（旧后端/漏事件）就照常追加。
              const existing = [...(last.tools ?? [])];
              // 从后往前找同名的 pending 步骤（findLastIndex 不在当前的 lib target 里）。
              let pendingAt = -1;
              for (let i = existing.length - 1; i >= 0; i--) {
                if (existing[i].pending === true && existing[i].name === toolName) {
                  pendingAt = i;
                  break;
                }
              }
              const tools = pendingAt >= 0
                ? existing.map((item, index) => index === pendingAt
                    ? { ...item, result: toolResult, pending: false }
                    : item)
                : [...existing, { name: toolName, result: toolResult }];
              const media = extractMedia(tools);
              return [
                ...prev.slice(0, -1),
                {
                  ...last,
                  tools,
                  timeline: settleTimelineTool(
                    last.timeline ?? [], toolName, toolResult, tool.ms),
                  // 工具结果只带 jobId；这里记下任务归属，产物由轮询按 jobId 归组。
                  jobIds: jobId && !(last.jobIds ?? []).includes(jobId)
                    ? [...(last.jobIds ?? []), jobId]
                    : last.jobIds,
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
      if ((err as Error).name !== "AbortError" && !stoppedMessages.current.has(asstId)) {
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
      if (activeRef.current?.msgId === asstId) activeRef.current = null;
      // 模型流了工具名但最后没执行的（中断/截断），别让「准备调用」一直转圈。
      setMessages((prev) => prev.map((m) => m.id === asstId && m.timeline
        ? { ...m, timeline: dropUnstartedTools(m.timeline) } : m));
      void loadSessions();
      // 正常结束后把本地乐观消息换成服务端 id，撤回/分叉/重新生成才拿得到真 id。
      // 流内刚收到 error 事件时不要立刻 reload：后端落库失败占位消息可能晚一拍或尚未落库，
      // 立即 reload 会把屏幕上刚显示的「生成失败：原因」抹成「退回了、没回复」。
      // 延迟 1.2s 再拉一次服务端结果（后端此时已把失败原因写入该 assistant 行），既保留即时提示又拿到真 id。
      if (!stoppedMessages.current.has(asstId) && activeConversationId) {
        if (failedInStream) {
          // 把刚才被清空的输入内容还给输入框（仅在用户还没有敲新内容时），方便直接重发
          setText((prev) => prev.trim() ? prev : prompt);
          window.setTimeout(() => { void reloadSession(activeConversationId!); }, 1200);
        } else {
          await reloadSession(activeConversationId);
        }
      }
    }
  };

  const send = async () => {
    const prompt = text.trim();
    if ((!prompt && pending.length === 0) || sending) return;
    const composed = prompt + (await collectAttachmentText());
    if (!composed.trim()) return;
    const references = attachmentReferences();
    // 输入条附件快照：气泡立即显示，同时随 /api/chat 落库，刷新后还能读回。
    const outgoingAttachments = [...pending];
    if (genMode === "direct") {
      await directSend(composed, references, {
        appendUser: true, attachments: outgoingAttachments,
      });
      return;
    }
    setText("");
    setPending([]);
    attachmentTexts.current.clear();
    setAttachError(null);
    await runAgentChat(composed, outgoingAttachments, references, {
      appendUser: true,
      conversationId: sessionId,
    });
  };

  /// 停止：agent abort 当前 fetch；直出只停任务轮询，不调用 /jobs/{id}/cancel。
  /// 已提交的直出任务继续在后台跑，用户可去任务队列处理。
  const stopGeneration = () => {
    const active = activeRef.current;
    if (!active) {
      abortRef.current = null;
      setSending(false);
      return;
    }
    stoppedMessages.current.add(active.msgId);
    if (active.kind === "agent") {
      abortRef.current?.abort();
      abortRef.current = null;
    } else {
      if (active.jobId) stopJobPoll(active.jobId);
      if (active.conversationId) {
        void persistDirectStopped(active.conversationId, active.msgId, active.jobId);
      }
    }
    setMessages((prev) => prev.map((m) => (m.id === active.msgId
      ? { ...m, stopped: true, content: m.content || "已停止" }
      : m)));
    activeRef.current = null;
    setSending(false);
  };

  /// 重新生成：删掉最后一条 assistant，用同一轮 user 内容重发（旧回复被新回复替换）。
  const regenerateLast = async () => {
    if (sending || !sessionId) return;
    const assistantIdx = messages.length - 1;
    if (assistantIdx < 0 || messages[assistantIdx]?.role !== "assistant") return;
    const userIdx = lastIndexWhere(messages.slice(0, assistantIdx), (m) => m.role === "user");
    if (userIdx < 0) return;
    const userMsg = messages[userIdx];
    const kept = messages.slice(0, assistantIdx);
    setActionError(null);
    try {
      await api.post(`chat/conversations/${sessionId}/truncate`, {
        keepMessages: assistantIdx,
      });
      setMessages(kept);
      await loadSessions();
      const attachments = userMsg.attachments ?? [];
      const references = referencesFrom(attachments);
      if (userMsg.mode === "direct") {
        await directSend(userMsg.content, references, {
          appendUser: false, attachments, conversationId: sessionId,
        });
      } else {
        await runAgentChat(userMsg.content, attachments, references, {
          appendUser: false, conversationId: sessionId,
        });
      }
    } catch (error) {
      setActionError(`重新生成失败：${(error as Error).message}`);
      await reloadSession(sessionId);
    }
  };

  /// 撤回：删除最后一条 assistant 所在的那一轮（user + assistant 起）。
  const undoLastRound = async () => {
    if (sending || !sessionId) return;
    const assistantIdx = messages.length - 1;
    if (assistantIdx < 0 || messages[assistantIdx]?.role !== "assistant") return;
    const userIdx = lastIndexWhere(messages.slice(0, assistantIdx), (m) => m.role === "user");
    if (userIdx < 0) return;
    setActionError(null);
    try {
      await api.post(`chat/conversations/${sessionId}/truncate`, {
        keepMessages: userIdx,
      });
      await reloadSession(sessionId);
      await loadSessions();
    } catch (error) {
      setActionError(`撤回失败：${(error as Error).message}`);
    }
  };

  /// 从某条 assistant 消息分叉：后端复制该消息及之前的所有消息，前端切到新会话。
  const forkFrom = async (messageId: string) => {
    setMessageMenu(null);
    if (!sessionId) return;
    setActionError(null);
    try {
      const forked = await api.post<ChatSession>(
        `chat/conversations/${sessionId}/fork`, { messageId }
      );
      setMessages([]);
      setSessionId(forked.id);
      await loadSessions();
    } catch (error) {
      setActionError(`分叉失败：${(error as Error).message}`);
    }
  };

  const startRename = (session: ChatSession) => {
    setActionError(null);
    setSessionMenu(null);
    renameDone.current = false;
    setRenamingId(session.id);
    setRenameDraft(session.title || "新创作");
  };

  const cancelRename = () => {
    renameDone.current = true;
    setRenamingId(null);
    setRenameDraft("");
  };

  /// 行内重命名：先本地更新列表，再以服务端结果为准；失败时回读列表。
  const commitRename = async (id: string) => {
    if (renameDone.current) return;
    renameDone.current = true;
    const title = renameDraft.trim();
    setRenamingId(null);
    setRenameDraft("");
    if (!title) {
      setActionError("会话标题不能为空");
      return;
    }
    setActionError(null);
    setSessions((prev) => prev.map((s) => (
      s.id === id ? { ...s, title, updatedAt: Date.now() } : s
    )));
    try {
      const saved = await api.post<ChatSession>(`chat/conversations/${id}/rename`, { title });
      setSessions((prev) => prev.map((s) => (s.id === id ? { ...s, ...saved } : s)));
      await loadSessions();
    } catch (error) {
      setActionError(`重命名失败：${(error as Error).message}`);
      await loadSessions();
    }
  };

  // 图片/视频模型分开列：当前是图片创作就只给图片模型，视频创作只给视频模型，
  // 避免「进了视频创作还在挑图片模型」。
  const allMediaModels: MediaModelOption[] = providers.flatMap((provider) => {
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
        provider: provider.id,
        providerLabel: providerLabel(provider.id),
        model: id,
        kind: "image" as const,
      })),
      ...videoIds.map((id) => ({
        key: `${provider.id}|${id}`,
        provider: provider.id,
        providerLabel: providerLabel(provider.id),
        model: id,
        kind: "video" as const,
      })),
    ];
  });

  const mediaModels = allMediaModels.filter((model) => model.kind === mode);

  /// 切换图片/视频创作时清掉不属于目标类型的媒体模型选择。
  const switchMode = (next: "image" | "video") => {
    setMode(next);
    setMediaPick((current) => {
      if (!current) return current;
      const option = allMediaModels.find((model) => model.key === current);
      return option && option.kind !== next ? "" : current;
    });
  };

  const pickMedia = (key: string) => {
    setMediaPick(key);
    const option = allMediaModels.find((model) => model.key === key);
    if (option) setMode(option.kind);
  };

  // ------------------------------------------------------------ 渲染

  // directHistory 只是兜底：会话里已经落档的直出任务不再重复显示。
  const persistedDirectJobs = new Set(
    messages.map((msg) => msg.directJobId).filter((id): id is string => Boolean(id))
  );
  const fallbackMessages = directHistory.filter((msg) => {
    const jobId = msg.id.replace(/^hist-[ua]-/, "");
    return !persistedDirectJobs.has(jobId);
  });
  // 兜底只给「还没选会话」的落地页。directHistory 是跨会话的全局任务记录，
  // 一旦选中会话（尤其是刚新建的空会话）还拿它顶上，上一轮的直出就会串进来。
  const shownMessages = messages.length > 0 ? messages : (sessionId ? [] : fallbackMessages);
  const lastMessage = messages[messages.length - 1];
  /// 只有最后一条 assistant 才显示「重新生成 / 撤回」；历史消息只给分叉菜单。
  const lastAssistantId = lastMessage?.role === "assistant" ? lastMessage.id : null;
  /// 用户消息上的重新生成/撤回只对最后一轮生效。
  const lastUserMessageId = [...shownMessages].reverse().find((msg) => msg.role === "user")?.id ?? null;
  const userRoundCanRegenerate = messages.length > 0
    && shownMessages[shownMessages.length - 1]?.role === "assistant";
  const menuMessage = messageMenu
    ? messages.find((msg) => msg.id === messageMenu.msgId) ?? null
    : null;
  const menuIsLastAssistant = menuMessage != null && menuMessage.id === lastAssistantId;

  /// 审批卡统一放在消息流末尾（所有消息之后），不再插在每条消息的思考过程前面。
  const renderApprovalCard = (msg: DisplayMessage) => {
    if (!msg.approvals || msg.approvals.length === 0) return null;
                // 同一消息的多条审批合成一张卡；按 index 排，分镜顺序不乱。
                const tasks = [...msg.approvals].sort(
                  (a, b) => (a.index ?? 0) - (b.index ?? 0)
                );
                const batchTotal = Math.max(
                  tasks.length, ...tasks.map((task) => task.total ?? 1)
                );
                const isBatch = batchTotal > 1;
                const busyAny = tasks.some((task) => approvalBusy.has(task.jobId));
                return (
                  <div className="studio-approval">
                    <div className="studio-approval-title">
                      {isBatch
                        ? `批量审批 · ${tasks.length}/${batchTotal} 个任务`
                        : "准备提交生成任务"}
                    </div>
                    <div className="studio-approval-list">
                      {tasks.map((task, position) => {
                        const shot = task.shot ?? task.index ?? position + 1;
                        const busy = approvalBusy.has(task.jobId);
                        return (
                          <div className="studio-approval-item" key={task.jobId}>
                            <div className="studio-approval-item-head">
                              <span className="studio-approval-shot">
                                {isBatch ? `镜 ${shot}` : `任务 ${task.jobId.slice(0, 8)}`}
                              </span>
                              <span className="studio-approval-model">{task.model || "—"}</span>
                              <span className="studio-approval-cost">
                                {task.costEstimate != null ? fmtCents(task.costEstimate) : "—"}
                              </span>
                            </div>
                            <div className="studio-approval-prompt" title={task.prompt}>
                              {promptSummary(task.prompt)}
                            </div>
                            <div className="studio-approval-item-actions">
                              <button
                                className="btn btn-primary"
                                disabled={busy}
                                onClick={() => void approveTask(msg, task)}
                              >
                                {busy ? "处理中…" : "批准"}
                              </button>
                              <button
                                className="btn btn-outline"
                                disabled={busy}
                                onClick={() => void rejectTask(msg, task)}
                              >
                                拒绝
                              </button>
                            </div>
                          </div>
                        );
                      })}
                    </div>
                    {isBatch && (
                      <div className="studio-approval-actions">
                        <button
                          className="btn btn-primary"
                          disabled={busyAny}
                          onClick={() => void approveAll(msg)}
                        >
                          全部批准
                        </button>
                        <button
                          className="btn btn-outline"
                          disabled={busyAny}
                          onClick={() => void rejectAll(msg)}
                        >
                          全部拒绝
                        </button>
                      </div>
                    )}
                  </div>
                );
  };

  /// 点消息里的图片/视频：拉一次素材详情，用同一个 MediaViewer 打开，上下张可翻整条消息。
  const openMessageMedia = async (
    urls: string[],
    kinds: ("image" | "video")[],
    index: number
  ) => {
    const items = await Promise.all(urls.map(async (url, position) => {
      const assetId = assetIdFromUrl(url);
      let asset: Asset | null = null;
      if (assetId) {
        if (assetDetailCache.current.has(assetId)) {
          asset = assetDetailCache.current.get(assetId) ?? null;
        } else {
          asset = await api.get<Asset>(`assets/${assetId}`).catch(() => null);
          // 只缓存成功结果：一次网络抖动不该让这张图永远没有信息面板。
          if (asset) assetDetailCache.current.set(assetId, asset);
        }
      }
      const kind: MediaViewerItem["kind"] = asset?.kind === "video"
        ? "video"
        : asset?.kind === "audio"
          ? "audio"
          : kinds[position] ?? "image";
      const item: MediaViewerItem = {
        id: assetId ?? url,
        kind,
        src: url,
        poster: kind === "video"
          ? api.assetUrl(`api/assets/${asset ? asset.id : assetId ?? itemFallbackId(url)}/thumb`)
          : undefined,
        title: asset?.prompt || `生成结果 ${position + 1}`,
        subtitle: [asset?.provider, asset?.model].filter(Boolean).join(" · "),
        prompt: asset?.prompt ?? "",
        fields: asset
          ? [
              {
                label: "模型",
                value: [asset.provider, asset.model].filter(Boolean).join(" / ") || "—",
              },
              {
                label: "尺寸",
                value: asset.width != null && asset.height != null
                  ? `${asset.width} × ${asset.height}`
                  : "—",
              },
              { label: "Seed", value: asset.seed != null ? String(asset.seed) : "—", mono: true },
              { label: "任务号", value: asset.jobId ?? "—", mono: true },
              { label: "生成时间", value: new Date(asset.createdAt).toLocaleString() },
            ]
          : undefined,
      };
      return item;
    }));
    setMessageViewer({ items, index });
  };

  /// 复制一条消息。format=markdown 给原文（ai 回复本身就是 markdown），
  /// format=text 剥掉排版记号，方便直接贴进纯文本的地方。
  const copyMessageText = async (msg: DisplayMessage, format: "markdown" | "text" = "markdown") => {
    const raw = msg.content ?? "";
    const value = format === "text" ? markdownToPlainText(raw) : raw;
    if (value.trim() === "") {
      setActionError("这条消息没有可复制的文字");
      return;
    }
    try {
      await copyText(value);
      const key = `${msg.id}|${format}`;
      setCopiedMessageId(key);
      const timer = window.setTimeout(() => {
        setCopiedMessageId((current) => (current === key ? null : current));
      }, 1500);
      timers.current.push(timer);
    } catch {
      setActionError("复制失败，请手动选择文本复制");
    }
  };

  const editUserMessage = (msg: DisplayMessage) => {
    setText(msg.content ?? "");
    setPending(msg.attachments ?? []);
    setMessageMenu(null);
    requestAnimationFrame(() => {
      const input = composerRef.current;
      if (!input) return;
      input.focus();
      input.setSelectionRange(input.value.length, input.value.length);
    });
  };

  /// 删除该用户消息及其后的所有消息（复用 truncate 的 messageId）。
  const deleteUserMessage = async (msg: DisplayMessage) => {
    if (!sessionId || sending || !isServerMessageId(msg.id)) return;
    if (!window.confirm("删除这条消息及其后的所有内容？此操作不可撤销。")) return;
    setMessageMenu(null);
    setActionError(null);
    try {
      await api.post(`chat/conversations/${sessionId}/truncate`, { messageId: msg.id });
      await reloadSession(sessionId);
      await loadSessions();
    } catch (error) {
      setActionError(`删除失败：${(error as Error).message}`);
    }
  };

  /// 手机端「参数」按钮上的当前值摘要（完整值在 title 里）。
  const effortLabel = effort === "low" ? "低" : effort === "medium" ? "中" : effort === "high" ? "高" : "默认";
  const qualityLabel = quality === "draft" ? "草稿" : "正式";
  const paramSummary = [
    genMode === "agent" ? "Agent" : "直出",
    genMode === "agent" ? `思考${effortLabel}` : null,
    mode === "image" ? ratio : null,
    mode === "image" ? `×${count}` : null,
    qualityLabel,
    estimate != null ? `≈¥${(estimate / 100).toFixed(2)}` : "估价—",
  ].filter((part): part is string => Boolean(part)).join(" · ");

  /// 生成方式 / 思考强度 / 画幅 / 张数 / 档位 / 估价：桌面内联，手机收进右侧抽屉。
  const modeControls = (
    <div className="studio-composer-top">
      <div className="media-segmented" role="group" aria-label="生成方式">
        <button
          type="button"
          className={genMode === "agent" ? "active" : ""}
          aria-pressed={genMode === "agent"}
          onClick={() => setGenMode("agent")}
        >
          Agent 模式
        </button>
        <button
          type="button"
          className={genMode === "direct" ? "active" : ""}
          aria-pressed={genMode === "direct"}
          onClick={() => setGenMode("direct")}
        >
          直接生成
        </button>
      </div>
      <span className="studio-muted" style={{ fontSize: 12 }}>
        {genMode === "agent" ? "语言模型拆解需求，自动选模型并调用工具" : "不经过语言模型，按下面的参数直接出图 / 视频"}
      </span>
    </div>
  );

  const paramFields = (
    <>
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

      {mode === "image" && (
        <div className="studio-field">
          <span>画幅</span>
          <div className="media-segmented" role="group" aria-label="画幅">
            {RATIOS.map((item) => (
              <button
                key={item.key}
                type="button"
                className={ratio === item.key ? "active" : ""}
                aria-pressed={ratio === item.key}
                onClick={() => setRatio(item.key)}
              >
                {item.label}
              </button>
            ))}
          </div>
        </div>
      )}

      {mode === "image" && (
        <div className="studio-field">
          <span>张数</span>
          <div className="media-segmented" role="group" aria-label="张数">
            {[1, 2, 3, 4].map((value) => (
              <button
                key={value}
                type="button"
                className={count === value ? "active" : ""}
                aria-pressed={count === value}
                onClick={() => setCount(value)}
              >
                ×{value}
              </button>
            ))}
          </div>
        </div>
      )}

      <div className="studio-field">
        <span>档位</span>
        <div className="media-segmented" role="group" aria-label="生成档位">
          <button
            type="button"
            className={quality === "draft" ? "active" : ""}
            aria-pressed={quality === "draft"}
            onClick={() => setQuality("draft")}
          >
            草稿
          </button>
          <button
            type="button"
            className={quality === "final" ? "active" : ""}
            aria-pressed={quality === "final"}
            onClick={() => setQuality("final")}
          >
            正式
          </button>
        </div>
      </div>

      <span className="studio-estimate" title="按所选模型与参数预估">
        ≈ {estimate != null ? `¥${(estimate / 100).toFixed(2)}` : "—"}
      </span>
    </>
  );

  return (
    <>
      <StudioSecondary>
        <div className="studio-secondary-panel studio-session-panel">
          <div className="studio-secondary-section">
            <button
              className="chat-assistant-switch"
              onClick={() => switchMode(mode === "image" ? "video" : "image")}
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

          <div className="studio-secondary-actions">
            <button className="chat-new-btn ripple-host" onClick={() => void newSession()}>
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
                  onDoubleClick={(event) => {
                    event.preventDefault();
                    if (renamingId !== session.id) startRename(session);
                  }}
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
                    {renamingId === session.id ? (
                      <input
                        className="chat-session-rename"
                        value={renameDraft}
                        autoFocus
                        aria-label="重命名会话"
                        onClick={(event) => event.stopPropagation()}
                        onDoubleClick={(event) => event.stopPropagation()}
                        onChange={(event) => setRenameDraft(event.target.value)}
                        onBlur={() => {
                          if (!renameDone.current) void commitRename(session.id);
                        }}
                        onKeyDown={(event) => {
                          if (event.key === "Enter") {
                            event.preventDefault();
                            event.currentTarget.blur();
                          } else if (event.key === "Escape") {
                            event.preventDefault();
                            cancelRename();
                          }
                        }}
                      />
                    ) : (
                      <div className="chat-session-title">{session.title || "新创作"}</div>
                    )}
                    <div className="chat-session-preview">
                      {session.updatedAt ? new Date(session.updatedAt).toLocaleString() : ""}
                    </div>
                  </div>
                  <button
                    className="chat-session-more"
                    title="重命名 / 删除会话"
                    onClick={(event) => {
                      event.stopPropagation();
                      setSessionMenu({ sessionId: session.id, anchor: event.currentTarget });
                    }}
                    onDoubleClick={(event) => event.stopPropagation()}
                  >
                    <MoreVertIcon size={16} />
                  </button>
                </div>
              ))
            )}
          </div>

          <div className="studio-secondary-foot">
            <button
              className="chat-foot-btn ripple-host"
              onClick={() => switchMode(mode === "image" ? "video" : "image")}
            >
              {mode === "image" ? <TuneIcon size={16} /> : <EditIcon size={16} />}
              {mode === "image" ? "切到视频" : "切到图片"}
            </button>
          </div>
        </div>
      </StudioSecondary>

      <div className="studio-create">
        <div
          className="chat-scroll"
          ref={scrollRef}
          style={{ flex: 1, overflow: "auto", padding: "16px 0" }}
          onWheel={(event) => {
            // 一有上翻意图就立刻放开，不留余量——原来看的是 80px 内算「还在末尾」，
            // 手感是先被拽回去一段才挣脱。
            if (event.deltaY < 0) followRef.current = false;
          }}
          onTouchMove={() => {
            // 手指一动就交出跟滚，避免缓动和惯性滚动抢位置；
            // 拖回末尾时 onScroll 会重新接手。
            followRef.current = false;
          }}
          onScroll={(event) => {
            const el = event.currentTarget;
            // 位置正是跟滚写进去的 → 这次滚动不是用户干的，保持现状。
            if (Math.abs(el.scrollTop - expectedTopRef.current) <= 2) return;
            // 只要不是刚好贴底就立刻解锁；到底了才重新接手。
            followRef.current = el.scrollHeight - el.scrollTop - el.clientHeight <= 2;
          }}
        >
          {shownMessages.length === 0 ? (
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
            shownMessages.map((msg) => {
              const searchSources = msg.role === "assistant"
                ? searchSourcesOf(msg.tools) : [];
              const citations = citationMap(searchSources);
              const canRegenerateUser = msg.role === "user"
                && msg.id === lastUserMessageId
                && userRoundCanRegenerate
                && !sending;
              return (
              <div key={msg.id} className={`chat-msg ${msg.role}`}>
                {msg.role === "user" ? (
                  <div className="chat-msg-user-head">
                    {msg.mode && (
                      <span
                        className={`studio-user-status is-${msg.mode}`}
                        title={msg.mode === "agent" ? "Agent 模式提交" : "直接生成提交"}
                      >
                        {isMobile
                          ? (msg.mode === "agent" ? "A" : "直")
                          : (msg.mode === "agent" ? "Agent" : "直出")}
                      </span>
                    )}
                    <span className="chat-msg-name">你</span>
                    <span className="studio-avatar">
                      <ChatAvatar api={api} who="user" state={avatarState} fallback="你" />
                    </span>
                  </div>
                ) : (
                  <div className="chat-msg-avatar studio-avatar-wrap">
                    <span className="studio-avatar">
                      <ChatAvatar
                        api={api}
                        who="assistant"
                        state={avatarState}
                        fallback={<StyleIcon size={18} />}
                      />
                    </span>
                  </div>
                )}
                <div className="chat-msg-body">
                  {msg.role === "assistant" && <div className="chat-msg-name">美术 agent</div>}
                  {msg.role === "assistant" && !msg.timeline && msg.reasoning && (
                    <details className="chat-reasoning">
                      <summary>思考过程</summary>
                      <div className="chat-reasoning-body">{msg.reasoning}</div>
                    </details>
                  )}
                  {msg.attachments && msg.attachments.length > 0 && (
                    <div className="chat-attachments">
                      {msg.attachments.map((attachment) => (
                        attachment.kind === "image" ? (
                          <button
                            key={attachment.id}
                            type="button"
                            className="chat-attach-image"
                            onClick={() => openAttachment(attachment)}
                            title={attachment.name}
                          >
                            <img
                              src={chatAttachmentUrl(api, attachment.id)}
                              alt={attachment.name}
                              loading="lazy"
                            />
                          </button>
                        ) : (
                          <button
                            key={attachment.id}
                            type="button"
                            className="chat-attach-chip"
                            onClick={() => openAttachment(attachment)}
                            title={attachment.name}
                          >
                            <span className="chat-attach-kind">
                              {attachment.kind === "document" ? "DOC" : attachment.kind.toUpperCase()}
                            </span>
                            <span className="chat-attach-name">{attachment.name}</span>
                          </button>
                        )
                      ))}
                    </div>
                  )}
                  {msg.role === "assistant" && msg.timeline && msg.timeline.length > 0 ? (
                    // 正文 / 思考 / 工具组按发生顺序交错（Kimi Code 网页端那套排法）。
                    <AssistantTimeline
                      entries={msg.timeline}
                      citations={citations}
                      sources={searchSources as ChatSearchHit[]}
                      labelOf={(name) => TOOL_LABEL[name] ?? name}
                      live={(sending || remoteStreaming) && msg.id === lastAssistantId}
                    />
                  ) : msg.content ? (
                    <div className="chat-bubble">
                      <Markdown
                        content={msg.content}
                        citations={citations}
                        sources={searchSources as ChatSearchHit[]}
                      />
                    </div>
                  ) : (
                    <div className="chat-bubble chat-thinking">
                      <span className="chat-dot" />
                      <span className="chat-dot" />
                      <span className="chat-dot" />
                    </div>
                  )}

                  {msg.role === "assistant" && !msg.timeline
                    && msg.tools && msg.tools.length > 0 && (
                    <div className="studio-steps">
                      <div className="studio-steps-head">
                        执行步骤 · {msg.tools.length}
                        {msg.round && (
                          <span className="studio-steps-round">
                            {/* max=0 = 不设上限，只显示第几轮 */}
                            {msg.round.max > 0
                              ? `第 ${msg.round.round}/${msg.round.max} 轮`
                              : `第 ${msg.round.round} 轮`}
                          </span>
                        )}
                      </div>
                      {msg.tools.map((tool, index) => (
                        <details
                          className={`studio-step${tool.pending ? " is-running" : ""}`}
                          key={index}
                          open={tool.pending === true}
                        >
                          <summary>
                            <span className="studio-step-index">{index + 1}</span>
                            <span className="studio-step-name">
                              {tool.name === "shell_exec"
                                ? shellCommandSummary(tool.pending
                                    ? { command: tool.args?.command }
                                    : tool.result ?? {})
                                : TOOL_LABEL[tool.name] ?? tool.name}
                            </span>
                            <span className="studio-step-state">
                              {tool.pending
                                ? "运行中…"
                                : tool.name === "shell_exec"
                                  ? shellStepState(tool.result ?? {})
                                  : "完成 · 查看结果"}
                            </span>
                          </summary>
                          {tool.pending ? (
                            <pre className="studio-step-result">
                              {JSON.stringify(tool.args ?? {}, null, 2)}
                            </pre>
                          ) : tool.name === "shell_exec" ? (
                            <ShellStep result={tool.result ?? {}} />
                          ) : (
                            <pre className="studio-step-result">
                              {JSON.stringify(tool.result ?? {}, null, 2)}
                            </pre>
                          )}
                        </details>
                      ))}
                    </div>
                  )}

                  <MessageMediaBlock
                    msg={msg}
                    mobile={isMobile}
                    posterOf={(url) => {
                      const assetId = assetIdFromUrl(url);
                      return assetId ? api.assetUrl(`api/assets/${assetId}/thumb`) : undefined;
                    }}
                    onOpen={(urls, kinds, index) => {
                      void openMessageMedia(urls, kinds, index);
                    }}
                  />
                  {searchSources.length > 0 && (
                    <div className="studio-sources">
                      <div className="studio-sources-head">
                        联网搜索
                        {searchProviderOf(msg.tools) && ` · ${searchProviderOf(msg.tools)}`}
                        {` · ${searchSources.length} 条来源`}
                      </div>
                      {searchSources.map((source, index) => (
                        <a
                          key={`${source.url}-${index}`}
                          className="studio-source"
                          href={source.url}
                          target="_blank"
                          rel="noreferrer noopener"
                          title={source.title}
                        >
                          <span className="chat-source-index">{index + 1}</span>
                          <span className="studio-source-main">
                            <span className="studio-source-title">{source.title}</span>
                            {source.snippet && (
                              <span className="studio-source-snippet">{source.snippet}</span>
                            )}
                            {(source.site || source.publishedAt) && (
                              <span className="studio-source-meta">
                                {[source.site, source.publishedAt].filter(Boolean).join(" · ")}
                              </span>
                            )}
                          </span>
                        </a>
                      ))}
                    </div>
                  )}
                  {msg.stopped && (
                    <div className="chat-msg-stopped">
                      <span className="studio-chip">已停止</span>
                    </div>
                  )}
                  {msg.role === "user" && (
                    <div className="chat-msg-actions studio-user-actions">
                      <button
                        type="button"
                        className="chat-msg-action"
                        onClick={() => void copyMessageText(msg)}
                      >
                        {copiedMessageId === `${msg.id}|markdown` ? "已复制" : "复制"}
                      </button>
                      <button
                        type="button"
                        className="chat-msg-action"
                        onClick={() => editUserMessage(msg)}
                      >
                        编辑
                      </button>
                      <button
                        type="button"
                        className="chat-msg-action"
                        disabled={!canRegenerateUser}
                        title={canRegenerateUser ? "用这条消息重新生成" : "只有最后一轮可以重新生成"}
                        onClick={() => void regenerateLast()}
                      >
                        重新生成
                      </button>
                      <button
                        type="button"
                        className="chat-msg-action"
                        disabled={!canRegenerateUser}
                        title={canRegenerateUser ? "撤回这一轮" : "只有最后一轮可以撤回"}
                        onClick={() => void undoLastRound()}
                      >
                        撤回
                      </button>
                      <button
                        type="button"
                        className="chat-msg-action"
                        disabled={!isServerMessageId(msg.id) || sending}
                        title="更多操作（删除）"
                        onClick={(event) => {
                          event.stopPropagation();
                          setMessageMenu({ msgId: msg.id, anchor: event.currentTarget });
                        }}
                      >
                        更多
                      </button>
                    </div>
                  )}
                  {msg.role === "assistant" && (
                    <div className="chat-msg-actions">
                      {(msg.content ?? "").trim() !== "" && (
                        <>
                          <button
                            type="button"
                            className="chat-msg-action"
                            title="复制 Markdown 原文"
                            onClick={() => void copyMessageText(msg, "markdown")}
                          >
                            {copiedMessageId === `${msg.id}|markdown` ? "已复制" : "复制 Markdown"}
                          </button>
                          <button
                            type="button"
                            className="chat-msg-action"
                            title="复制成纯文本（去掉标题、列表、代码围栏等排版记号）"
                            onClick={() => void copyMessageText(msg, "text")}
                          >
                            {copiedMessageId === `${msg.id}|text` ? "已复制" : "复制纯文本"}
                          </button>
                        </>
                      )}
                      {msg.id === lastAssistantId && (
                        <>
                          <button
                            type="button"
                            className="chat-msg-action"
                            disabled={sending}
                            onClick={() => void regenerateLast()}
                          >
                            重新生成
                          </button>
                          <button
                            type="button"
                            className="chat-msg-action"
                            disabled={sending}
                            onClick={() => void undoLastRound()}
                          >
                            撤回
                          </button>
                        </>
                      )}
                      {isServerMessageId(msg.id) && (
                        <button
                          type="button"
                          className="chat-msg-menu"
                          title="消息操作"
                          aria-label="消息操作"
                          onClick={(event) => {
                            event.stopPropagation();
                            setMessageMenu({ msgId: msg.id, anchor: event.currentTarget });
                          }}
                        >
                          <MoreVertIcon size={16} />
                        </button>
                      )}
                    </div>
                  )}
                </div>
              </div>
              );
            })
          )}
        </div>

        {/* 审批区：固定在输入框上方。工具授权卡（shell 敏感命令）与生成任务审批卡都在
            这里，不再插在消息流中间——位置固定，键盘焦点也固定。 */}
        {(toolApprovals.length > 0
          || shownMessages.some((msg) => (msg.approvals?.length ?? 0) > 0)) && (
          <div className="studio-approval-dock" aria-live="polite">
            {toolApprovals.map((item) => (
              <ToolApprovalDock
                key={item.id}
                request={item}
                labelOf={(name) => TOOL_LABEL[name] ?? name}
                onResolve={(choice, reason) => void resolveToolApproval(item, choice, reason)}
              />
            ))}
            {shownMessages
              .filter((msg) => msg.approvals && msg.approvals.length > 0)
              .map((msg) => (
                <div className="studio-approval-end" key={`approval-${msg.id}`}>
                  {renderApprovalCard(msg)}
                </div>
              ))}
          </div>
        )}

        {/* 输入条：桌面内联全部参数；手机只留输入框 + 工具/两个模型 + 发送。 */}
        <div className="studio-composer">
          {!isMobile && modeControls}
          <AttachmentChips
            attachments={pending}
            resolveUrl={(id) => chatAttachmentUrl(api, id)}
            onRemove={removePending}
            onPreview={openAttachment}
          />
          {attachError && <div className="studio-note is-error">{attachError}</div>}
          {actionError && <div className="studio-note is-error">{actionError}</div>}
          <textarea
            ref={composerRef}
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
            onPaste={(event) => {
              const files = Array.from(event.clipboardData.files);
              if (files.length > 0) {
                event.preventDefault();
                void addFiles(files);
                return;
              }
              // 与面板 Composer 同一条规则：超长粘贴转 .txt 附件，不灌满输入框。
              const pasted = event.clipboardData.getData("text/plain");
              if (pasted.length > LONG_TEXT_ATTACH_CHARS) {
                event.preventDefault();
                void uploadText(pasted);
              }
            }}
            onCompositionStart={() => setComposing(true)}
            onCompositionEnd={() => setComposing(false)}
            onKeyDown={(event) => {
              if (event.key === "Enter" && !event.shiftKey && !composing) {
                event.preventDefault();
                void send();
              }
            }}
          />

          <div className="studio-composer-row">
            {/* 工具区与面板 Composer 同层级：附件 + 联网搜索都在输入框里、字段之前。 */}
            <div className="studio-composer-tools">
              <input
                ref={fileRef}
                type="file"
                accept={CHAT_ATTACHMENT_ACCEPT}
                multiple
                hidden
                onChange={(event) => {
                  void addFiles(event.target.files);
                  event.target.value = "";
                }}
              />
              <button
                type="button"
                className="studio-tool-btn studio-attach-btn"
                title="添加图片 / 视频 / 文本附件"
                disabled={sending || uploading}
                onClick={() => fileRef.current?.click()}
              >
                <AttachFileIcon size={16} /> {uploading ? "上传中…" : "附件"}
              </button>
              <button
                type="button"
                className={`studio-tool-btn studio-search-toggle${webSearch ? " is-on" : ""}`}
                aria-pressed={webSearch}
                title={searchToggleTitle}
                disabled={sending}
                onClick={(event) => {
                  // 与面板聊天一致：关着就先打开，开着就弹出搜索源菜单。
                  if (!webSearch) {
                    toggleWebSearch();
                    return;
                  }
                  setSearchMenu(event.currentTarget);
                }}
              >
                <SearchIcon size={16} /> 联网搜索
                {searchProviderName && (
                  <span className="studio-search-provider">{searchProviderName}</span>
                )}
                {searchStatus && !searchStatus.configured && (
                  <span className="studio-search-provider is-warn">未配置</span>
                )}
              </button>
              {isMobile && (
                <button
                  type="button"
                  className="studio-tool-btn studio-params-toggle"
                  title={`生成参数：${paramSummary}（点开调整）`}
                  aria-label={`生成参数：${paramSummary}`}
                  aria-expanded={paramsOpen}
                  onClick={() => setParamsOpen(true)}
                >
                  <TuneIcon size={16} />
                  <span>参数</span>
                  <span className="studio-params-summary">{paramSummary}</span>
                </button>
              )}
            </div>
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

            <div className="studio-field studio-field-media">
              <span>媒体模型</span>
              <MediaModelPicker
                options={mediaModels}
                value={mediaPick}
                kind={mode}
                disabled={sending}
                onPick={pickMedia}
                onManage={() => navigate(`/studio/${instanceId}/settings`)}
              />
            </div>

            {!isMobile && paramFields}

            <span className="studio-composer-spacer" />

            {sending && (
              <button
                type="button"
                className="btn btn-text studio-stop"
                onClick={stopGeneration}
                title={genMode === "direct"
                  ? "停止轮询任务（已提交的任务不会取消）"
                  : "停止生成"}
              >
                <span className="studio-stop-mark" aria-hidden="true" />
                停止
              </button>
            )}
            <button
              className="btn btn-raised studio-send"
              onClick={() => void send()}
              disabled={sending || (!text.trim() && pending.length === 0)}
            >
              {sending ? "生成中…" : genMode === "direct" ? "生成" : "发送"}
              {!sending && <ArrowForwardIcon size={16} />}
            </button>
          </div>
        </div>

        {isMobile && paramsOpen && (
          <>
            <div className="studio-params-scrim" onClick={() => setParamsOpen(false)} />
            <aside
              className="studio-params-drawer"
              role="dialog"
              aria-modal="true"
              aria-label="生成参数"
            >
              <header className="studio-params-head">
                <span>生成参数</span>
                <button
                  type="button"
                  className="icon-btn"
                  aria-label="关闭生成参数"
                  onClick={() => setParamsOpen(false)}
                >
                  <CloseIcon size={18} />
                </button>
              </header>
              <div className="studio-params-body">
                {modeControls}
                {paramFields}
              </div>
              <footer className="studio-params-foot">
                <button className="btn btn-primary" onClick={() => setParamsOpen(false)}>
                  完成
                </button>
              </footer>
            </aside>
          </>
        )}
      </div>
      {preview && (
        <AttachmentPreview
          key={preview.id}
          attachment={preview}
          onClose={() => setPreview(null)}
          resolveUrl={(id) => chatAttachmentUrl(api, id)}
          downloadUrl={(id) => chatAttachmentDownloadUrl(api, id)}
          loadText={loadAttachmentText}
        />
      )}

      {/* 搜索源菜单：关掉 / 换一家。key 都在面板，这里只选。 */}
      <PopupMenu
        open={searchMenu !== null}
        anchor={searchMenu}
        onClose={() => setSearchMenu(null)}
      >
        <PopupItem
          onClick={() => {
            pickSearchProvider(null);
            setSearchMenu(null);
          }}
        >
          关闭联网搜索
        </PopupItem>
        <PopupSep />
        {(searchStatus?.providers ?? []).map((provider) => (
          <PopupItem
            key={provider.id}
            onClick={() => {
              if (!provider.configured) {
                setActionError(`${provider.name} 还没配置 key：面板「聊天设置 → 联网搜索」`);
                setSearchMenu(null);
                return;
              }
              pickSearchProvider(provider.id);
              setSearchMenu(null);
            }}
          >
            {provider.name}
            {activeSearchProvider === provider.id
              ? " · 使用中"
              : provider.configured ? "" : " · 未配置"}
          </PopupItem>
        ))}
        {(searchStatus?.providers ?? []).length === 0 && (
          <PopupItem onClick={() => setSearchMenu(null)}>
            读不到搜索服务列表
          </PopupItem>
        )}
      </PopupMenu>

      {/* 会话列表项菜单：重命名 / 删除（双击标题也能重命名）。 */}
      <PopupMenu
        open={sessionMenu != null}
        anchor={sessionMenu?.anchor ?? null}
        onClose={() => setSessionMenu(null)}
      >
        <PopupItem
          onClick={() => {
            const id = sessionMenu?.sessionId;
            const session = sessions.find((item) => item.id === id);
            setSessionMenu(null);
            if (session) startRename(session);
          }}
        >
          重命名
        </PopupItem>
        <PopupItem
          danger
          onClick={() => {
            const id = sessionMenu?.sessionId;
            setSessionMenu(null);
            if (id) void deleteSession(id);
          }}
        >
          删除会话
        </PopupItem>
      </PopupMenu>

      {/* 消息「更多」菜单：assistant 可从这里分叉；用户消息可编辑/删除。 */}
      <PopupMenu
        open={messageMenu != null}
        anchor={messageMenu?.anchor ?? null}
        onClose={() => setMessageMenu(null)}
      >
        {menuMessage?.role === "user" ? (
          <>
            <PopupItem
              onClick={() => {
                if (menuMessage) editUserMessage(menuMessage);
              }}
            >
              编辑
            </PopupItem>
            <PopupItem
              danger
              onClick={() => {
                if (menuMessage) void deleteUserMessage(menuMessage);
              }}
            >
              删除此消息及之后
            </PopupItem>
          </>
        ) : (
          <>
            <PopupItem
              onClick={() => {
                if (messageMenu) void forkFrom(messageMenu.msgId);
              }}
            >
              从这里分叉
            </PopupItem>
            {menuIsLastAssistant && (
              <>
                <PopupItem
                  onClick={() => {
                    setMessageMenu(null);
                    void regenerateLast();
                  }}
                >
                  重新生成
                </PopupItem>
                <PopupItem
                  danger
                  onClick={() => {
                    setMessageMenu(null);
                    void undoLastRound();
                  }}
                >
                  撤回
                </PopupItem>
              </>
            )}
          </>
        )}
      </PopupMenu>

      {messageViewer && (
        <MediaViewer
          items={messageViewer.items}
          index={messageViewer.index}
          onIndexChange={(index) => setMessageViewer((current) => (
            current ? { ...current, index } : current
          ))}
          onClose={() => setMessageViewer(null)}
          onDownload={(item) => {
            const a = document.createElement("a");
            a.href = item.src;
            a.download = `${(item.title ?? item.id).slice(0, 24)}`;
            a.click();
          }}
        />
      )}
    </>
  );
}
