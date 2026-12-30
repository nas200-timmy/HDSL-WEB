import { useMemo, useState } from "react";
import { Dialog } from "../components/Dialog";
import { rescueApi, type RescueConnection, type RescueSession } from "./rescueApi";

const SEP = "\u0000";

function encodeKey(cid: string, model: string): string {
  return model ? `${cid || ""}${SEP}${model}` : "";
}

function decodeKey(key: string): [string, string] {
  if (!key) return ["", ""];
  const idx = key.indexOf(SEP);
  if (idx < 0) return ["", key];
  return [key.slice(0, idx), key.slice(idx + 1)];
}

/// 会话级「子 Agent 模型策略」弹窗（懒加载 chunk，不进首屏同步 bundle）：
/// - 默认：子 Agent 跟随主会话当前模型（用户日常习惯不变）；
/// - 强制限定：本会话所有子 Agent（新建与 resume）只能使用选定模型，配合旗舰主模型 + flash 廉价执行者。
export function SubagentModelPolicyDialog({
  open,
  session,
  connections,
  onClose,
  onUpdated,
  onError,
}: {
  open: boolean;
  session: RescueSession | null;
  connections: RescueConnection[];
  onClose: () => void;
  onUpdated: (session: RescueSession) => void;
  onError: (message: string) => void;
}) {
  const enforcedModel = session?.subagentModel ?? "";
  const enforcedCid = session?.subagentModelConnectionId ?? "";
  const serverValue = encodeKey(enforcedCid, enforcedModel);
  const [pendingValue, setPendingValue] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);
  const value = pendingValue ?? serverValue;

  const groups = useMemo(() => {
    return connections
      .map((c) => ({
        conn: c,
        models: c.models && c.models.length > 0
          ? c.models
          : c.defaultModel ? [c.defaultModel] : [],
      }))
      .filter((g) => g.models.length > 0);
  }, [connections]);

  const apply = async (next: string) => {
    setPendingValue(next);
    if (!session) return;
    const [cid, m] = decodeKey(next);
    setSaving(true);
    try {
      const updated = await rescueApi.setSubagentModelPolicy(
        session.id,
        cid || undefined,
        m || undefined,
      );
      onUpdated(updated);
      setPendingValue(null);
      if (!m) onClose();
    } catch (err) {
      setPendingValue(null);
      onError(err instanceof Error ? err.message : "保存子 Agent 模型设置失败");
    } finally {
      setSaving(false);
    }
  };

  return (
    <Dialog open={open} title="子 Agent 模型策略" onClose={() => { setPendingValue(null); onClose(); }}>
      <div style={{ display: "flex", flexDirection: "column", gap: 12, fontSize: 13 }}>
        <div style={{ color: "var(--monet-on-surface-variant, #666)", lineHeight: 1.6 }}>
          <b>默认跟随主会话</b>（不强制）：模型自己决定何时派子 Agent，子 Agent 默认与主会话同一模型；主模型也可在工具参数里显式指定模型（旗舰自己负责架构设计与审查，派 flash 子 Agent 跑批量执行）。
          <br />
          <b>强制限定</b>：本会话所有子 Agent（新建和继续）都只能使用指定模型，主 Agent 传其它模型会被拒绝。典型搭配：主会话开旗舰模型做规划与验收，这里强制子 Agent 用廉价 flash 执行。
        </div>
        <label style={{ display: "flex", flexDirection: "column", gap: 6 }}>
          <span>子 Agent 可用模型</span>
          <select
            className="input"
            disabled={!session || saving}
            value={value}
            onChange={(e) => void apply(e.target.value)}
          >
            <option value="">
              默认跟随主会话模型{session ? `（当前 ${session.model}）` : ""}
            </option>
            {groups.map(({ conn, models }) => (
              <optgroup key={conn.id} label={`${conn.displayName}（${conn.billingKind === "subscription" ? "订阅" : conn.billingKind || "模型服务"}）`}>
                {models.map((m) => (
                  <option key={`${conn.id}${SEP}${m}`} value={encodeKey(conn.id, m)}>
                    {m}{conn.id === session?.connectionId ? " · 当前主会话账户" : ""}
                  </option>
                ))}
              </optgroup>
            ))}
          </select>
        </label>
        {enforcedModel && (
          <div style={{ fontSize: 12, color: "var(--monet-primary, #5c6bc0)" }}>
            当前生效：所有子 Agent 强制使用 <b>{enforcedModel}</b>（跨重启、会话压缩后仍保留）
          </div>
        )}
      </div>
    </Dialog>
  );
}
