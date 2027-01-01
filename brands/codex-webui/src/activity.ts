import type { UiItem } from "./types";

export type ActivityItem = Extract<
  UiItem,
  { type: "thinking" | "file_read" | "file_change" | "command" | "assistant_message" | "status" }
>;

export function isLiveItem(item: ActivityItem) {
  if (item.type === "assistant_message") return item.streaming;
  if (item.type === "status") return item.tone !== "success";
  return "status" in item && (item.status === "running" || item.status === "inProgress");
}
export function isFailedItem(item: ActivityItem) {
  return "status" in item && (item.status === "error" || item.status === "failed");
}
function describe(item: ActivityItem) {
  const live = isLiveItem(item);
  const line = (s: string) => s.trim().slice(0, 160).replace(/\s+/g, " ");
  switch (item.type) {
    case "command":
      return (
        (live ? "Running " : isFailedItem(item) ? "Failed · " : "Ran ") +
        line(item.command || "command")
      );
    case "file_read":
      return "Read " + line(item.path);
    case "file_change":
      return (
        (live ? "Editing " : isFailedItem(item) ? "Failed to edit " : "Edited ") + line(item.path)
      );
    case "status":
      return item.title;
    case "thinking":
      return live ? "Thinking…" : "Planning the next step";
    case "assistant_message":
      return line(item.text) || "Writing an update…";
  }
}
export function summarizeActivity(items: ActivityItem[]) {
  const changed = new Set<string>();
  let reads = 0,
    commands = 0,
    failed = 0,
    updates = 0;
  let live: ActivityItem | undefined;
  for (const item of items) {
    if (isFailedItem(item)) failed++;
    if (isLiveItem(item)) live = item;
    if (item.type === "file_change") changed.add(item.path);
    if (item.type === "file_read") reads++;
    if (item.type === "command") commands++;
    if (item.type === "assistant_message") updates++;
  }
  const summary =
    [
      changed.size && changed.size + " " + (changed.size === 1 ? "file" : "files") + " changed",
      reads && reads + " " + (reads === 1 ? "read" : "reads"),
      commands && commands + " " + (commands === 1 ? "command" : "commands"),
    ]
      .filter(Boolean)
      .join(" · ") ||
    (updates ? updates + " " + (updates === 1 ? "update" : "updates") : "Reasoning");
  const latest = live ?? items.at(-1);
  return {
    summary,
    failed,
    detail: latest ? describe(latest) : "Waiting for the next update",
    live: live?.id,
  };
}

type ToolItem = Exclude<ActivityItem, { type: "assistant_message" | "status" }>;
export type ToolBatch = { type: "tools"; id: string; items: ToolItem[]; running: boolean };
type Update = Extract<ActivityItem, { type: "assistant_message" | "status" }>;

// Keep commentary in chronological order and group only adjacent operations.
// Unfinished actions get their own row so completed work never looks live.
export function activitySteps(items: ActivityItem[], active: boolean) {
  const steps: (ToolBatch | Update)[] = [];
  for (const item of items) {
    if (item.type === "assistant_message" || item.type === "status") {
      steps.push(item);
      continue;
    }
    const running = active && isLiveItem(item);
    const last = steps.at(-1);
    if (last?.type === "tools" && last.running === running) last.items.push(item);
    else steps.push({ type: "tools", id: item.id, items: [item], running });
  }
  return steps;
}

function commandKind(command: string) {
  // Only label straightforward commands. Compound scripts stay under "commands".
  const text = command.trim().replace(/^(?:\S*\/)?(?:ba|z)?sh\s+-l?c\s+(['"])(.*)\1$/, "$2");
  if (text.startsWith("Web search · ")) return "web";
  if (/[;&|<>\n]/.test(text)) return "command";
  if (/^(?:ls|find|tree|rg\s+--files)(?:\s|$)/.test(text)) return "list";
  if (/^(?:rg|grep|git grep)(?:\s|$)/.test(text)) return "search";
  if (/^(?:cat|head|tail)\s+[^\s-]\S*$/.test(text)) return "read";
  return "command";
}

export function describeBatch({ items, running }: ToolBatch) {
  let reads = 0,
    searches = 0,
    web = 0,
    lists = 0,
    commands = 0,
    failures = 0;
  const edits = new Set<string>();
  for (const item of items) {
    if (isFailedItem(item)) failures++;
    if (item.type === "file_change") edits.add(item.path);
    if (item.type === "file_read") reads++;
    if (item.type === "command") {
      switch (commandKind(item.command)) {
        case "read":
          reads++;
          break;
        case "search":
          searches++;
          break;
        case "web":
          web++;
          break;
        case "list":
          lists++;
          break;
        default:
          commands++;
      }
    }
  }
  const files = (n: number) => (n === 1 ? "a file" : n + " files");
  const times = (n: number) => (n > 1 ? " " + n + " times" : "");
  const parts = [
    reads && (running ? "reading " : "read ") + files(reads),
    searches && (running ? "searching files" : "searched files") + times(searches),
    web && (running ? "searching the web" : "searched the web") + times(web),
    lists && (running ? "listing files" : "listed files") + times(lists),
    edits.size && (running ? "editing " : "edited ") + files(edits.size),
    commands &&
      (running ? "running " : "ran ") + (commands === 1 ? "a command" : commands + " commands"),
  ]
    .filter(Boolean)
    .join(", ");
  const label = parts
    ? parts[0].toUpperCase() + parts.slice(1)
    : running
      ? "Thinking"
      : "Reasoning";
  const icon =
    reads || searches || lists || web
      ? "read"
      : edits.size
        ? "edit"
        : commands
          ? "command"
          : "thinking";
  return { label, icon, failures } as const;
}

type ActivityGroup = {
  type: "activity";
  id: string;
  turnId?: string;
  items: ActivityItem[];
  hideDuration?: boolean;
};
type GeneratedImage = Extract<UiItem, { type: "generated_image" }>;
type Segment =
  | { type: "item"; item: Exclude<UiItem, GeneratedImage> }
  | { type: "images"; items: GeneratedImage[]; turnId?: string }
  | ActivityGroup;

const isToolItem = (item: UiItem): item is ToolItem =>
  item.type === "thinking" ||
  item.type === "command" ||
  item.type === "file_read" ||
  item.type === "file_change";

export function groupItems(items: UiItem[]): Segment[] {
  // Older histories may omit the message phase. Only infer progress when a
  // tool call and a later assistant response occur in the same turn.
  const inferredProgress = new Set<number>();
  const later = new Map<string, { answer: boolean; tool: boolean }>();
  for (let index = items.length - 1; index >= 0; index--) {
    const item = items[index];
    if (!item.turnId) continue;
    if (["user_message", "question", "approval", "plan", "error"].includes(item.type)) {
      later.delete(item.turnId);
      continue;
    }
    const state = later.get(item.turnId) || { answer: false, tool: false };
    if (item.type === "assistant_message") {
      const inferred = !item.phase && !item.streaming && state.answer && state.tool;
      if (inferred) inferredProgress.add(index);
      else if (item.phase !== "commentary" && (item.text || item.streaming)) state.answer = true;
    } else if (isToolItem(item) && state.answer) state.tool = true;
    later.set(item.turnId, state);
  }
  const result: Segment[] = [];
  const lastGroup = new Map<string, ActivityGroup>();
  let pending: ActivityGroup | undefined;
  function flush() {
    if (!pending) return;
    if (pending.turnId) {
      // A question or approval may split a turn. Its duration belongs on just one card.
      const previous = lastGroup.get(pending.turnId);
      if (previous) previous.hideDuration = true;
      lastGroup.set(pending.turnId, pending);
    }
    result.push(pending);
    pending = undefined;
  }

  for (const [index, item] of items.entries()) {
    if (item.type === "assistant_message" && !item.text && !item.streaming) continue;
    if (pending?.turnId && item.turnId && pending.turnId !== item.turnId) flush();
    if (
      isToolItem(item) ||
      (item.type === "status" && item.id.startsWith("compaction-") && item.tone !== "warning") ||
      (item.type === "assistant_message" &&
        (item.phase === "commentary" || inferredProgress.has(index)))
    ) {
      pending ??= { type: "activity", id: "activity-" + item.id, items: [] };
      pending.turnId ||= item.turnId;
      pending.items.push(item);
    } else if (item.type === "generated_image") {
      // Keep images in order without splitting the live work card after each one.
      if (pending) pending.turnId ||= item.turnId;
      const last = result.at(-1);
      if (last?.type === "images" && last.turnId === item.turnId) last.items.push(item);
      else result.push({ type: "images", items: [item], turnId: item.turnId });
    } else {
      flush();
      result.push({ type: "item", item });
    }
  }
  flush();
  return result;
}
