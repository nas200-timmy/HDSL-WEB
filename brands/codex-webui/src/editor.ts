import { Compartment, EditorState, type Extension } from "@codemirror/state";
import {
  EditorView,
  drawSelection,
  highlightActiveLine,
  highlightActiveLineGutter,
  keymap,
  lineNumbers,
} from "@codemirror/view";
import { defaultKeymap, history, historyKeymap } from "@codemirror/commands";
import { bracketMatching, indentOnInput, syntaxHighlighting } from "@codemirror/language";
import {
  openSearchPanel,
  search,
  searchKeymap,
  closeSearchPanel,
  searchPanelOpen,
} from "@codemirror/search";
import { classHighlighter } from "@lezer/highlight";
import "./editor.css";

async function languageFor(path: string): Promise<Extension> {
  const ext = path.split(".").pop()?.toLowerCase();
  switch (ext) {
    case "js":
    case "jsx":
    case "mjs":
    case "cjs":
    case "ts":
    case "tsx":
    case "mts":
    case "cts":
      return (await import("@codemirror/lang-javascript")).javascript({
        typescript: ext.endsWith("ts") || ext === "tsx",
        jsx: ext === "jsx" || ext === "tsx",
      });
    case "py":
    case "pyi":
      return (await import("@codemirror/lang-python")).python();
    case "json":
    case "jsonc":
      return (await import("@codemirror/lang-json")).json();
    case "html":
    case "htm":
      return (await import("@codemirror/lang-html")).html();
    case "css":
      return (await import("@codemirror/lang-css")).css();
    case "md":
    case "mdx":
      return (await import("@codemirror/lang-markdown")).markdown();
    default:
      return [];
  }
}

export type EditorPosition = { line: number; column: number; selection: number };
function position(state: EditorState): EditorPosition {
  const range = state.selection.main;
  const line = state.doc.lineAt(range.head);
  return {
    line: line.number,
    column: range.head - line.from + 1,
    selection: range.to - range.from,
  };
}

export function mountEditor(
  parent: HTMLElement,
  path: string,
  doc: string,
  startWrapped: boolean,
  change: (text: string) => void,
  move: (value: EditorPosition) => void,
) {
  const wrap = new Compartment();
  const language = new Compartment();
  const view = new EditorView({
    parent,
    doc,
    extensions: [
      EditorView.contentAttributes.of({
        "aria-label": "File contents",
        tabindex: "0",
        spellcheck: "false",
        autocapitalize: "off",
        autocorrect: "off",
      }),
      EditorState.tabSize.of(2),
      history(),
      drawSelection(),
      lineNumbers(),
      highlightActiveLineGutter(),
      highlightActiveLine(),
      bracketMatching(),
      indentOnInput(),
      search({ top: true }),
      keymap.of([...searchKeymap, ...historyKeymap, ...defaultKeymap]),
      language.of([]),
      wrap.of(startWrapped ? EditorView.lineWrapping : []),
      syntaxHighlighting(classHighlighter),
      EditorView.updateListener.of((update) => {
        if (update.docChanged) change(update.state.doc.toString());
        if (update.docChanged || update.selectionSet) move(position(update.state));
      }),
    ],
  });
  view.focus();
  move(position(view.state));
  let live = true;
  // The editor is interactive before its optional language parser arrives.
  void languageFor(path)
    .then((extension) => {
      if (live) view.dispatch({ effects: language.reconfigure(extension) });
    })
    .catch(() => {
      /* Plain text mode still supports editing, search and undo. */
    });
  return {
    find: () => openSearchPanel(view),
    closeFind: () => searchPanelOpen(view.state) && closeSearchPanel(view),
    wrap: (enabled: boolean) => {
      view.dispatch({ effects: wrap.reconfigure(enabled ? EditorView.lineWrapping : []) });
      view.focus();
    },
    destroy: () => {
      live = false;
      view.destroy();
    },
  };
}
