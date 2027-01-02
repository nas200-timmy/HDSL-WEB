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
        aria-label="文件内容"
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
      {mode === "loading" && <p role="status">正在打开编辑器…</p>}
      <div className="editor-status">
        <span className="edit-state" data-dirty={dirty} role="status">
          {saving ? "Saving…" : dirty ? "Unsaved" : saved ? "Saved" : "Editing"}
        </span>
        <span className="editor-position">
          行 {position.line}，列 {position.column}
          {position.selection > 0 && " · 已选 " + position.selection + " 字符"}
        </span>
        <span className="editor-format">UTF-8</span>
        <span className="editor-format">
          {ending === "\r\n" ? "CRLF" : ending === "\r" ? "CR" : "LF"}
        </span>
        <button
          type="button"
          disabled={mode !== "ready"}
          title="切换自动换行"
          aria-label="自动换行"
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
          aria-label="查找与替换"
          title="查找与替换"
          onClick={() => controller.current?.find()}
        >
          <Search />
        </button>
      </div>
    </div>
  );
}
