import { useState } from "react";
import { Dialog } from "../components/Dialog";
import { ModelPicker, type ModelGroup } from "../pages/chat/ModelPicker";
import { rescueApi, type RescueConnection, type RescueSession } from "./rescueApi";

type PolicyMode = "inherit" | "preferred" | "enforced";

function resolveMode(session: RescueSession | null): PolicyMode {
  if (!session?.subagentModel) return "inherit";
  return session.subagentModelMode === "preferred" ? "preferred" : "enforced";
}

/// 会话级「子 Agent 模型策略」弹窗（懒加载 chunk，不进首屏同步 bundle）：
/// - inherit：跟随主会话模型；
/// - preferred：常用模型，主 Agent 仍可显式改派；
/// - enforced：强制锁定，传其它模型会被拒绝。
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
  const serverModel = session?.subagentModel ?? "";
  const serverCid = session?.subagentModelConnectionId ?? "";

  const [pending, setPending] = useState<{ mode: PolicyMode; cid: string; model: string } | null>(null);
  const [saving, setSaving] = useState(false);

  const mode = pending?.mode ?? serverMode;
  const model = mode === "inherit" ? "" : (pending?.model ?? serverModel);
  const cid = mode === "inherit" ? null : (pending?.cid ?? serverCid) || null;

  const save = async (nextMode: PolicyMode, nextCid: string, nextModel: string) => {
    if (!session || saving) return;
    const prev = { mode: serverMode, cid: serverCid, model: serverModel };
    // 后端仅在 model 非空时接受 preferred/enforced；清空 model 时传 preferred 即恢复 inherit。
    const apiMode = nextMode === "inherit" ? "preferred" : nextMode;
    setPending({ mode: nextMode, cid: nextCid, model: nextModel });
    setSaving(true);
    try {
      const updated = await rescueApi.setSubagentModelPolicy(
        session.id,
        nextCid || undefined,
        nextModel || undefined,
        apiMode,
      );
      onUpdated(updated);
      setPending(null);
    } catch (err) {
      setPending(prev);
      onError(err instanceof Error ? err.message : "保存子 Agent 模型设置失败");
    } finally {
      setSaving(false);
    }
  };

  const mainAccount = connections.find((c) => c.id === session?.connectionId)?.displayName;

  return (
    <Dialog open={open} title="子 Agent 模型策略" onClose={() => { setPending(null); onClose(); }}>
      <div style={{ display: "flex", flexDirection: "column", gap: 12, fontSize: 13 }}>
        <div style={{ display: "flex", flexWrap: "wrap", gap: 14 }}>
          {([
            ["inherit", "跟随主会话模型"],
            ["preferred", "常用子 Agent 模型（可显式覆盖）"],
            ["enforced", "强制限定"],
          ] as Array<[PolicyMode, string]>).map(([value, label]) => (
            <label key={value} style={{ display: "flex", alignItems: "center", gap: 6, cursor: "pointer" }}>
              <input
                type="radio"
                name="subagent-model-mode"
                checked={mode === value}
                disabled={!session || saving}
                onChange={() => {
                  if (value === "inherit") void save("inherit", "", "");
                  else if (model) void save(value, cid ?? "", model);
                  else setPending({ mode: value, cid: "", model: "" });
                }}
              />
              {label}
            </label>
          ))}
        </div>

        {mode !== "inherit" && (
          <ModelPicker
            groups={groups}
            account={cid}
            model={model || null}
            disabled={!session || saving}
            onPick={(account, pickedModel) => void save(mode, account, pickedModel)}
            onManage={() => {}}
            onAdd={() => {}}
          />
        )}

        <div style={{ fontSize: 12, color: "var(--monet-on-surface-variant, #666)", lineHeight: 1.6 }}>
          常用 = 不传 model 时优先用它，主模型仍可显式改派；强制 = 锁定，传其它模型会被拒绝。
          {mainAccount ? ` 主会话账户：${mainAccount}` : ""}
        </div>
      </div>
    </Dialog>
  );
}
