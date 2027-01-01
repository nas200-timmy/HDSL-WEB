import {
  BookOpen,
  BrainCircuit,
  FilePenLine,
  Terminal,
  Logs,
  ArrowDown,
  Check,
  CheckCircle2,
  ChevronRight,
  ClipboardList,
  Copy,
  Download,
  FileImage,
  GitFork,
  Info,
  LoaderCircle,
  TriangleAlert,
  X,
} from "lucide-react";
import {
  memo,
  useCallback,
  useEffect,
  useId,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
} from "react";
import ReactMarkdown, { type Components } from "react-markdown";
import remarkGfm from "remark-gfm";
import type { FileScope, QuestionAnswers, UiItem } from "../types";
import { getBranchableResponseIds, getTurnDurations, getTurnProgress } from "../thread-status";
import { visibleUserText } from "../user-message";
import {
  markdownUrlTransform,
  normalizeFilePath,
  conversationFile,
  workspaceLinkUrl,
} from "../workspace-links";
import { QuestionCard } from "./QuestionCard";
import { PlanCard } from "./PlanCard";
import { ApprovalCard } from "./ApprovalCard";
import { CodexLogo } from "./CodexLogo";
import { MarkdownCode } from "./MarkdownCode";
import { copyText } from "../clipboard";
import {
  activitySteps,
  describeBatch,
  groupItems,
  summarizeActivity,
  type ActivityItem,
  type ToolBatch,
} from "../activity";
import { ChatImage, OriginalImage } from "./ChatImage";
import { ToolCard } from "./ToolCard";
import { useRevealWork } from "../hooks/useRevealWork";

type AssistantMessage = Extract<UiItem, { type: "assistant_message" }>;

function StatusLine({ item }: { item: Extract<UiItem, { type: "status" }> }) {
  const Icon = item.title.includes("Plan")
    ? ClipboardList
    : item.tone === "success"
      ? CheckCircle2
      : item.tone === "warning"
        ? TriangleAlert
        : Info;
  return (
    <section className={`status-line ${item.tone || "info"}`}>
      <Icon />
      <div>
        <b>{item.title}</b>
        {item.detail && <pre>{item.detail}</pre>}
      </div>
    </section>
  );
}

type ActivityGroupProps = {
  items: ActivityItem[];
  active: boolean;
  durationMs?: number;
  startedAt?: number;
  workspace: string;
  sessionDirectory: string;
  inheritedDirectories: string[];
  threadId: string;
  prefix: string;
  fileScope: string;
  openFile: (path: string, scope?: FileScope) => void;
  setPreviewImage: (image: { src: string; alt: string }) => void;
};

function formatDuration(milliseconds: number) {
  const seconds = Math.max(1, Math.round(milliseconds / 1000));
  const hours = Math.floor(seconds / 3600);
  const minutes = Math.floor((seconds % 3600) / 60);
  return [hours && `${hours}h`, minutes && `${minutes}m`, `${seconds % 60}s`]
    .filter(Boolean)
    .join(" ");
}

function ActivityDuration({ startedAt, durationMs }: { startedAt?: number; durationMs?: number }) {
  const [now, setNow] = useState(Date.now);
  useEffect(() => {
    if (startedAt === undefined) return;
    let timer: number | undefined;
    const update = () => {
      window.clearInterval(timer);
      if (document.hidden) return;
      setNow(Date.now());
      timer = window.setInterval(() => setNow(Date.now()), 1000);
    };
    update();
    document.addEventListener("visibilitychange", update);
    return () => {
      window.clearInterval(timer);
      document.removeEventListener("visibilitychange", update);
    };
  }, [startedAt]);
  const elapsed = startedAt === undefined ? durationMs : now - startedAt;
  if (elapsed === undefined) return null;
  return (
    <span
      className="activity-duration"
      title={startedAt === undefined ? "Total turn duration" : "Elapsed turn duration"}
    >
      {" "}
      {formatDuration(elapsed)}
    </span>
  );
}

function OperationSummary({ step }: { step: ToolBatch }) {
  const [open, setOpen] = useState(false);
  const [limit, setLimit] = useState(24);
  const region = useRevealWork<HTMLDivElement>(open);
  const id = useId();
  const { label, failures, icon } = describeBatch(step);
  const Icon = { read: BookOpen, edit: FilePenLine, command: Terminal, thinking: BrainCircuit }[
    icon
  ];
  const hidden = step.items.length - limit;
  return (
    <div ref={region} className="work-batch">
      <button
        type="button"
        className="work-summary"
        aria-expanded={open}
        aria-controls={open ? id : undefined}
        onClick={() => setOpen(!open)}
      >
        <Icon aria-hidden="true" />
        <span>
          {label}
          {failures > 0 && <span className="activity-error"> · {failures} failed</span>}
        </span>
        <ChevronRight aria-hidden="true" className="activity-chevron" />
      </button>
      {open && (
        <div className="work-tools" id={id}>
          {hidden > 0 && (
            <button type="button" className="work-older" onClick={() => setLimit(limit + 24)}>
              Show {Math.min(hidden, 24)} earlier operations
            </button>
          )}
          {step.items.slice(-limit).map((item) => (
            <ToolCard item={item} active={step.running} key={item.id} />
          ))}
        </div>
      )}
    </div>
  );
}

const ActivityGroup = memo(
  function ActivityGroup({ items, active, durationMs, startedAt, ...context }: ActivityGroupProps) {
    const [open, setOpen] = useState(false);
    const id = useId();
    const [limit, setLimit] = useState(24);
    const { failed, detail } = summarizeActivity(items);
    const steps = open ? activitySteps(items, active) : [];
    const hidden = steps.length - limit;
    const region = useRevealWork<HTMLElement>(open);
    return (
      <section ref={region} className={active ? "activity-group running" : "activity-group"}>
        <button
          type="button"
          className="activity-toggle"
          aria-expanded={open}
          aria-controls={open ? id : undefined}
          onClick={() => setOpen((value) => !value)}
        >
          {active && <LoaderCircle className="work-spinner" aria-hidden="true" />}
          <span className="work-title">
            {active ? "Working" : durationMs !== undefined ? "Worked for" : "Work details"}
            <ActivityDuration
              startedAt={active ? startedAt : undefined}
              durationMs={active ? undefined : durationMs}
            />
          </span>
          <ChevronRight className="activity-chevron" aria-hidden="true" />
          {failed > 0 && <span className="activity-error">{failed} failed</span>}
          {active && !open && (
            <span className="work-current" title={detail}>
              {detail}
            </span>
          )}
        </button>
        {open && (
          <div className="activity-list" id={id}>
            {hidden > 0 && (
              <button
                type="button"
                className="work-older"
                onClick={() => setLimit((value) => value + 24)}
              >
                Show {Math.min(24, hidden)} earlier steps
              </button>
            )}
            {steps.slice(-limit).map((step) =>
              step.type === "assistant_message" ? (
                <div className="activity-commentary" key={step.id}>
                  <div className="assistant-body">
                    <MarkdownBody text={step.text} {...context} />
                    {step.streaming && <span className="stream-cursor" />}
                  </div>
                </div>
              ) : step.type === "status" ? (
                <div className="work-compaction" key={step.id} title={step.detail}>
                  <Logs aria-hidden="true" />
                  {step.tone === "success"
                    ? "Optimized the conversation"
                    : "Optimizing the conversation"}
                </div>
              ) : (
                <OperationSummary step={step} key={step.id} />
              ),
            )}
          </div>
        )}
      </section>
    );
  },
  (before, after) =>
    before.active === after.active &&
    before.durationMs === after.durationMs &&
    before.startedAt === after.startedAt &&
    before.items.length === after.items.length &&
    before.items.every((item, index) => item === after.items[index]) &&
    before.workspace === after.workspace &&
    before.sessionDirectory === after.sessionDirectory &&
    before.threadId === after.threadId &&
    before.prefix === after.prefix &&
    before.fileScope === after.fileScope &&
    before.openFile === after.openFile &&
    before.setPreviewImage === after.setPreviewImage &&
    before.inheritedDirectories.length === after.inheritedDirectories.length &&
    before.inheritedDirectories.every(
      (directory, index) => directory === after.inheritedDirectories[index],
    ),
);

function MessageTime({ value }: { value?: number }) {
  if (!value) return null;
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return null;
  const label = new Intl.DateTimeFormat(undefined, {
    month: "short",
    day: "numeric",
    hour: "2-digit",
    minute: "2-digit",
  }).format(date);
  return (
    <time className="message-time" dateTime={date.toISOString()} title={date.toLocaleString()}>
      {label}
    </time>
  );
}

function UserMessageText({ text }: { text: string }) {
  const [expanded, setExpanded] = useState(false);
  const long = text.length > 480 || text.split("\n").length > 6;
  return (
    <>
      <p className={long && !expanded ? "user-text collapsed" : "user-text"}>{text}</p>
      {long && (
        <button
          type="button"
          className="user-text-toggle"
          aria-expanded={expanded}
          onClick={() => setExpanded((value) => !value)}
        >
          {expanded ? "Show less" : "Show more"}
        </button>
      )}
    </>
  );
}

const cleanCitations = (text: string) => text.replace(/cite[^]+/g, "");
const MarkdownBody = memo(function MarkdownBody({
  text,
  workspace,
  sessionDirectory,
  inheritedDirectories,
  threadId,
  prefix,
  fileScope,
  openFile,
  setPreviewImage,
}: {
  text: string;
  workspace: string;
  sessionDirectory: string;
  inheritedDirectories: string[];
  threadId: string;
  prefix: string;
  fileScope: string;
  openFile: (path: string, scope?: FileScope) => void;
  setPreviewImage: (image: { src: string; alt: string }) => void;
}) {
  const resolvedImage = (src: string) => {
    if (/^(https?:|data:|blob:)/i.test(src)) return src;
    const normalized = normalizeFilePath(src);
    if (normalized.startsWith("/") && normalized.includes("/generated_images/"))
      return `${prefix}/api/generated-images/raw?path=${encodeURIComponent(normalized)}`;
    const local = conversationFile(src, workspace, sessionDirectory, inheritedDirectories);
    return local && !local.unavailable
      ? `${prefix}/api/files/raw?path=${encodeURIComponent(local.path)}&scope=${local.scope}${local.ownerThreadId ? `&threadId=${encodeURIComponent(local.ownerThreadId)}` : fileScope}`
      : src;
  };
  // Preserve mounted images when the next token arrives in a streaming message.
  const components = useMemo<Components>(
    () => ({
      pre: MarkdownCode,
      table: ({ children, ...props }) => (
        <div className="markdown-table">
          <table {...props}>{children}</table>
        </div>
      ),
      a: ({ href = "", children, ...props }) => {
        if (!href)
          return (
            <span className="unavailable-file-link" title="Invalid file link">
              {children}
            </span>
          );
        const local = conversationFile(href, workspace, sessionDirectory, inheritedDirectories);
        if (!local) {
          const opensInNewTab = /^(https?:|\/\/)/i.test(href);
          return (
            <a
              href={href}
              {...props}
              target={opensInNewTab ? "_blank" : undefined}
              rel={opensInNewTab ? "noopener noreferrer" : undefined}
            >
              {children}
            </a>
          );
        }
        if (local.unavailable)
          return (
            <span
              className="unavailable-file-link"
              title="Use an absolute local file path to open a file outside the project"
            >
              {children}
            </span>
          );
        if (/\.(png|jpe?g|gif|webp|svg|bmp|avif)$/i.test(local.path)) {
          const image = `${prefix}/api/files/raw?path=${encodeURIComponent(local.path)}&scope=${local.scope}${local.ownerThreadId ? `&threadId=${encodeURIComponent(local.ownerThreadId)}` : fileScope}`;
          return (
            <span className="assistant-image-link">
              <ChatImage
                src={image}
                alt={local.path.split("/").pop() || "Image"}
                open={setPreviewImage}
              />
              <a
                href={`${prefix}/api/files/download?path=${encodeURIComponent(local.path)}&scope=${local.scope}${local.ownerThreadId ? `&threadId=${encodeURIComponent(local.ownerThreadId)}` : fileScope}`}
                download
              >
                {children}
              </a>
            </span>
          );
        }
        if (local.ownerThreadId && local.ownerThreadId !== threadId)
          return (
            <a
              className="workspace-file-link file-link-thread"
              title="Download from the original session"
              href={`${prefix}/api/files/download?path=${encodeURIComponent(local.path)}&scope=thread&threadId=${encodeURIComponent(local.ownerThreadId)}`}
              download
            >
              {children}
              <small className="file-link-scope">Earlier session</small>
            </a>
          );
        if (local.scope === "local")
          return (
            <a
              className="workspace-file-link file-link-local"
              title={`Download ${local.path}`}
              href={`${prefix}/api/files/download?${new URLSearchParams({ path: local.path, scope: "local", threadId })}`}
              download
            >
              {children}
              <small className="file-link-scope">Local file</small>
            </a>
          );
        return (
          <a
            className={`workspace-file-link file-link-${local.scope}`}
            title={local.scope === "thread" ? "Open in Session files" : "Open in Project files"}
            href={workspaceLinkUrl(local.path, prefix, local.scope, threadId)}
            onClick={(event) => {
              event.preventDefault();
              openFile(local.path, local.scope);
            }}
          >
            {children}
            <small className="file-link-scope">
              {local.scope === "thread" ? "Session" : "Project"}
            </small>
          </a>
        );
      },
      img: ({ src = "", alt = "" }) => (
        <ChatImage src={resolvedImage(src)} alt={alt} open={setPreviewImage} />
      ),
    }),
    [
      workspace,
      sessionDirectory,
      inheritedDirectories,
      threadId,
      prefix,
      fileScope,
      openFile,
      setPreviewImage,
    ],
  );
  return (
    <ReactMarkdown
      remarkPlugins={[remarkGfm]}
      urlTransform={markdownUrlTransform}
      components={components}
    >
      {cleanCitations(text)}
    </ReactMarkdown>
  );
});

export function Conversation({
  items,
  threadId,
  activeTurnId,
  running,
  queued = false,
  statusError = "",
  retry,
  scrollRequest,
  workspace,
  workspaceToken,
  sessionDirectory,
  inheritedDirectories,
  basePath,
  hasEarlier,
  loadingEarlier,
  loadEarlier,
  openFile,
  branch,
  answer,
  implementPlan,
  revisePlan,
  disabled = false,
}: {
  items: UiItem[];
  threadId: string;
  activeTurnId?: string;
  running: boolean;
  queued?: boolean;
  statusError?: string;
  retry?: (id: string) => void;
  scrollRequest: number;
  workspace: string;
  workspaceToken: string;
  sessionDirectory: string;
  inheritedDirectories: string[];
  basePath: string;
  hasEarlier: boolean;
  loadingEarlier: boolean;
  loadEarlier: () => void;
  openFile: (path: string, scope?: FileScope) => void;
  branch: (turnId: string) => void;
  answer: (
    item: Extract<UiItem, { type: "question" }>,
    answers: QuestionAnswers,
    dismiss?: boolean,
  ) => Promise<void>;
  implementPlan: () => Promise<boolean>;
  revisePlan: () => void;
  disabled?: boolean;
}) {
  const scroll = useRef<HTMLDivElement>(null);
  const newestUser = useRef<HTMLElement>(null);
  const lastScrollRequest = useRef(0);
  const prependHeight = useRef(0);
  const copiedTimer = useRef<number | undefined>(undefined);
  const [following, setFollowing] = useState(true);
  const [previewImage, setPreviewImage] = useState<{
    src: string;
    alt: string;
    thumbnail?: string;
  } | null>(null);
  const [copiedId, setCopiedId] = useState("");
  const segments = useMemo(
    () =>
      groupItems(
        items.map((item) =>
          item.type === "user_message" ? { ...item, text: visibleUserText(item.text) } : item,
        ),
      ),
    [items],
  );
  const turnDurations = useMemo(() => getTurnDurations(items), [items]);
  const progress = useMemo(
    () => getTurnProgress({ items, running, queued, turnId: activeTurnId }),
    [items, running, queued, activeTurnId],
  );
  const turnStartedAt = useMemo(() => {
    const starts = progress.items
      .map((item) => item.turnStartedAt)
      .filter((value): value is number => typeof value === "number" && Number.isFinite(value));
    if (starts.length) return Math.min(...starts);
    // Older live histories can omit the turn timing; use the first activity
    // timestamp so time spent waiting in the queue is not included.
    const timestamps = progress.items
      .filter((item) => item.type !== "user_message")
      .map((item) => item.timestamp)
      .filter((value): value is number => typeof value === "number" && Number.isFinite(value));
    return timestamps.length ? Math.min(...timestamps) : undefined;
  }, [progress.items]);
  const activeActivityId = useMemo(() => {
    if (progress.phase !== "working") return;
    // Earlier groups can retain stale running items, including before an answer
    // steered into the same turn. Only the trailing group represents live work.
    const segment = segments.at(-1);
    if (segment?.type !== "activity") return;
    const currentIds = new Set(progress.items.map((item) => item.id));
    if (segment.items.some((item) => currentIds.has(item.id))) return segment.id;
  }, [segments, progress]);
  const showProgress =
    progress.phase === "queued" ||
    progress.phase === "starting" ||
    (progress.phase === "working" && !activeActivityId);
  const branchableItems = useMemo(
    () =>
      disabled
        ? new Set<string>()
        : getBranchableResponseIds({
            items,
            running,
            queued: Boolean(queued),
            turnId: activeTurnId,
          }),
    [items, running, queued, activeTurnId, disabled],
  );
  const latestPlan = [...items].reverse().find((item) => item.type === "plan");
  const lastUserIndex = items.reduce(
    (last, item, index) => (item.type === "user_message" ? index : last),
    -1,
  );
  const blockingQuestion = items.some(
    (item) => item.type === "question" && item.status === "pending" && item.blocking,
  );
  const prefix = basePath === "/" ? "" : basePath;
  const fileScope = `&${new URLSearchParams(threadId ? { threadId } : { workspaceToken })}`;
  const resolvedImage = (src: string) => {
    if (/^(https?:|data:|blob:)/i.test(src)) return src;
    const normalized = normalizeFilePath(src);
    if (normalized.startsWith("/") && normalized.includes("/generated_images/"))
      return `${prefix}/api/generated-images/raw?path=${encodeURIComponent(normalized)}`;
    const local = conversationFile(src, workspace, sessionDirectory, inheritedDirectories);
    return local && !local.unavailable
      ? `${prefix}/api/files/raw?path=${encodeURIComponent(local.path)}&scope=${local.scope}${local.ownerThreadId ? `&threadId=${encodeURIComponent(local.ownerThreadId)}` : fileScope}`
      : src;
  };
  const copyResponse = async (item: UiItem) => {
    if (item.type !== "assistant_message") return;
    try {
      await copyText(item.text);
      setCopiedId(item.id);
      window.clearTimeout(copiedTimer.current);
      copiedTimer.current = window.setTimeout(() => setCopiedId(""), 1600);
    } catch {
      setCopiedId("");
    }
  };
  useLayoutEffect(() => {
    setFollowing(true);
    setPreviewImage(null);
    setCopiedId("");
    const element = scroll.current;
    if (element) element.scrollTop = element.scrollHeight;
  }, [threadId]);
  useEffect(() => () => window.clearTimeout(copiedTimer.current), []);
  useLayoutEffect(() => {
    const element = scroll.current;
    if (!element || !prependHeight.current) return;
    element.scrollTop += element.scrollHeight - prependHeight.current;
    prependHeight.current = 0;
  }, [items]);
  useEffect(() => {
    if (following)
      scroll.current?.scrollTo({ top: scroll.current.scrollHeight, behavior: "smooth" });
  }, [items, following]);
  useEffect(() => {
    if (scrollRequest === lastScrollRequest.current) return;
    lastScrollRequest.current = scrollRequest;
    newestUser.current?.scrollIntoView({ block: "start", behavior: "smooth" });
  }, [items, scrollRequest]);
  return (
    <div
      className="conversation"
      ref={scroll}
      onLoadCapture={(event) => {
        // Late decoding can change image heights after the session has opened.
        if (
          following &&
          event.target instanceof HTMLImageElement &&
          event.target.closest(".conversation-image")
        ) {
          const node = scroll.current;
          if (node) node.scrollTop = node.scrollHeight;
        }
      }}
      onScroll={() => {
        const element = scroll.current;
        if (element)
          setFollowing(element.scrollHeight - element.scrollTop - element.clientHeight < 100);
      }}
    >
      <div className="conversation-inner">
        {hasEarlier && (
          <button
            type="button"
            className="load-earlier"
            disabled={loadingEarlier}
            onClick={() => {
              prependHeight.current = scroll.current?.scrollHeight || 0;
              loadEarlier();
            }}
          >
            {loadingEarlier && <LoaderCircle />}
            <span>{loadingEarlier ? "Loading…" : "Show earlier messages"}</span>
          </button>
        )}
        {items.length === 0 && (
          <div className="empty-chat">
            <span className="empty-logo">
              <CodexLogo />
            </span>
            <h1>What are we building?</h1>
            <p>Ask about this project, plan a change, or start coding.</p>
          </div>
        )}
        {segments.map((segment) =>
          segment.type === "activity" ? (
            <ActivityGroup
              items={segment.items}
              active={segment.id === activeActivityId}
              durationMs={
                !segment.hideDuration && segment.turnId
                  ? turnDurations.get(segment.turnId)
                  : undefined
              }
              startedAt={
                running &&
                !queued &&
                (segment.turnId && activeTurnId
                  ? segment.turnId === activeTurnId
                  : segment.id === activeActivityId)
                  ? turnStartedAt
                  : undefined
              }
              key={`${threadId}:${segment.id}`}
              workspace={workspace}
              sessionDirectory={sessionDirectory}
              inheritedDirectories={inheritedDirectories}
              threadId={threadId}
              prefix={prefix}
              fileScope={fileScope}
              openFile={openFile}
              setPreviewImage={setPreviewImage}
            />
          ) : segment.type === "images" ? (
            <article
              className="message assistant generated-images"
              key={"images-" + segment.items[0].id}
            >
              {segment.items.map((image) => {
                const src = resolvedImage(image.src);
                return (
                  <div key={image.id} className="assistant-media">
                    <ChatImage src={src} alt={image.alt} open={setPreviewImage} />
                    <div className="message-actions">
                      {image.turnId && branchableItems.has(image.id) && (
                        <button
                          type="button"
                          aria-label="Branch from this response"
                          title="Branch from this response"
                          onClick={() => branch(image.turnId!)}
                        >
                          <GitFork />
                        </button>
                      )}
                      <MessageTime value={image.timestamp} />
                    </div>
                  </div>
                );
              })}
            </article>
          ) : segment.item.type === "user_message" ? (
            <article
              className="message user"
              key={segment.item.id}
              ref={(element) => {
                if (element && segment.item.id === items.at(-1)?.id) newestUser.current = element;
              }}
            >
              <div className="user-bubble">
                {segment.item.attachments?.length ? (
                  <div className="user-attachments">
                    {segment.item.attachments.map((attachment, index) => {
                      const ownerThreadId =
                        (segment.item as Extract<UiItem, { type: "user_message" }>)
                          .attachmentThreadId || threadId;
                      const attachmentUrl =
                        attachment.id && ownerThreadId
                          ? `${prefix}/attachments/${encodeURIComponent(ownerThreadId)}/${encodeURIComponent(segment.item.id)}/${encodeURIComponent(attachment.id)}`
                          : "";
                      const image =
                        attachment.data ||
                        (attachment.kind === "image" && attachmentUrl
                          ? `${attachmentUrl}?inline=1`
                          : "");
                      return attachment.kind === "image" && image ? (
                        <div
                          className="user-attachment-file user-attachment-image"
                          key={`${attachment.name}-${index}`}
                        >
                          <ChatImage
                            src={image}
                            alt={attachment.name}
                            attachment
                            open={setPreviewImage}
                          />
                          <span title={attachment.name}>{attachment.name}</span>
                          {attachmentUrl && (
                            <a
                              className="user-attachment-download"
                              href={attachmentUrl}
                              download={attachment.name}
                              aria-label={`Download ${attachment.name}`}
                            >
                              <Download />
                            </a>
                          )}
                        </div>
                      ) : (
                        <div className="user-attachment-file" key={`${attachment.name}-${index}`}>
                          <FileImage />
                          <span
                            title={`${attachment.name} · ${attachment.mime || "application/octet-stream"}`}
                          >
                            {attachment.name}
                          </span>
                          {attachmentUrl && (
                            <a
                              className="user-attachment-download"
                              href={attachmentUrl}
                              download={attachment.name}
                              aria-label={`Download ${attachment.name}`}
                            >
                              <Download />
                            </a>
                          )}
                        </div>
                      );
                    })}
                  </div>
                ) : null}
                {segment.item.text && <UserMessageText text={segment.item.text} />}
                <MessageTime value={segment.item.timestamp} />
                {segment.item.delivery === "sending" && (
                  <small className="delivery-state" role="status">
                    Sending…
                  </small>
                )}
                {segment.item.delivery === "queued" && (
                  <small className="delivery-state">Waiting in queue</small>
                )}
                {(segment.item.delivery === "failed" || segment.item.delivery === "unknown") && (
                  <div className="delivery-failed">
                    <span>
                      {segment.item.failure ||
                        (segment.item.delivery === "unknown"
                          ? "Delivery unconfirmed; your draft is preserved"
                          : "Message failed")}
                    </span>
                    <button
                      type="button"
                      disabled={running}
                      onClick={() => retry?.(segment.item.id)}
                    >
                      Restore draft
                    </button>
                  </div>
                )}
              </div>
            </article>
          ) : segment.item.type === "assistant_message" ? (
            !segment.item.text && !segment.item.streaming ? null : (
              <article
                className={`message assistant ${segment.item.streaming ? "is-streaming" : ""}`}
                key={segment.item.id}
              >
                <div className="assistant-body">
                  <MarkdownBody
                    text={segment.item.text}
                    workspace={workspace}
                    sessionDirectory={sessionDirectory}
                    inheritedDirectories={inheritedDirectories}
                    threadId={threadId}
                    prefix={prefix}
                    fileScope={fileScope}
                    openFile={openFile}
                    setPreviewImage={setPreviewImage}
                  />
                  {segment.item.streaming && <span className="stream-cursor" />}
                  {!segment.item.streaming && (
                    <div className="message-actions">
                      {segment.item.turnId && branchableItems.has(segment.item.id) && (
                        <button
                          type="button"
                          aria-label="Branch from this response"
                          title="Branch from this response"
                          onClick={() => branch(segment.item.turnId!)}
                        >
                          <GitFork />
                        </button>
                      )}
                      <button
                        type="button"
                        className={copiedId === segment.item.id ? "copied" : ""}
                        aria-label={
                          copiedId === segment.item.id ? "Copied response" : "Copy response"
                        }
                        title={copiedId === segment.item.id ? "Copied" : "Copy response"}
                        onClick={() => copyResponse(segment.item)}
                      >
                        {copiedId === segment.item.id ? <Check /> : <Copy />}
                      </button>
                      <MessageTime value={segment.item.timestamp} />
                    </div>
                  )}
                </div>
              </article>
            )
          ) : segment.item.type === "approval" ? (
            segment.item.status === "pending" ? null : (
              <ApprovalCard key={segment.item.id} item={segment.item} />
            )
          ) : segment.item.type === "question" ? (
            <QuestionCard
              key={`${threadId}:${segment.item.id}`}
              item={segment.item}
              threadId={threadId}
              disabled={disabled}
              respond={(answers, dismiss) =>
                answer(segment.item as Extract<UiItem, { type: "question" }>, answers, dismiss)
              }
            />
          ) : segment.item.type === "plan" ? (
            <PlanCard
              key={segment.item.id}
              item={segment.item}
              disabled={disabled}
              actionable={
                !running &&
                !queued &&
                !blockingQuestion &&
                Boolean(segment.item.ready) &&
                !segment.item.streaming &&
                latestPlan?.id === segment.item.id &&
                items.findIndex((item) => item.id === segment.item.id) > lastUserIndex
              }
              implement={implementPlan}
              revise={revisePlan}
            >
              <MarkdownBody
                text={segment.item.text}
                workspace={workspace}
                sessionDirectory={sessionDirectory}
                inheritedDirectories={inheritedDirectories}
                threadId={threadId}
                prefix={prefix}
                fileScope={fileScope}
                openFile={openFile}
                setPreviewImage={setPreviewImage}
              />
            </PlanCard>
          ) : segment.item.type === "status" ? (
            <StatusLine key={segment.item.id} item={segment.item} />
          ) : segment.item.type === "error" ? (
            <div className="error-card" key={segment.item.id}>
              {segment.item.message}
            </div>
          ) : null,
        )}
        {(showProgress || statusError) && (
          <div className="thinking-live" role="status">
            <LoaderCircle />
            <div>
              <b>
                {statusError
                  ? "Status unknown"
                  : progress.phase === "queued"
                    ? "Queued"
                    : progress.phase === "starting"
                      ? "Starting"
                      : "Working"}
              </b>
              <span>
                {statusError ||
                  (progress.phase === "queued"
                    ? "Waiting for another task to finish. You can cancel with Stop."
                    : progress.phase === "starting"
                      ? "Codex is preparing the turn"
                      : "Waiting for the next update")}
              </span>
            </div>
            {!statusError && progress.phase === "working" && (
              <ActivityDuration startedAt={turnStartedAt} />
            )}
          </div>
        )}
      </div>
      {!following && (
        <button
          type="button"
          className="conversation-to-bottom"
          aria-label="Scroll to latest message"
          title="Scroll to bottom"
          onClick={() => {
            const element = scroll.current;
            if (!element) return;
            element.scrollTo({ top: element.scrollHeight, behavior: "instant" });
            setFollowing(true);
          }}
        >
          <ArrowDown />
        </button>
      )}
      {previewImage && (
        <div
          className="image-lightbox"
          role="dialog"
          aria-label={previewImage.alt || "Image preview"}
          onMouseDown={(event) => event.target === event.currentTarget && setPreviewImage(null)}
        >
          <button
            type="button"
            aria-label="Close image preview"
            onClick={() => setPreviewImage(null)}
          >
            <X />
          </button>
          {previewImage.thumbnail ? (
            <OriginalImage
              key={previewImage.src}
              src={previewImage.src}
              thumbnail={previewImage.thumbnail}
              alt={previewImage.alt}
              close={setPreviewImage}
            />
          ) : (
            <img src={previewImage.src} alt={previewImage.alt} decoding="async" />
          )}
        </div>
      )}
    </div>
  );
}
