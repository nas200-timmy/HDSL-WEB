import { useMemo, useState } from "react";
import { Dialog } from "../components/Dialog";
import { KeyboardArrowDownIcon, SearchIcon, StorageIcon } from "../components/icons";
import { ModelCaps } from "../pages/chat/ModelCaps";
import type { ChatModelCapabilities } from "../types";
import type { RescueConnection, RescueSession } from "./rescueApi";
import { rescueApi } from "./rescueApi";

type PolicyMode = "inherit" | "preferred" | "enforced";
type PoolEntry = { connectionId?: string; model: string };
type Props = {
  open: boolean;
  session: RescueSession | null;
  connections: RescueConnection[];
  onClose: () => void;
  onUpdated: (session: RescueSession) => void;
  onError: (message: string) => void;
};

const SEP = "\u0000";
const UNKNOWN_CAPS: ChatModelCapabilities = {
  vision: false, files: false, reasoning: false, tools: true,
  maxContext: 0, maxOutput: 0, source: "unknown",
} as ChatModelCapabilities;

function entryKey(e: PoolEntry): string {
  return `${e.connectionId ?? ""}${SEP}${e.model}`;
}

function resolveMode(session: RescueSession | null): PolicyMode {
  if (!session || !session.subagentModel) return "inherit";
  return session.subagentModelMode === "preferred" ? "preferred" : "enforced";
}

function initialPool(session: RescueSession | null): PoolEntry[] {
  if (!session) return [];
  if (session.subagentModelPool && session.subagentModelPool.length > 0) {
    return session.subagentModelPool.map((e) => ({ connectionId: e.connectionId, model: e.model }));
  }
  if (session.subagentModel) {
    return [{ connectionId: session.subagentModelConnectionId, model: session.subagentModel }];
  }
  return [];
}

/// 会话级「子 Agent 模型策略」弹窗（懒加载 chunk，不进首屏同步 bundle）。
/// 直接在对话框里内联展开模型复选树：常用模式每行 checkbox 多选即时生效，
/// 强制模式每行 radio 单选即时生效，不再有二次弹窗或额外保存按钮。
export function SubagentModelPolicyDialog({
  open,
  session,
  connections,
  onClose,
  onUpdated,
  onError,
}: Props) {
  const serverMode = resolveMode(session);
  const serverPool = initialPool(session);

  const [pendingMode, setPendingMode] = useState<PolicyMode | null>(null);
  const [draftPool, setDraftPool] = useState<PoolEntry[] | null>(null);
  const [query, setQuery] = useState("");
  const [expanded, setExpanded] = useState<Set<string>>(() => new Set(connections.slice(0, 1).map((c) => c.id)));
  const [saving, setSaving] = useState(false);

  const mode = pendingMode ?? serverMode;
  const pool = draftPool ?? (mode === "enforced" && serverMode === "preferred"
    ? serverPool.slice(0, 1) : serverPool);

  const groups = useMemo(() => {
    return connections.map((c) => {
      const ids = Array.from(new Set([
        ...(c.models ?? []),
        ...(c.defaultModel ? [c.defaultModel] : []),
      ])).filter(Boolean);
      return {
        name: c.id,
        label: c.displayName,
        models: ids.map((id) => ({ id, capabilities: c.modelCapabilities?.[id] ?? UNKNOWN_CAPS })),
      };
    }).filter((g) => g.models.length > 0);
  }, [connections]);

  const isChecked = (cid: string, model: string) =>
    pool.some((p) => entryKey(p) === entryKey({ connectionId: cid || undefined, model }));

  const persist = async (nextMode: PolicyMode, nextPool: PoolEntry[]) => {
    if (!session || saving) return;
    const apiMode = nextMode === "inherit" ? "preferred" : nextMode;
    setPendingMode(nextMode);
    setDraftPool(nextPool);
    setSaving(true);
    try {
      const updated = await rescueApi.setSubagentModelPolicy(session.id, apiMode, nextPool);
      onUpdated(updated);
      setPendingMode(null);
      setDraftPool(null);
    } catch (err) {
      setPendingMode(null);
      setDraftPool(null);
      onError(err instanceof Error ? err.message : "保存子 Agent 模型设置失败");
    } finally {
      setSaving(false);
    }
  };

  const toggle = (cid: string, model: string) => {
    if (mode === "inherit") return;
    if (mode === "enforced") {
      void persist("enforced", [{ connectionId: cid || undefined, model }]);
      return;
    }
    const key = entryKey({ connectionId: cid || undefined, model });
    const exists = pool.some((p) => entryKey(p) === key);
    const next = exists
      ? pool.filter((p) => entryKey(p) !== key)
      : [...pool, { connectionId: cid || undefined, model }];
    void persist("preferred", next);
  };

  const removeEntry = (idx: number) => {
    if (mode === "preferred") void persist("preferred", pool.filter((_, i) => i !== idx));
  };

  const makeDefault = (idx: number) => {
    if (mode !== "preferred" || idx <= 0) return;
    const next = [...pool];
    const [it] = next.splice(idx, 1);
    next.unshift(it);
    void persist("preferred", next);
  };

  const q = query.trim().toLowerCase();
  const filtered = useMemo(() => {
    return groups
      .map((g) => {
        const hit = !q || g.label.toLowerCase().includes(q);
        return { g, models: hit ? g.models : g.models.filter((m) => m.id.toLowerCase().includes(q)) };
      })
      .filter((x) => x.models.length > 0);
  }, [groups, q]);

  const toggleGroup = (name: string) => {
    setExpanded((prev) => {
      const next = new Set(prev);
      if (next.has(name)) next.delete(name);
      else next.add(name);
      return next;
    });
  };

  const labelFor = (cid?: string) => connections.find((c) => c.id === cid)?.displayName ?? "";

  return (
    <Dialog open={open} title="子 Agent 模型策略" onClose={() => { setPendingMode(null); setDraftPool(null); onClose(); }} wide>
      <div style={{ display: "flex", flexDirection: "column", gap: 10, fontSize: 13 }}>
        <div style={{ display: "flex", flexWrap: "wrap", gap: 14 }}>
          {([
            ["inherit", "跟随主会话模型"],
            ["preferred", "常用子 Agent 模型（多选候选池）"],
            ["enforced", "强制限定（单选）"],
          ] as Array<[PolicyMode, string]>).map(([value, label]) => (
            <label key={value} style={{ display: "flex", alignItems: "center", gap: 5, cursor: "pointer" }}>
              <input
                type="radio"
                name="subagent-model-mode"
                checked={mode === value}
                disabled={!session || saving}
                onChange={() => {
                  if (value === "inherit") void persist("inherit", []);
                  else setPendingMode(value);
                }}
              />
              {label}
            </label>
          ))}
        </div>

        {mode !== "inherit" && (
          <div style={{ border: "1px solid var(--monet-outline-variant)", borderRadius: 4, overflow: "hidden" }}>
            <div className="chat-model-popup-head">
              <SearchIcon size={14} />
              <input
                value={query}
                placeholder={mode === "preferred" ? "搜索并勾选多个常用模型（勾上即生效）" : "搜索模型（单选锁定）"}
                onChange={(e) => setQuery(e.target.value)}
              />
              {mode === "preferred" && <span style={{ fontSize: 11, flex: "none" }}>已选 {pool.length} 个</span>}
            </div>

            <div className="chat-model-popup-list" style={{ maxHeight: 320, overflowY: "auto" }}>
              {filtered.length === 0 && (
                <div style={{ padding: 10, fontSize: 12, color: "var(--monet-on-surface-variant)" }}>没有匹配的模型</div>
              )}
              {filtered.map(({ g, models }) => {
                const openGroup = q ? true : expanded.has(g.name);
                const checkedInGroup = models.filter((m) => isChecked(g.name, m.id)).length;
                return (
                  <div key={g.name} className="chat-model-popup-tree" style={{ marginBottom: 4 }}>
                    <div className="chat-model-tree-row chat-model-tree-source">
                      <button type="button" className="chat-model-tree-toggle" onClick={() => toggleGroup(g.name)}>
                        <KeyboardArrowDownIcon
                          size={14}
                          className={`chat-model-popup-chevron${openGroup ? "" : " collapsed"}`}
                        />
                        <StorageIcon size={14} />
                        <span className="chat-model-tree-label">{g.label}</span>
                        {checkedInGroup > 0 && <span style={{ fontSize: 10, color: "var(--monet-primary)" }}>已勾 {checkedInGroup}</span>}
                        <span className="chat-model-popup-count">{models.length}</span>
                      </button>
                    </div>
                    {openGroup && models.map((m) => {
                      const checked = isChecked(g.name, m.id);
                      return (
                        <label
                          key={`${g.name}${SEP}${m.id}`}
                          className={`chat-model-popup-item${checked ? " selected" : ""}`}
                          style={{ cursor: "pointer", paddingLeft: 24 }}
                          title={`${g.label} / ${m.id}`}
                        >
                          <input
                            type={mode === "preferred" ? "checkbox" : "radio"}
                            name={mode === "preferred" ? undefined : "subagent-enforced-model"}
                            checked={checked}
                            disabled={saving}
                            onChange={() => toggle(g.name, m.id)}
                          />
                          <span className="chat-model-popup-id">{m.id}</span>
                          <span className="chat-model-popup-caps"><ModelCaps caps={m.capabilities} /></span>
                          {mode === "preferred" && pool.length > 0 && entryKey(pool[0]) === entryKey({ connectionId: g.name, model: m.id }) && (
                            <span style={{ fontSize: 10, color: "var(--monet-primary)", flex: "none" }}>★默认</span>
                          )}
                        </label>
                      );
                    })}
                  </div>
                );
              })}
            </div>
          </div>
        )}

        {mode === "preferred" && pool.length > 0 && (
          <div style={{ fontSize: 12 }}>
            <span style={{ color: "var(--monet-on-surface-variant)" }}>已选顺序（点名称设为默认）：</span>
            <div style={{ display: "flex", flexWrap: "wrap", gap: 5, marginTop: 4 }}>
              {pool.map((entry, i) => (
                <span
                  key={`${entryKey(entry)}#${i}`}
                  style={{
                    display: "inline-flex", alignItems: "center", gap: 4, padding: "2px 7px",
                    borderRadius: 4, background: i === 0 ? "var(--monet-primary-container)" : "var(--monet-surface-variant)",
                    fontSize: 11,
                  }}
                >
                  <button type="button" style={{ background: "none", border: "none", cursor: i > 0 ? "pointer" : "default", padding: 0, font: "inherit" }}
                    title={i === 0 ? "当前默认模型" : "设为默认"} onClick={() => makeDefault(i)}>
                    {i === 0 ? "★ " : ""}{entry.model}{labelFor(entry.connectionId) ? ` (${labelFor(entry.connectionId)})` : ""}
                  </button>
                  <button type="button" style={{ background: "none", border: "none", cursor: "pointer", padding: "0 2px", font: "inherit", opacity: 0.65 }}
                    title="移除" disabled={saving} onClick={() => removeEntry(i)}>×</button>
                </span>
              ))}
            </div>
          </div>
        )}

        <div style={{ fontSize: 11.5, color: "var(--monet-on-surface-variant)" }}>
          {mode === "preferred"
            ? "多选池：勾上立即生效。子 Agent 不传 model 默认用 ★ 首选，主 Agent 也可从池中或其它模型显式改派。"
            : mode === "enforced"
              ? "强制限定：单选，选上立即生效；本会话所有子 Agent 只能用该模型，传其它模型会被拒绝。"
              : "跟随主会话：子 Agent 默认与主会话当前模型一致。"}
        </div>
      </div>
    </Dialog>
  );
}
