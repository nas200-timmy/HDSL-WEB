import { useCallback, useEffect, useState } from "react";
import { Dialog, ConfirmDialog } from "../components/Dialog";
import { toast } from "../store";
import { requestDeveloperPassword, isElevationRequired } from "../elevation";
import { basePath } from "../base";

type TokenRow = {
  id: string;
  label: string;
  tokenPrefix: string;
  tier: string;
  workspace?: string;
  revoked: boolean;
  usedCount?: number;
  runningCount?: number;
  lastUsedAt?: string;
};

type TaskRow = {
  taskId: string;
  tokenId?: string;
  tokenLabel?: string;
  label?: string;
  requestId?: string;
  status: string;
  stopReason?: string;
  workdir?: string;
  durationMs?: number;
  toolCalls?: number;
  guardInterventions?: number;
  summary?: string;
};

async function extFetch<T>(path: string, init?: RequestInit): Promise<T> {
  const run = () => fetch(path, {
    credentials: "same-origin",
    cache: "no-store",
    ...init,
    headers: {
      ...(init?.body ? { "Content-Type": "application/json" } : {}),
      ...(init?.headers || {}),
    },
  });
  let res = await run();
  if (res.status === 403 && isElevationRequired(await res.clone().json().catch(() => ({})))) {
    if (await requestDeveloperPassword()) res = await run();
  }
  if (!res.ok) {
    const body = await res.json().catch(() => ({} as Record<string, unknown>));
    throw new Error((body.message || body.error || `HTTP ${res.status}`) as string);
  }
  return res.json();
}

const jsonPost = (body?: unknown): RequestInit => ({
  method: "POST",
  ...(body !== undefined ? { body: JSON.stringify(body) } : {}),
});

async function copyText(text: string): Promise<boolean> {
  try {
    await navigator.clipboard.writeText(text);
    return true;
  } catch {
    return false;
  }
}

function tierTag(tier: string) {
  if (tier === "diagnose") return { label: "环境检查", cls: "running" };
  if (tier === "propose") return { label: "提案审批", cls: "plain" };
  if (tier === "readonly") return { label: "只读(旧)", cls: "plain" };
  return { label: "受限执行", cls: "plain" };
}

export default function RescueExternalCard() {
  const [tokens, setTokens] = useState<TokenRow[]>([]);
  const [tasks, setTasks] = useState<TaskRow[]>([]);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  // 签发表单只在点“签发”弹窗里出现，平时不占主界面空间。
  const [issueOpen, setIssueOpen] = useState(false);
  const [label, setLabel] = useState("");
  const [tier, setTier] = useState("diagnose");
  const [maxConc, setMaxConc] = useState("2");
  const [issued, setIssued] = useState<{ plain: string; label: string } | null>(null);

  // 模拟无头调用：折叠在“试用无头调用”弹窗里，平时不占空间。
  const [simOpen, setSimOpen] = useState(false);
  const [simPrompt, setSimPrompt] = useState("");
  const [simTier, setSimTier] = useState("diagnose");
  const [simTaskId, setSimTaskId] = useState<string | null>(null);

  // 待审批提案：从 tasks 派生；详情（prompt）在轮询列表里通常只给摘要，展开时拉详情不可行（外部端点）则显示摘要。
  const [rejectTarget, setRejectTarget] = useState<string | null>(null);
  const [rejectReason, setRejectReason] = useState("");
  const [revokeAllOpen, setRevokeAllOpen] = useState(false);
  const [revokeTarget, setRevokeTarget] = useState<TokenRow | null>(null);

  const refresh = useCallback(async () => {
    try {
      const [t, s] = await Promise.all([
        extFetch<{ tokens?: TokenRow[] }>("/api/rescue-ext/admin/tokens"),
        extFetch<{ tasks?: TaskRow[] }>("/api/rescue-ext/tasks"),
      ]);
      setTokens(t.tokens ?? []);
      setTasks(s.tasks ?? []);
      setError(null);
    } catch (e) {
      setError(e instanceof Error ? e.message : "读取外部调用状态失败");
    }
  }, []);

  useEffect(() => {
    void refresh();
  }, [refresh]);

  useEffect(() => {
    const timer = window.setInterval(() => {
      if (document.visibilityState === "visible") void refresh();
    }, 4000);
    return () => window.clearInterval(timer);
  }, [refresh]);

  const activeTokens = tokens.filter((t) => !t.revoked);
  const pendingProposals = tasks.filter((t) => t.status === "propose_pending");
  const simTask = simTaskId ? tasks.find((t) => t.taskId === simTaskId) : undefined;
  const simTerminal = simTask && !["queued", "running"].includes(simTask.status);

  useEffect(() => {
    if (!simTaskId || simTerminal) return;
    const t = window.setInterval(() => void refresh(), 2000);
    return () => window.clearInterval(t);
  }, [simTaskId, simTerminal, refresh]);

  const doIssue = async () => {
    if (!label.trim()) return;
    setBusy(true);
    try {
      const r = await extFetch<{ token: string }>("/api/rescue-ext/admin/tokens", jsonPost({
        label: label.trim(),
        tier,
        maxConcurrent: Number(maxConc) || 2,
      }));
      setIssueOpen(false);
      setLabel("");
      setIssued({ plain: r.token, label: label.trim() });
      await refresh();
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "签发失败");
    } finally {
      setBusy(false);
    }
  };

  const doRevoke = async (t: TokenRow) => {
    try {
      await extFetch(`/api/rescue-ext/admin/tokens/${encodeURIComponent(t.id)}/revoke`, jsonPost());
      toast("success", `已吊销「${t.label}」`);
      setRevokeTarget(null);
      await refresh();
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "吊销失败");
    }
  };

  const doRevokeAll = async () => {
    try {
      const r = await extFetch<{ revoked?: number; cancelledTasks?: number }>(
        "/api/rescue-ext/admin/revoke-all", jsonPost());
      toast("success", `已熔断外部通道：吊销 ${r.revoked ?? 0} 个 token，终止 ${r.cancelledTasks ?? 0} 个任务`);
      setRevokeAllOpen(false);
      await refresh();
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "操作失败");
    }
  };

  const reviewProposal = async (taskId: string, approve: boolean) => {
    try {
      await extFetch(`/api/rescue-ext/admin/proposals/${encodeURIComponent(taskId)}/${approve ? "approve" : "reject"}`,
        jsonPost(approve ? {} : { reason: rejectReason || undefined }));
      setRejectTarget(null);
      setRejectReason("");
      toast("success", approve ? "已批准提案，开始执行" : "已拒绝提案");
      await refresh();
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "操作失败");
    }
  };

  const doSimulate = async () => {
    if (!simPrompt.trim()) return;
    setBusy(true);
    try {
      const r = await extFetch<{ taskId?: string }>("/api/rescue-ext/admin/simulate", jsonPost({
        prompt: simPrompt.trim(),
        tier: simTier,
      }));
      if (r.taskId) setSimTaskId(r.taskId);
      await refresh();
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "提交失败");
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="card">
      <div className="comp-row">
        <span className="comp-label">Rescue 外部调用（无头）</span>
        <span className="comp-value">
          <span className={`tag ${activeTokens.length > 0 ? "running" : "plain"}`}>
            有效 token {activeTokens.length} 个
          </span>
          {pendingProposals.length > 0 && (
            <span className="tag plain" style={{ marginLeft: 6 }}>待审批提案 {pendingProposals.length}</span>
          )}
          <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>仅本机 127.0.0.1</span>
        </span>
      </div>
      <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", padding: "4px 8px 0", lineHeight: 1.6 }}>
        给同一台机器上的品牌 Agent / 子代理用的外部调用钥匙（<span className="mono">POST /api/rescue-ext/submit</span>）。
        默认 <b>环境检查</b> 档只允许只读面板诊断工具（实例诊断、日志、JVM、网络探测），不开放命令行和文件读写。
      </p>

      {error && <div className="form-error" style={{ margin: "4px 8px 0" }}>{error}</div>}

      {/* 已签发的 token 列表：紧凑列表行，不做复杂表格 */}
      {activeTokens.length > 0 && (
        <div className="comp-row" style={{ alignItems: "flex-start" }}>
          <span className="comp-label" style={{ paddingTop: 4 }}>已签发的 token</span>
          <span className="comp-value" style={{ display: "grid", gap: 6 }}>
            {activeTokens.map((t) => {
              const tg = tierTag(t.tier);
              return (
                <div key={t.id} style={{ display: "flex", alignItems: "center", gap: 8, flexWrap: "wrap", fontSize: 12.5 }}>
                  <span style={{ fontWeight: 600 }}>{t.label}</span>
                  <span className={`tag ${tg.cls}`}>{tg.label}</span>
                  <span className="mono" style={{ fontSize: 11.5, color: "var(--monet-on-surface-variant)" }}>{t.tokenPrefix}…</span>
                  {t.runningCount ? <span style={{ fontSize: 11.5 }}>运行中 {t.runningCount}</span> : null}
                  <button className="btn btn-outline" style={{ marginLeft: "auto", height: 28, minHeight: 28, padding: "0 8px", fontSize: 12 }}
                    onClick={() => setRevokeTarget(t)}>吊销</button>
                </div>
              );
            })}
          </span>
        </div>
      )}

      {/* 待审批提案：只在有提案时出现 */}
      {pendingProposals.length > 0 && (
        <div className="comp-row" style={{ alignItems: "flex-start" }}>
          <span className="comp-label" style={{ paddingTop: 4 }}>待审批提案</span>
          <span className="comp-value" style={{ display: "grid", gap: 8 }}>
            {pendingProposals.map((p) => (
              <div key={p.taskId} style={{ border: "1px solid var(--monet-outline-variant)", borderRadius: 8, padding: 8, display: "grid", gap: 6 }}>
                <div style={{ fontSize: 12, fontWeight: 600 }}>{p.tokenLabel || p.label || "外部 Agent"} · 提案</div>
                <div style={{ fontSize: 12, whiteSpace: "pre-wrap", color: "var(--monet-on-surface)", lineHeight: 1.5 }}>
                  {p.summary || p.requestId || "外部提交的执行提案"}
                </div>
                <div style={{ display: "flex", gap: 8, justifyContent: "flex-end" }}>
                  <button className="btn btn-outline" onClick={() => { setRejectTarget(p.taskId); setRejectReason(""); }}>拒绝</button>
                  <button className="btn btn-raised" onClick={() => void reviewProposal(p.taskId, true)}>批准执行</button>
                </div>
              </div>
            ))}
          </span>
        </div>
      )}

      {/* 操作按钮行：与证书管理一致，右对齐紧凑按钮 */}
      <div style={{ display: "flex", justifyContent: "flex-end", gap: 8, padding: "10px 8px 6px", flexWrap: "wrap" }}>
        <button className="btn btn-outline ripple-host" onClick={() => { setSimOpen(true); setSimTaskId(null); }}>试用无头调用</button>
        <button className="btn btn-raised ripple-host" onClick={() => setIssueOpen(true)}>签发外部 token</button>
        <button className="btn btn-outline ripple-host" style={{ color: "var(--monet-error)" }} onClick={() => setRevokeAllOpen(true)}
          disabled={activeTokens.length === 0}>全部吊销</button>
      </div>
      <p style={{ fontSize: 11.5, color: "var(--monet-on-surface-variant)", padding: "0 8px 8px", lineHeight: 1.5 }}>
        调用示例：<span className="mono">{`curl -k -X POST ${window.location.origin}${basePath()}/api/rescue-ext/submit -H "Authorization: Bearer <token>" -H "Content-Type: application/json" -d '{"prompt":"...","requestId":"唯一ID"}'`}</span>
      </p>

      {/* 签发弹窗：与证书/DNS 凭证弹窗同一套 Dialog */}
      <Dialog open={issueOpen} title="签发 Rescue 外部 token" onClose={() => { if (!busy) setIssueOpen(false); }}>
        <div style={{ maxWidth: 520, display: "flex", flexDirection: "column", gap: 10 }}>
          <div className="form-row" style={{ marginBottom: 0 }}>
            <span className="form-label">备注名称</span>
            <input className="input" placeholder="例如：本机 Kimi Code" value={label} onChange={(e) => setLabel(e.target.value)} />
          </div>
          <div className="form-row" style={{ marginBottom: 0 }}>
            <span className="form-label">权限档位</span>
            <select className="input" value={tier} onChange={(e) => setTier(e.target.value)}>
              <option value="diagnose">环境检查（只读面板诊断工具，推荐）</option>
              <option value="propose">提案审批（须人工在网页批准后执行）</option>
              <option value="execute">受限执行（开放命令行与写文件，慎用）</option>
            </select>
          </div>
          <div className="form-row" style={{ marginBottom: 0 }}>
            <span className="form-label">并发上限</span>
            <input className="input" style={{ maxWidth: 120 }} value={maxConc} onChange={(e) => setMaxConc(e.target.value.replace(/\D/g, ""))} />
          </div>
          <div style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", lineHeight: 1.6 }}>
            token 仅在签发后显示一次，请立即复制保存。外调地址为 <span className="mono">127.0.0.1{window.location.origin.match(/:\d+/)?.[0] || ""}{basePath()}/api/rescue-ext/submit</span>，仅限本机回环。
          </div>
          <div style={{ display: "flex", justifyContent: "flex-end", gap: 8 }}>
            <button className="btn btn-outline" disabled={busy} onClick={() => setIssueOpen(false)}>取消</button>
            <button className="btn btn-raised" disabled={busy || !label.trim()} onClick={() => void doIssue()}>{busy ? "签发中…" : "签发"}</button>
          </div>
        </div>
      </Dialog>

      {/* 一次性明文 token 弹窗 */}
      <Dialog open={!!issued} title="外部 token 已签发（只显示这一次）" onClose={() => setIssued(null)}>
        {issued && (
          <div style={{ maxWidth: 560, display: "flex", flexDirection: "column", gap: 10 }}>
            <p style={{ fontSize: 13, margin: 0, color: "var(--monet-error)" }}>关闭此窗口后无法再次查看明文，请立即复制交给调用方。</p>
            <div style={{ padding: 10, border: "1px solid var(--monet-outline-variant)", borderRadius: 6, fontFamily: "monospace", fontSize: 13, wordBreak: "break-all", userSelect: "all" }}>{issued.plain}</div>
            <div style={{ display: "flex", justifyContent: "flex-end", gap: 8 }}>
              <button className="btn btn-outline" onClick={async () => {
                const ok = await copyText(issued.plain);
                toast(ok ? "success" : "error", ok ? "已复制 token" : "复制失败，请手动选中复制");
              }}>复制 token</button>
              <button className="btn btn-raised" onClick={() => setIssued(null)}>我已保存好</button>
            </div>
          </div>
        )}
      </Dialog>

      {/* 试用无头调用弹窗 */}
      <Dialog open={simOpen} title="试用无头外部调用（本机测试）" onClose={() => setSimOpen(false)}>
        <div style={{ maxWidth: 560, display: "flex", flexDirection: "column", gap: 10 }}>
          <div style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
            以“外部无头”方式提交一条提示词（服务端自动注入不可信来源声明并应用所选档位策略）。
          </div>
          <textarea className="input" rows={4} style={{ width: "100%", boxSizing: "border-box", resize: "vertical" }}
            placeholder="例如：用面板工具列出当前有哪些实例，汇总运行状态"
            value={simPrompt} onChange={(e) => setSimPrompt(e.target.value)} />
          <div style={{ display: "flex", alignItems: "center", gap: 8 }}>
            <span style={{ fontSize: 12.5 }}>档位：</span>
            <select className="input" style={{ maxWidth: 240 }} value={simTier} onChange={(e) => setSimTier(e.target.value)}>
              <option value="diagnose">环境检查（只读诊断工具）</option>
              <option value="propose">提案审批（进人工审批）</option>
              <option value="execute">受限执行（慎用）</option>
            </select>
          </div>
          {simTask && (
            <div style={{ padding: 8, border: "1px solid var(--monet-outline-variant)", borderRadius: 6, fontSize: 12.5 }}>
              当前测试任务状态：<b>{simTask.status}</b>
              {simTask.stopReason ? ` · ${simTask.stopReason}` : ""}
              {simTask.toolCalls !== undefined ? ` · 工具调用 ${simTask.toolCalls}` : ""}
              {simTask.guardInterventions ? ` · 护栏拦截 ${simTask.guardInterventions}` : ""}
            </div>
          )}
          <div style={{ display: "flex", justifyContent: "flex-end", gap: 8 }}>
            <button className="btn btn-outline" onClick={() => setSimOpen(false)}>关闭</button>
            <button className="btn btn-raised" disabled={busy || !simPrompt.trim()} onClick={() => void doSimulate()}>{busy ? "提交中…" : "以无头方式提交"}</button>
          </div>
        </div>
      </Dialog>

      {/* 拒绝提案理由 */}
      <Dialog open={!!rejectTarget} title="拒绝这条外部提案" onClose={() => setRejectTarget(null)}>
        <div style={{ maxWidth: 420, display: "flex", flexDirection: "column", gap: 10 }}>
          <input className="input" placeholder="拒绝理由（可选）" value={rejectReason} onChange={(e) => setRejectReason(e.target.value)} />
          <div style={{ display: "flex", justifyContent: "flex-end", gap: 8 }}>
            <button className="btn btn-outline" onClick={() => setRejectTarget(null)}>取消</button>
            <button className="btn btn-raised" onClick={() => rejectTarget && void reviewProposal(rejectTarget, false)}>确认拒绝</button>
          </div>
        </div>
      </Dialog>

      <ConfirmDialog open={revokeAllOpen} title="吊销全部外部 token 并终止任务" confirmLabel="全部吊销" danger
        onCancel={() => setRevokeAllOpen(false)} onConfirm={() => void doRevokeAll()}
        message={`将吊销全部 ${activeTokens.length} 个有效外部 token，并立即终止名下所有正在运行的外部任务。确定执行？`} />
      <ConfirmDialog open={!!revokeTarget} title="吊销这个外部 token" confirmLabel="吊销" danger
        onCancel={() => setRevokeTarget(null)} onConfirm={() => revokeTarget && void doRevoke(revokeTarget)}
        message={`确定吊销外部 token「${revokeTarget?.label}」并终止它名下的运行中任务？`} />
    </div>
  );
}
