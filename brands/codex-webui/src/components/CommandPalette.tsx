import { useEffect, useId, useRef, useState } from "react";
import {
  CornerDownLeft,
  FileCode2,
  FolderOpen,
  GitCompareArrows,
  MessageSquare,
  Search,
  Settings2,
  SquarePen,
  X,
  type LucideIcon,
} from "lucide-react";
import { useDialogFocus } from "../hooks/useDialogFocus";
import type { FileEntry, FileScope, Thread } from "../types";

type Props = {
  threads: Thread[];
  active?: string;
  hasChanges: boolean;
  canSearch: boolean;
  select: (id: string) => void;
  create: () => void;
  search: (
    query: string,
    scope: FileScope,
  ) => Promise<{ entries: FileEntry[]; truncated: boolean }>;
  openFile: (path: string, scope: FileScope) => void;
  openSettings: () => void;
  openChanges: () => void;
  close: () => void;
};
type Choice = { id: string; name: string; icon: LucideIcon; run: () => void; detail?: string };
type Matches = { term: string; entries: FileEntry[]; truncated?: boolean; failed?: boolean };

export function CommandPalette({
  threads,
  active,
  hasChanges,
  canSearch,
  select,
  create,
  search,
  openFile,
  openSettings,
  openChanges,
  close,
}: Props) {
  const [query, setQuery] = useState("");
  const [composing, setComposing] = useState(false);
  const [choice, setChoice] = useState("");
  const [matches, setMatches] = useState<Matches>();
  const dialog = useRef<HTMLElement>(null);
  const list = useId();
  useDialogFocus(dialog, close);

  const term = query.trim().toLowerCase();
  const lookup = canSearch && !composing && term.length >= 2;
  useEffect(() => {
    if (!lookup) return;
    let live = true;
    const timer = window.setTimeout(() => {
      void search(term, "workspace")
        .then((result) => {
          if (live) setMatches({ term, entries: result.entries, truncated: result.truncated });
        })
        .catch(() => {
          if (live) setMatches({ term, entries: [], failed: true });
        });
    }, 250);
    return () => {
      live = false;
      window.clearTimeout(timer);
    };
  }, [term, lookup, search]);

  const actions: Choice[] = [
    { id: "new", name: "New thread", icon: SquarePen, run: create },
    {
      id: "project",
      name: "Project files",
      icon: FolderOpen,
      run: () => openFile("", "workspace"),
    },
  ];
  if (active)
    actions.push({
      id: "session",
      name: "Session files",
      icon: FolderOpen,
      run: () => openFile("", "thread"),
    });
  if (hasChanges)
    actions.push({
      id: "changes",
      name: "Review changes",
      icon: GitCompareArrows,
      run: openChanges,
    });
  actions.push({ id: "settings", name: "Settings", icon: Settings2, run: openSettings });
  const result = lookup && matches?.term === term ? matches : undefined;
  const groups: { label: string; items: Choice[] }[] = [
    { label: "Actions", items: actions.filter((item) => item.name.toLowerCase().includes(term)) },
    {
      label: "Recent threads",
      items: threads
        .filter(
          (t) =>
            !term ||
            [t.name, t.preview, t.cwd].some((value) => value?.toLowerCase().includes(term)),
        )
        .slice(0, term ? 8 : 4)
        .map((t) => ({
          id: "thread-" + t.id,
          name: t.name || t.preview || "New thread",
          detail: t.id === active ? "Current" : t.cwd?.split("/").pop(),
          icon: MessageSquare,
          run: () => {
            if (t.id !== active) select(t.id);
          },
        })),
    },
    {
      label: "Project files",
      items: (result?.entries || []).slice(0, 12).map((file) => ({
        id: "file-" + file.path,
        name: file.name,
        detail: file.path.slice(0, -file.name.length),
        icon: FileCode2,
        run: () => openFile(file.path, "workspace"),
      })),
    },
  ];
  const items = groups.flatMap((group) => group.items);
  const selected = items.find((item) => item.id === choice) || items[0];
  const index = items.indexOf(selected);
  const selectItem = (item: Choice) => {
    close();
    item.run();
  };
  const activeId = index < 0 ? undefined : list + "-" + index;
  useEffect(() => {
    if (activeId) document.getElementById(activeId)?.scrollIntoView({ block: "nearest" });
  }, [activeId, term]);
  const status =
    lookup && !result
      ? "Searching project files…"
      : result?.failed
        ? "File search unavailable. Try again."
        : result && (result.truncated || result.entries.length > 12)
          ? "File results limited. Try a more specific path."
          : !items.length
            ? term.length < 2 && canSearch
              ? "Type at least two characters to find files."
              : "No matching results"
            : "";

  return (
    <div
      className="modal-layer quick-layer"
      onMouseDown={(event) => {
        if (event.target === event.currentTarget) close();
      }}
    >
      <section
        className="quick-panel"
        role="dialog"
        aria-modal="true"
        aria-label="Quick open"
        ref={dialog}
      >
        <div className="quick-search">
          <Search />
          <input
            data-dialog-focus
            role="combobox"
            aria-expanded="true"
            aria-controls={list}
            aria-activedescendant={activeId}
            aria-label="Search actions, threads and files"
            aria-autocomplete="list"
            placeholder={
              canSearch ? "Search threads, files, and actions…" : "Search threads and actions…"
            }
            autoComplete="off"
            autoCapitalize="none"
            spellCheck={false}
            maxLength={200}
            value={query}
            onCompositionStart={() => setComposing(true)}
            onCompositionEnd={() => setComposing(false)}
            onChange={(event) => {
              setQuery(event.target.value);
              setChoice("");
            }}
            onKeyDown={(event) => {
              if (event.nativeEvent.isComposing || composing || !selected) return;
              if (event.key === "Enter") {
                event.preventDefault();
                if (!event.repeat) selectItem(selected);
              } else if (event.key === "ArrowDown" || event.key === "ArrowUp") {
                event.preventDefault();
                const delta = event.key === "ArrowDown" ? 1 : -1;
                setChoice(items[(index + delta + items.length) % items.length].id);
              }
            }}
          />
          <button aria-label="Close quick open" onClick={close}>
            <kbd>Esc</kbd>
            <X />
          </button>
        </div>
        <div className="quick-results" role="listbox" id={list} aria-label="Results">
          {groups.map(
            (group) =>
              group.items.length > 0 && (
                <div key={group.label} role="group" aria-label={group.label}>
                  <h3>{group.label}</h3>
                  {group.items.map((item) => (
                    <div
                      key={item.id}
                      role="option"
                      id={list + "-" + items.indexOf(item)}
                      aria-selected={selected === item}
                      title={item.detail ? item.detail + " " + item.name : item.name}
                      onMouseDown={(event) => event.preventDefault()}
                      onMouseMove={() => setChoice(item.id)}
                      onClick={() => selectItem(item)}
                    >
                      <item.icon />
                      <span>{item.name}</span>
                      {item.detail && <small>{item.detail}</small>}
                      {item === selected && <CornerDownLeft className="quick-return" />}
                    </div>
                  ))}
                </div>
              ),
          )}
        </div>
        <div role="status" className="quick-status">
          {status}
        </div>
        <footer>
          <span>
            <kbd>↑</kbd>
            <kbd>↓</kbd> Navigate
          </span>
          <span>
            <kbd>↵</kbd> Open
          </span>
          <span>
            <kbd>Esc</kbd> Close
          </span>
        </footer>
      </section>
    </div>
  );
}
