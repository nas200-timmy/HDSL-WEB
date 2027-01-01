import {
  Activity,
  ArrowDownToLine,
  ArrowUpFromLine,
  Check,
  CircleAlert,
  FileText,
  Image,
  MessagesSquare,
  Wifi,
  X,
} from "lucide-react";
import { useEffect, useRef, useState, useSyncExternalStore } from "react";
import { readTasks, subscribeTasks, type Task } from "../background";

const icons = {
  image: Image,
  preview: FileText,
  session: MessagesSquare,
  connection: Wifi,
  upload: ArrowUpFromLine,
  download: ArrowDownToLine,
};
const bytes = (size: number) =>
  size < 1024
    ? Math.round(size) + " B"
    : size < 1048576
      ? (size / 1024).toFixed(1) + " KiB"
      : (size / 1048576).toFixed(1) + " MiB";
function Row({ item, now }: { item: Task; now: number }) {
  const { kind, stage, name, loaded, total, end, outcome, cancel, transferAt, start } = item;
  const Icon = icons[kind];
  const time = end ?? now;
  const ratio = total && loaded != null ? Math.min(1, loaded / total) : undefined;
  const speed =
    transferAt && loaded && time - transferAt > 300 && (ratio ?? 0) < 1
      ? (loaded * 1000) / (time - transferAt)
      : 0;
  return (
    <div className="bg-row">
      <Icon />
      <div className="bg-body">
        <div className="bg-name" title={name}>
          {name}
        </div>
        <div className="bg-detail">
          {outcome === "cancelled"
            ? "Cancelled"
            : outcome === "failed"
              ? "Failed · " + stage
              : stage}
          {loaded != null && (total || loaded)
            ? " · " + bytes(loaded) + (total ? " / " + bytes(total) : "")
            : ""}
        </div>
        {!end && ratio != null && ratio < 1 && <progress max={1} value={ratio} aria-label={name} />}
        <div className="bg-metrics">
          {Math.max(0, (time - start) / 1000).toFixed(1)}s
          {speed > 0 ? " · " + bytes(speed) + "/s" : ""}
          {!end && ratio != null && ratio < 1 ? " · " + Math.floor(100 * ratio) + "%" : ""}
        </div>
      </div>
      {cancel ? (
        <button type="button" aria-label={"Cancel " + name} title="Cancel" onClick={cancel}>
          <X />
        </button>
      ) : outcome === "done" ? (
        <Check />
      ) : outcome === "failed" ? (
        <CircleAlert className="bg-failed" />
      ) : null}
    </div>
  );
}
export function BackgroundTasks({ compact = false }: { compact?: boolean }) {
  const items = useSyncExternalStore(subscribeTasks, readTasks);
  const live = items.filter((t) => t.end == null);
  const waiting = live.filter((t) => t.queued).length;
  const panel = useRef<HTMLDivElement>(null);
  const trigger = useRef<HTMLButtonElement>(null);
  const [open, setOpen] = useState(false);
  const [now, tick] = useState(performance.now.bind(performance));
  useEffect(() => {
    if (!open) return;
    const close = () => panel.current?.hidePopover();
    const key = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        e.preventDefault();
        e.stopPropagation();
        close();
        trigger.current?.focus();
      }
    };
    document.addEventListener("keydown", key, true);
    window.addEventListener("resize", close);
    const timer = live.length ? window.setInterval(() => tick(performance.now()), 300) : undefined;
    return () => {
      window.clearInterval(timer);
      document.removeEventListener("keydown", key, true);
      window.removeEventListener("resize", close);
    };
  }, [open, live.length]);
  const count = live.length;
  const label = count === 1 ? "1 task" : count + " tasks";
  return (
    <>
      <button
        ref={trigger}
        type="button"
        className={"bg-trigger" + (count ? " busy" : "") + (compact ? " compact" : "")}
        aria-expanded={open}
        aria-label="Background activity"
        title={count ? label : "Background activity"}
        onClick={() => {
          const el = panel.current!;
          if (el.matches(":popover-open")) {
            el.hidePopover();
            return;
          }
          const pos = trigger.current!.getBoundingClientRect();
          el.style.left = Math.max(10, Math.min(innerWidth - 366, pos.right - 346)) + "px";
          const above = pos.top > innerHeight / 2;
          el.style.top = above ? "auto" : pos.bottom + 8 + "px";
          el.style.bottom = above ? innerHeight - pos.top + 8 + "px" : "auto";
          el.style.maxHeight =
            Math.max(130, (above ? pos.top : innerHeight - pos.bottom) - 22) + "px";
          tick(performance.now());
          el.showPopover();
        }}
      >
        <Activity aria-hidden="true" />
        {count > 0 && <span>{compact ? count : label}</span>}
      </button>
      <div
        popover="auto"
        ref={panel}
        className="bg-panel"
        role="dialog"
        aria-label="Background activity"
        onToggle={(e) => setOpen(e.currentTarget.matches(":popover-open"))}
      >
        <div className="bg-heading">
          <strong>Background activity</strong>
          <button
            type="button"
            aria-label="Close activity"
            onClick={() => panel.current?.hidePopover()}
          >
            <X />
          </button>
        </div>
        <div className="bg-summary">
          {count ? count - waiting + " active · " + waiting + " queued" : "No active tasks"}
        </div>
        {open && live.map((item) => <Row key={item.id} item={item} now={now} />)}
        {open && items.length > count && (
          <>
            <div className="bg-recent">Recent</div>
            {items
              .filter((t) => t.end != null)
              .map((item) => (
                <Row key={item.id} item={item} now={now} />
              ))}
          </>
        )}
      </div>
    </>
  );
}
