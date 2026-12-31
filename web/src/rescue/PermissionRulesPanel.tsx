import { useCallback, useEffect, useState } from "react";
import { rescueApi, type PermissionRuleItem } from "./rescueApi";

const DECISION_LABEL: Record<string, string> = {
  allow: "始终允许",
  ask: "每次询问",
  deny: "拒绝",
};

const PLACEHOLDERS: Record<string, string> = {
  allow: "例如 Bash(npm test*) 或 Git(status*)（不支持 Bash(*) 或 python3 -c 等高危前缀）",
  ask: "例如 Bash(git push*) — 即使处于「按需询问/完全自动」也强制弹卡确认",
  deny: "例如 Bash(rm -rf*) 或 Read(**/*.env) — 任何模式下都拒绝",
};

/** 持久权限规则管理：写入 <data>/rescue/permission-rules.json，对运行中会话即时生效。 */
export function PermissionRulesPanel() {
  const [rules, setRules] = useState<PermissionRuleItem[]>([]);
  const [decision, setDecision] = useState<"allow" | "ask" | "deny">("ask");
  const [pattern, setPattern] = useState("");
  const [reason, setReason] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const refresh = useCallback(() => {
    rescueApi.listPermissionRules()
      .then((r) => setRules(r.rules ?? []))
      .catch((e) => setError(e instanceof Error ? e.message : "读取规则失败"));
  }, []);

  useEffect(() => { refresh(); }, [refresh]);

  const submit = async () => {
    if (!pattern.trim()) {
      setError("请填写规则模式（例如 Bash(npm test*)）");
      return;
    }
    setBusy(true);
    setError(null);
    try {
      const res = await rescueApi.addPermissionRule(decision, pattern.trim(), reason.trim() || undefined);
      setRules(res.rules ?? []);
      setPattern("");
      setReason("");
    } catch (e) {
      setError(e instanceof Error ? e.message : "保存规则失败");
    } finally {
      setBusy(false);
    }
  };

  const remove = async (rule: PermissionRuleItem) => {
    setBusy(true);
    try {
      const res = await rescueApi.removePermissionRule(rule.decision, rule.pattern);
      setRules(res.rules ?? []);
    } catch (e) {
      setError(e instanceof Error ? e.message : "删除规则失败");
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="rw-auth-card-block" style={{ marginTop: 12 }}>
      <div style={{ fontWeight: 600, marginBottom: 6 }}>持久权限规则（跨会话与重启生效）</div>
      <p className="chat-settings-hint" style={{ margin: "0 0 8px" }}>
        优先级：安全硬阻断与开发者 scope 门禁（永远不可绕过）→ 匹配的拒绝(deny) → 匹配的询问(ask) → 匹配的允许(allow) → 当前会话权限模式默认。
        规则写在 <code>&lt;data&gt;/rescue/permission-rules.json</code>。
      </p>
      {rules.length === 0 ? (
        <div className="chat-settings-hint">暂无自定义规则，按当前权限模式判断。</div>
      ) : (
        <div style={{ display: "flex", flexDirection: "column", gap: 6, marginBottom: 10 }}>
          {rules.map((r) => (
            <div key={`${r.decision}:${r.pattern}`} style={{ display: "flex", alignItems: "center", gap: 8, flexWrap: "wrap" }}>
              <span className={`rw-tag ${r.decision === "allow" ? "ok" : r.decision === "deny" ? "err" : ""}`}>
                {DECISION_LABEL[r.decision] ?? r.decision}
              </span>
              <code style={{ flex: 1, minWidth: 160, wordBreak: "break-all" }}>{r.pattern}</code>
              {r.reason && <span className="chat-settings-hint">{r.reason}</span>}
              <button className="btn btn-text" disabled={busy} onClick={() => void remove(r)}>删除</button>
            </div>
          ))}
        </div>
      )}
      <div style={{ display: "flex", gap: 6, flexWrap: "wrap", alignItems: "center" }}>
        <select className="input" value={decision} onChange={(e) => setDecision(e.target.value as typeof decision)}>
          <option value="ask">每次询问</option>
          <option value="allow">始终允许</option>
          <option value="deny">拒绝</option>
        </select>
        <input
          className="input"
          style={{ flex: 1, minWidth: 220 }}
          placeholder={PLACEHOLDERS[decision]}
          value={pattern}
          onChange={(e) => setPattern(e.target.value)}
          onKeyDown={(e) => { if (e.key === "Enter") void submit(); }}
        />
        <button className="btn btn-outline" disabled={busy} onClick={() => void submit()}>
          {busy ? "处理中…" : "添加规则"}
        </button>
      </div>
      <input
        className="input"
        style={{ marginTop: 6, width: "100%" }}
        placeholder="备注原因（可选）"
        value={reason}
        onChange={(e) => setReason(e.target.value)}
      />
      {error && <div className="rw-auth-msg error" style={{ marginTop: 6 }}>{error}</div>}
    </div>
  );
}
