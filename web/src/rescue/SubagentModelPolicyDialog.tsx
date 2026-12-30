import { useState } from "react";
import { Dialog } from "../components/Dialog";
import { ModelPicker, type ModelGroup } from "../pages/chat/ModelPicker";
import { rescueApi, type RescueConnection, type RescueSession } from "./rescueApi";

type PolicyMode = "inherit" | "preferred" | "enforced";

type PoolEntry = { connectionId?: string; model: string };

function poolKey(e: PoolEntry): string {
  return (e.connectionId ?? "") + "\0" + e.model;
}

function resolveMode(session: RescueSession | null): PolicyMode {
  if (!session) return "inherit";
  const m = session.subagentModelMode;
  if (m === "enforced") return "enforced";
  if (m === "preferred") return "preferred";
  return "inherit";
}

function resolvePool(session: RescueSession | null): PoolEntry[] {
  if (!session) return [];
  if (session.subagentModelPool && session.subagentModelPool.length > 0) {
    return session.subagentModelPool;
  }
  // Fallback: if there is a single subagentModel, seed the pool with it.
  if (session.subagentModel) {
    return [{ connectionId: session.subagentModelConnectionId, model: session.subagentModel }];
  }
  return [];
}

/// 会话级「子 Agent 模型策略」弹窗（懒加载 chunk，不进首屏同步 bundle）：
/// - inherit：跟随主会话模型；
/// - preferred：常用子 Agent 模型多选候选池（第一个为默认）；
/// - enforced：强制锁定（单选），传其它模型会被拒绝。
export function SubagentModelPolicyDialog({
  open,
  session,
  connections,
  groups,
  onClose,
  onUpdated,
  onError,
}: {
  open: boolean;
  session: RescueSession | null;
  connections: RescueConnection[];
  groups: ModelGroup[];
  onClose: () => void;
  onUpdated: (session: RescueSession) => void;
  onError: (message: string) => void;
}) {
  const serverMode = resolveMode(session);
  const serverPool = resolvePool(session);
  const serverEnforced: PoolEntry | null =
    serverMode === "enforced" && session?.subagentModel
      ? { connectionId: session.subagentModelConnectionId, model: session.subagentModel }
      : null;

  const [pendingMode, setPendingMode] = useState<PolicyMode | null>(null);
  const [localPool, setLocalPool] = useState<PoolEntry[] | null>(null);
  const [saving, setSaving] = useState(false);

  const mode = pendingMode ?? serverMode;
  const pool = localPool ?? serverPool;

  const connName = (cid?: string) => {
    if (!cid) return "";
    const c = connections.find((x) => x.id === cid);
    return c?.displayName ?? cid;
  };

  const save = async (nextMode: PolicyMode, models: PoolEntry[]) => {
    if (!session || saving) return;
    const prevMode = pendingMode;
    const prevPool = localPool;
    // inherit → 后端用 "preferred" + 空 models 表示
    const apiMode = nextMode === "inherit" ? "preferred" : nextMode;
    setPendingMode(nextMode);
    if (nextMode === "preferred") setLocalPool(models);
    setSaving(true);
    try {
      const updated = await rescueApi.setSubagentModelPolicy(session.id, apiMode, models);
      onUpdated(updated);
      setPendingMode(null);
      setLocalPool(null);
    } catch (err) {
      setPendingMode(prevMode);
      setLocalPool(prevPool);
      onError(err instanceof Error ? err.message : "保存子 Agent 模型设置失败");
    } finally {
      setSaving(false);
    }
  };

  const toggleModel = (account: string, model: string) => {
    const entry: PoolEntry = { connectionId: account || undefined, model };
    const key = poolKey(entry);
    const exists = pool.some((p) => poolKey(p) === key);
    if (exists) {
      setLocalPool(pool.filter((p) => poolKey(p) !== key));
    } else {
      setLocalPool([...pool, entry]);
    }
  };

  const removeModel = (idx: number) => {
    setLocalPool(pool.filter((_, i) => i !== idx));
  };

  const promoteModel = (idx: number) => {
    if (idx <= 0) return;
    const next = [...pool];
    const [item] = next.splice(idx, 1);
    next.unshift(item);
    setLocalPool(next);
  };

  const handleModeChange = (value: PolicyMode) => {
    if (value === "inherit") {
      // 立即保存：发空 models 数组恢复跟随
      void save("inherit", []);
    } else {
      // preferred / enforced：先切 UI，不立即保存
      setPendingMode(value);
    }
  };

  const mainAccount = connections.find((c) => c.id === session?.connectionId)?.displayName;
  const dirty = localPool !== null;

  return (
    <Dialog open={open} title="子 Agent 模型策略" onClose={() => { setPendingMode(null); setLocalPool(null); onClose(); }} wide>
      <div style={{ display: "flex", flexDirection: "column", gap: 12, fontSize: 13 }}>
        {/* 顶部三个单选 radio */}
        <div style={{ display: "flex", flexWrap: "wrap", gap: 14 }}>
          {([
            ["inherit", "跟随主会话模型"],
            ["preferred", "常用子 Agent 模型（多选候选池）"],
            ["enforced", "强制限定（单选）"],
          ] as Array<[PolicyMode, string]>).map(([value, label]) => (
            <label key={value} style={{ display: "flex", alignItems: "center", gap: 6, cursor: "pointer" }}>
              <input
                type="radio"
                name="subagent-model-mode"
                checked={mode === value}
                disabled={!session || saving}
                onChange={() => handleModeChange(value)}
              />
              {label}
            </label>
          ))}
        </div>

        {/* preferred：多选候选池 UI */}
        {mode === "preferred" && (
          <>
            <ModelPicker
              groups={groups}
              account={null}
              model={null}
              disabled={!session || saving}
              onPick={(account, m) => toggleModel(account, m)}
              onManage={() => {}}
              onAdd={() => {}}
            />
            <div style={{ marginTop: 4 }}>
              <div style={{ fontWeight: 500, marginBottom: 6 }}>
                已选常用模型（按勾选顺序，第一个为默认）：
                {pool.length > 0 ? ` ${pool.length} 个` : " 无"}
              </div>
              {pool.length === 0 && (
                <div style={{ color: "var(--monet-on-surface-variant, #888)", fontSize: 12 }}>
                  点击上方模型树添加候选模型，或切换回「跟随主会话模型」。
                </div>
              )}
              <div style={{ display: "flex", flexWrap: "wrap", gap: 6 }}>
                {pool.map((entry, idx) => (
                  <span
                    key={poolKey(entry) + "#" + idx}
                    style={{
                      display: "inline-flex",
                      alignItems: "center",
                      gap: 4,
                      padding: "3px 8px",
                      borderRadius: 4,
                      background: idx === 0
                        ? "var(--monet-primary-container, #d8e0ff)"
                        : "var(--monet-surface-variant, #e8e8e8)",
                      fontSize: 12,
                    }}
                  >
                    {idx === 0 && <span style={{ fontSize: 10, opacity: 0.7 }}>★</span>}
                    <span>{entry.model}</span>
                    {entry.connectionId && (
                      <span style={{ opacity: 0.6, fontSize: 11 }}>({connName(entry.connectionId)})</span>
                    )}
                    {idx !== 0 && (
                      <button
                        type="button"
                        title="设为首选（排第一）"
                        disabled={saving}
                        onClick={() => promoteModel(idx)}
                        style={{ background: "none", border: "none", cursor: "pointer", padding: "0 2px", fontSize: 12 }}
                      >
                        ↑
                      </button>
                    )}
                    <button
                      type="button"
                      title="移除"
                      disabled={saving}
                      onClick={() => removeModel(idx)}
                      style={{ background: "none", border: "none", cursor: "pointer", padding: "0 2px", fontSize: 13, opacity: 0.7 }}
                    >
                      ×
                    </button>
                  </span>
                ))}
              </div>
              <div style={{ marginTop: 8, display: "flex", gap: 8, alignItems: "center" }}>
                <button
                  type="button"
                  disabled={saving}
                  onClick={() => void save("preferred", pool)}
                  style={{
                    padding: "4px 14px",
                    borderRadius: 4,
                    background: "var(--monet-primary, #4a64cf)",
                    color: "#fff",
                    border: "none",
                    cursor: saving ? "wait" : "pointer",
                    fontSize: 12,
                  }}
                >
                  {saving ? "保存中…" : "保存常用候选池"}
                </button>
                {dirty && (
                  <span style={{ fontSize: 11, color: "var(--monet-on-surface-variant, #888)" }}>
                    （有未保存的改动）
                  </span>
                )}
              </div>
            </div>
          </>
        )}

        {/* enforced：单选 */}
        {mode === "enforced" && (
          <div>
            <div style={{ marginBottom: 6, fontSize: 12, color: "var(--monet-on-surface-variant, #666)" }}>
              {serverEnforced?.model
                ? <>当前强制模型：<strong>{serverEnforced.model}</strong>{serverEnforced.connectionId ? ` (${connName(serverEnforced.connectionId)})` : ""}</>
                : "尚未选择强制模型，请从下方选择："}
            </div>
            <ModelPicker
              groups={groups}
              account={serverEnforced?.connectionId ?? null}
              model={serverEnforced?.model || null}
              disabled={!session || saving}
              onPick={(account, m) => void save("enforced", [{ connectionId: account || undefined, model: m }])}
              onManage={() => {}}
              onAdd={() => {}}
            />
          </div>
        )}

        <div style={{ fontSize: 12, color: "var(--monet-on-surface-variant, #666)", lineHeight: 1.6 }}>
          常用候选池 = 子 Agent 不传 model 时默认用第一个（★），主 Agent 也可按任务需要显式选择候选池内其它模型或池外模型；
          强制 = 锁定，传其它模型会被拒绝。
          {mainAccount ? ` 主会话账户：${mainAccount}` : ""}
        </div>
      </div>
    </Dialog>
  );
}
