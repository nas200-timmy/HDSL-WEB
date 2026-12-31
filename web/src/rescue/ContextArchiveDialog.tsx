import { useCallback, useEffect, useState } from "react";
import { CloseIcon } from "../components/icons";

interface ArchiveItem {
  index: number;
  role: string;
  model?: string;
  content: string;
  thinking?: string;
  toolCallId?: string;
  name?: string;
  toolCalls?: { id: string; name: string; arguments: string }[];
}

interface ArchivePageResponse {
  archiveCount: number;
  totalMatched: number;
  from: number;
  reverse: boolean;
  items: ArchiveItem[];
}

const ROLE_LABEL: Record<string, string> = {
  user: "用户", assistant: "助手", tool: "工具结果", system: "系统",
};

const PAGE_SIZE = 20;

export function ContextArchiveDialog({
  sessionId, open, onClose, onCountUpdate,
}: {
  sessionId: string | null;
  open: boolean;
  onClose: () => void;
  onCountUpdate?: (count: number) => void;
}) {
  const [items, setItems] = useState<ArchiveItem[]>([]);
  const [totalMatched, setTotalMatched] = useState(0);
  const [archiveCount, setArchiveCount] = useState(0);
  const [inputQuery, setInputQuery] = useState("");
  const [query, setQuery] = useState("");
  const [role, setRole] = useState("all");
  const [reverse, setReverse] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const fetchPage = useCallback(async (from: number, append: boolean, q: string, r: string, rev: boolean) => {
    if (!sessionId) return;
    setBusy(true);
    setError(null);
    try {
      const params = new URLSearchParams();
      if (q.trim()) params.set("query", q.trim());
      if (r !== "all") params.set("role", r);
      params.set("from", String(from));
      params.set("count", String(PAGE_SIZE));
      if (rev) params.set("reverse", "true");
      const res = await fetch(
        `/api/rescue/sessions/${encodeURIComponent(sessionId)}/context-archive?${params.toString()}`,
        { credentials: "same-origin", cache: "no-store" },
      );
      if (!res.ok) throw new Error(`读取归档失败（HTTP ${res.status}）`);
      const data = (await res.json()) as ArchivePageResponse;
      setItems((prev) => (append ? [...prev, ...data.items] : data.items));
      setTotalMatched(data.totalMatched);
      setArchiveCount(data.archiveCount);
      onCountUpdate?.(data.archiveCount);
    } catch (e) {
      setError(e instanceof Error ? e.message : "读取归档失败");
    } finally {
      setBusy(false);
    }
  }, [sessionId, onCountUpdate]);

  useEffect(() => {
    if (!open || !sessionId) return;
    setItems([]);
    setInputQuery("");
    setQuery("");
    setRole("all");
    setReverse(false);
    void fetchPage(0, false, "", "all", false);
  }, [open, sessionId, fetchPage]);

  if (!open) return null;

  const applyFilter = () => {
    setQuery(inputQuery);
    setItems([]);
    void fetchPage(0, false, inputQuery, role, reverse);
  };

  const exportMarkdown = async () => {
    if (!sessionId) return;
    // Pull all matching pages (capped at 5000) so export contains the full filtered archive.
    const params = new URLSearchParams();
    if (query.trim()) params.set("query", query.trim());
    if (role !== "all") params.set("role", role);
    if (reverse) params.set("reverse", "true");
    let from = 0;
    const all: ArchiveItem[] = [];
    try {
      while (from < 5000) {
        params.set("from", String(from));
        params.set("count", "100");
        const res = await fetch(
          `/api/rescue/sessions/${encodeURIComponent(sessionId)}/context-archive?${params.toString()}`,
          { credentials: "same-origin", cache: "no-store" },
        );
        if (!res.ok) break;
        const data = (await res.json()) as ArchivePageResponse;
        all.push(...data.items);
        from += data.items.length;
        if (data.items.length === 0 || from >= data.totalMatched) break;
      }
    } catch { /* export what we got */ }
    const lines: string[] = [`# 压缩归档上下文（共导出 ${all.length} 条）`, ""];
    for (const it of all) {
      lines.push(`## #${it.index} · ${ROLE_LABEL[it.role] ?? it.role}${it.model ? ` · ${it.model}` : ""}`, "");
      if (it.thinking) lines.push("**思考过程：**", "", "```text", it.thinking, "```", "");
      if (it.content) lines.push(it.content, "");
      for (const tc of it.toolCalls ?? []) {
        lines.push(`**工具调用 ${tc.name}：**`, "", "```json", tc.arguments, "```", "");
      }
    }
    const blob = new Blob([lines.join("\n")], { type: "text/markdown;charset=utf-8" });
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    a.href = url;
    a.download = `context-archive-${sessionId.slice(0, 8)}.md`;
    document.body.appendChild(a);
    a.click();
    a.remove();
    URL.revokeObjectURL(url);
  };

  return (
    <div className="rw-modal-overlay" onMouseDown={(e) => { if (e.target === e.currentTarget) onClose(); }}>
      <div className="rw-modal wide context-archive-modal" role="dialog" aria-modal="true" aria-label="查看归档上下文" style={{ maxHeight: "88vh" }}>
        <div className="rw-modal-head">
          <span>查看归档上下文{archiveCount > 0 ? `（已归档 ${archiveCount} 条）` : ""}</span>
          <button className="rw-icon-btn" onClick={onClose} title="关闭"><CloseIcon size={16} /></button>
        </div>
        <div className="rw-modal-body" style={{ display: "flex", flexDirection: "column", gap: 10, minHeight: 0 }}>
          <p className="chat-settings-hint" style={{ margin: 0 }}>
            这里是历次上下文压缩时被摘要替换掉的早期消息原文（只读归档，不影响当前对话；模型也可通过 RecallContext 检索）。
          </p>
          <div style={{ display: "flex", gap: 6, flexWrap: "wrap", alignItems: "center" }}>
            <input
              className="input"
              style={{ flex: 1, minWidth: 160 }}
              placeholder="搜索正文、思考或工具参数关键字…"
              value={inputQuery}
              onChange={(e) => setInputQuery(e.target.value)}
              onKeyDown={(e) => { if (e.key === "Enter") applyFilter(); }}
            />
            <select
              className="input"
              value={role}
              onChange={(e) => {
                const r = e.target.value;
                setRole(r);
                void fetchPage(0, false, query, r, reverse);
              }}
            >
              <option value="all">全部角色</option>
              <option value="user">用户</option>
              <option value="assistant">助手</option>
              <option value="tool">工具结果</option>
            </select>
            <button
              className="btn btn-text"
              onClick={() => {
                const rev = !reverse;
                setReverse(rev);
                void fetchPage(0, false, query, role, rev);
              }}
            >
              {reverse ? "时间：新→旧" : "时间：旧→新"}
            </button>
            <button className="btn btn-outline" disabled={busy} onClick={applyFilter}>搜索</button>
            <button className="btn btn-text" disabled={items.length === 0} onClick={() => void exportMarkdown()}>导出 Markdown</button>
          </div>
          {error && <div className="rw-auth-msg error">{error}</div>}
          <div style={{ overflowY: "auto", minHeight: 220, maxHeight: "55vh", display: "flex", flexDirection: "column", gap: 10, paddingRight: 4 }}>
            {items.length === 0 && !busy && (
              <div className="chat-settings-hint" style={{ padding: "24px 0", textAlign: "center" }}>
                {query || role !== "all" ? "没有符合筛选条件的归档消息。" : "当前会话还没有压缩归档的早期消息。"}
              </div>
            )}
            {items.map((it) => (
              <div key={it.index} className="card-opaque" style={{ padding: 10, borderRadius: 8 }}>
                <div style={{ display: "flex", gap: 8, fontSize: 12, opacity: 0.75, marginBottom: 4 }}>
                  <span>#{it.index + 1}</span>
                  <b>{ROLE_LABEL[it.role] ?? it.role}{it.name ? ` · ${it.name}` : ""}</b>
                  {it.model && <span>{it.model}</span>}
                </div>
                {it.thinking && (
                  <details style={{ marginBottom: 6 }}>
                    <summary style={{ cursor: "pointer", fontSize: 12 }}>思考过程（{it.thinking.length} 字）</summary>
                    <pre style={{ whiteSpace: "pre-wrap", wordBreak: "break-word", fontSize: 12, margin: "6px 0 0" }}>{it.thinking}</pre>
                  </details>
                )}
                {it.content && (
                  <pre style={{ whiteSpace: "pre-wrap", wordBreak: "break-word", fontFamily: "inherit", fontSize: 13, margin: 0 }}>{it.content}</pre>
                )}
                {it.toolCalls && it.toolCalls.length > 0 && (
                  <div style={{ marginTop: 6, display: "flex", flexDirection: "column", gap: 4 }}>
                    {it.toolCalls.map((tc, i) => (
                      <details key={tc.id || i} style={{ fontSize: 12 }}>
                        <summary style={{ cursor: "pointer" }}>工具调用：{tc.name}</summary>
                        <pre style={{ whiteSpace: "pre-wrap", wordBreak: "break-all", background: "var(--monet-surface-container-low)", padding: 6, borderRadius: 4 }}>{tc.arguments}</pre>
                      </details>
                    ))}
                  </div>
                )}
              </div>
            ))}
          </div>
          <div style={{ display: "flex", alignItems: "center", gap: 10, justifyContent: "space-between", flexWrap: "wrap" }}>
            <span className="chat-settings-hint">已显示 {items.length} / {totalMatched} 条匹配</span>
            {items.length < totalMatched && (
              <button className="btn btn-outline" disabled={busy}
                onClick={() => void fetchPage(items.length, true, query, role, reverse)}>
                {busy ? "加载中…" : "加载更多"}
              </button>
            )}
          </div>
        </div>
      </div>
    </div>
  );
}
