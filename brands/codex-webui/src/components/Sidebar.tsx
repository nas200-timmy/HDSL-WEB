import {
  Archive,
  ArchiveRestore,
  Check,
  ListChecks,
  LoaderCircle,
  MoreHorizontal,
  MessageSquare,
  PanelLeftClose,
  Plus,
  Search,
  Trash2,
  X,
} from "lucide-react";
import { useEffect, useState } from "react";
import type { PendingInteraction, Thread } from "../types";
import { threadIsRunning } from "../thread-status";
import { CodexLogo } from "./CodexLogo";
import { BackgroundTasks } from "./BackgroundTasks";
import { ThreadList } from "./ThreadList";

const timeZone = "Asia/Shanghai";
const calendarDate = new Intl.DateTimeFormat("en-CA", {
  timeZone,
  year: "numeric",
  month: "2-digit",
  day: "2-digit",
});

function when(time: number) {
  const now = Date.now();
  const date = new Date(time * 1000);
  const day = calendarDate.format(date);
  if (day === calendarDate.format(now)) return "Today";
  // Shanghai's previous calendar day is 24 hours before the current time.
  if (day === calendarDate.format(now - 86_400_000)) return "Yesterday";
  return date.toLocaleDateString(undefined, { timeZone, month: "short", day: "numeric" });
}

type Props = {
  status: string;
  threads: Thread[];
  archivedThreads: Thread[];
  active?: string;
  select: (id: string) => void;
  create: () => void;
  archive: (id: string) => void;
  unarchive: (id: string) => void;
  remove: (id: string) => void;
  onCollapse?: () => void;
  onDismiss?: () => void;
  pendingInteractions?: PendingInteraction[];
  moreRecent?: boolean;
  moreArchived?: boolean;
  loadMore?: (view: "recent" | "archived") => void;
};

export function Sidebar({
  status,
  threads,
  archivedThreads,
  active,
  select,
  create,
  archive,
  unarchive,
  remove,
  onCollapse,
  onDismiss,
  pendingInteractions = [],
  moreRecent,
  moreArchived,
  loadMore,
}: Props) {
  const [query, setQuery] = useState("");
  const [view, setView] = useState<"recent" | "archived">("recent");
  const [menu, setMenu] = useState<string>();
  const [selecting, setSelecting] = useState(false);
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const source = view === "recent" ? threads : archivedThreads;
  const visibleThreads = source.filter((thread) =>
    (thread.name || thread.preview || "New thread").toLowerCase().includes(query.toLowerCase()),
  );
  useEffect(() => {
    setSelected(new Set());
    setSelecting(false);
    setMenu(undefined);
  }, [view]);
  useEffect(() => {
    if (view === "archived" && !archivedThreads.length) loadMore?.("archived");
  }, [view, archivedThreads.length]);
  const toggle = (id: string) =>
    setSelected((old) => {
      const next = new Set(old);
      next.has(id) ? next.delete(id) : next.add(id);
      return next;
    });
  const finishSelection = () => {
    setSelected(new Set());
    setSelecting(false);
  };
  const targets = visibleThreads.filter((thread) => selected.has(thread.id));
  const allVisibleSelected = targets.length > 0 && targets.length === visibleThreads.length;
  const batchMove = () => {
    targets.forEach(({ id }) => (view === "recent" ? archive(id) : unarchive(id)));
    finishSelection();
  };
  const batchDelete = () => {
    if (
      targets.length &&
      window.confirm(
        `Delete ${targets.length} selected ${targets.length === 1 ? "thread" : "threads"} permanently?\n\n${targets.map((thread) => thread.name || thread.preview || "New thread").join("\n")}`,
      )
    )
      targets.forEach(({ id }) => remove(id));
    finishSelection();
  };
  const deleteThread = (id: string) => {
    if (window.confirm("Delete this thread permanently?")) remove(id);
    setMenu(undefined);
  };

  return (
    <aside className="sidebar">
      <div className="sidebar-brand">
        <div>
          <span className="brand-icon">
            <CodexLogo />
          </span>
          <b>Codex</b>
        </div>
        <button
          className="sidebar-collapse"
          aria-label={onDismiss ? "Close threads" : "Collapse threads"}
          onClick={onDismiss || onCollapse}
        >
          <PanelLeftClose />
        </button>
      </div>
      <button className="new-thread" onClick={create}>
        <Plus />
        <span>New thread</span>
      </button>
      <label className="search-threads">
        <Search />
        <input
          value={query}
          onChange={(event) => {
            setQuery(event.target.value);
            setSelected(new Set());
          }}
          placeholder="Search threads"
        />
      </label>
      <div className="thread-tab-row">
        <div className="thread-tabs">
          <button className={view === "recent" ? "active" : ""} onClick={() => setView("recent")}>
            Recent <small>{threads.length}</small>
          </button>
          <button
            className={view === "archived" ? "active" : ""}
            onClick={() => setView("archived")}
          >
            Archived <small>{archivedThreads.length}</small>
          </button>
        </div>
        <button
          className={`select-threads ${selecting ? "active" : ""}`}
          aria-label={selecting ? "Cancel selection" : "Select threads"}
          onClick={() => {
            setSelecting(!selecting);
            setSelected(new Set());
          }}
        >
          <ListChecks />
        </button>
      </div>
      {selecting && (
        <div className="bulk-actions">
          <button
            className="bulk-select-all"
            disabled={!visibleThreads.length}
            aria-pressed={allVisibleSelected}
            onClick={() =>
              setSelected(
                allVisibleSelected ? new Set() : new Set(visibleThreads.map((thread) => thread.id)),
              )
            }
          >
            <span className={`thread-check ${allVisibleSelected ? "checked" : ""}`}>
              {allVisibleSelected ? <Check /> : null}
            </span>
            {targets.length} selected
          </button>
          <button
            aria-label={view === "recent" ? "Archive selected" : "Restore selected"}
            disabled={!targets.length}
            onClick={batchMove}
          >
            {view === "recent" ? <Archive /> : <ArchiveRestore />}
          </button>
          <button
            className="danger"
            aria-label="Delete selected"
            disabled={!targets.length}
            onClick={batchDelete}
          >
            <Trash2 />
          </button>
          <button aria-label="Cancel selection" onClick={finishSelection}>
            <X />
          </button>
        </div>
      )}
      <ThreadList view={view} query={query}>
        {visibleThreads.length ? (
          <>
            {visibleThreads.map((thread) => (
              <div
                className={`thread ${active === thread.id ? "active" : ""} ${selecting ? "selecting" : ""}`}
                key={thread.id}
                data-thread-id={thread.id}
              >
                <button
                  className="thread-main"
                  onClick={() => {
                    if (selecting) toggle(thread.id);
                    else {
                      select(thread.id);
                      onDismiss?.();
                    }
                  }}
                >
                  {!selecting && <MessageSquare className="thread-symbol" aria-hidden="true" />}
                  {selecting && (
                    <span className={`thread-check ${selected.has(thread.id) ? "checked" : ""}`}>
                      {selected.has(thread.id) && <Check />}
                    </span>
                  )}
                  <span>
                    <span className="thread-title">
                      <b title={thread.name || thread.preview || "New thread"}>
                        {thread.name || thread.preview || "New thread"}
                      </b>
                    </span>
                    <span className="thread-meta">
                      <small>
                        {thread.cwd ? `${thread.cwd.split("/").filter(Boolean).pop()} · ` : ""}
                        {when(thread.updatedAt)}
                      </small>
                      {pendingInteractions.some((item) => item.threadId === thread.id) ? (
                        <span
                          className="thread-attention"
                          title="This conversation needs your attention"
                        >
                          {pendingInteractions.some(
                            (item) => item.threadId === thread.id && item.type === "approval",
                          )
                            ? "Approval"
                            : "Answer"}
                        </span>
                      ) : (
                        threadIsRunning(thread) && (
                          <span
                            className="thread-running"
                            aria-label="Running"
                            title="Codex is working"
                          >
                            <LoaderCircle />
                            Running
                          </span>
                        )
                      )}
                    </span>
                  </span>
                </button>
                {!selecting && (
                  <button
                    className="thread-more"
                    aria-label="Thread actions"
                    onClick={() => setMenu(menu === thread.id ? undefined : thread.id)}
                  >
                    <MoreHorizontal />
                  </button>
                )}
                {menu === thread.id && (
                  <div className="thread-menu">
                    {view === "recent" ? (
                      <button
                        onClick={() => {
                          archive(thread.id);
                          setMenu(undefined);
                        }}
                      >
                        <Archive />
                        Archive
                      </button>
                    ) : (
                      <button
                        onClick={() => {
                          unarchive(thread.id);
                          setMenu(undefined);
                        }}
                      >
                        <ArchiveRestore />
                        Restore
                      </button>
                    )}
                    <button className="danger" onClick={() => deleteThread(thread.id)}>
                      <Trash2 />
                      Delete
                    </button>
                  </div>
                )}
              </div>
            ))}
          </>
        ) : (
          <div className="thread-empty">
            {query
              ? "No matching threads"
              : view === "archived"
                ? "No archived threads"
                : "No recent threads"}
          </div>
        )}
        {(view === "recent" ? moreRecent : moreArchived) && !query && (
          <button className="load-more-threads" onClick={() => loadMore?.(view)}>
            Load more
          </button>
        )}
      </ThreadList>
      <footer className="sidebar-footer">
        <span
          className={status === "Connected" ? "connection online" : "connection"}
          data-status={status}
        >
          <i />
          {status}
        </span>
        <BackgroundTasks />
      </footer>
    </aside>
  );
}
