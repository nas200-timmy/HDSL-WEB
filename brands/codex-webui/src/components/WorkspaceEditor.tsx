import { useEffect, useRef, useState } from "react";
import { Search, WrapText } from "lucide-react";
import type { EditorPosition, mountEditor } from "../editor";

type Props = {
  path: string;
  bytes: number;
  draft: string;
  ending: string | null;
  dirty: boolean;
  saving: boolean;
  saved: boolean;
  onChange: (text: string) => void;
};

export function WorkspaceEditor({
  path,
  bytes,
  draft,
  ending,
  dirty,
  saving,
  saved,
  onChange,
}: Props) {
  const host = useRef<HTMLDivElement>(null);
  const controller = useRef<ReturnType<typeof mountEditor> | null>(null);
  const [initial] = useState(() => draft);
  const [mode, setMode] = useState<"plain" | "loading" | "ready">(() =>
    bytes > 1024 * 1024 || initial.split("\n", 80001).length > 80000 ? "plain" : "loading",
  );
  const [startWrapped] = useState(() => window.matchMedia("(max-width: 700px)").matches);
  const [wrapped, setWrapped] = useState(startWrapped);
  const [position, setPosition] = useState<EditorPosition>({ line: 1, column: 1, selection: 0 });
  const change = useRef(onChange);
  change.current = onChange;
  const plain = mode === "plain";
  useEffect(() => {
    if (plain) return;
    let live = true;
    void import("../editor")
      .then(({ mountEditor }) => {
        if (!live || !host.current) return;
        controller.current = mountEditor(
          host.current,
          path,
          initial,
          startWrapped,
          (value) => change.current(value),
          setPosition,
        );
        setMode("ready");
      })
      .catch(() => {
        if (live) setMode("plain");
      });
    return () => {
      live = false;
      controller.current?.destroy();
      controller.current = null;
    };
  }, [initial, path, plain, startWrapped]);
  if (plain)
    return (
      <textarea
        className="file-editor"
        aria-label="File contents"
        autoFocus
        value={draft}
        onChange={(e) => onChange(e.target.value)}
        spellCheck={false}
      />
    );
  return (
    <div
      className="workspace-editor"
      onKeyDownCapture={(event) => {
        if (
          event.key === "Escape" &&
          !event.nativeEvent.isComposing &&
          controller.current?.closeFind()
        ) {
          event.preventDefault();
          event.stopPropagation();
        }
      }}
    >
      <div className="editor-host" ref={host} />
      {mode === "loading" && <p role="status">Opening editor…</p>}
      <div className="editor-status">
        <span className="edit-state" data-dirty={dirty} role="status">
          {saving ? "Saving…" : dirty ? "Unsaved" : saved ? "Saved" : "Editing"}
        </span>
        <span className="editor-position">
          Ln {position.line}, Col {position.column}
          {position.selection > 0 && " · " + position.selection + " selected"}
        </span>
        <span className="editor-format">UTF-8</span>
        <span className="editor-format">
          {ending === "\r\n" ? "CRLF" : ending === "\r" ? "CR" : "LF"}
        </span>
        <button
          type="button"
          disabled={mode !== "ready"}
          title="Toggle word wrap"
          aria-label="Word wrap"
          aria-pressed={wrapped}
          onClick={() => {
            controller.current?.wrap(!wrapped);
            setWrapped(!wrapped);
          }}
        >
          <WrapText />
        </button>
        <button
          type="button"
          disabled={mode !== "ready"}
          aria-label="Find and replace"
          title="Find and replace"
          onClick={() => controller.current?.find()}
        >
          <Search />
        </button>
      </div>
    </div>
  );
}
