/*
 * Rescue「外部接入」控制台：管理本机回环外部调用 token、监视外部任务、提供接入示例。
 * 只调用 /api/rescue-ext 下已冻结的管理/监视端点；浏览器会话鉴权，缺提权时走全局开发者密码弹窗。
 */
import { Fragment, useCallback, useEffect, useMemo, useRef, useState } from "react";
import { ApiError } from "../api";
import { ConfirmDialog } from "../components/Dialog";
import { basePath } from "../base";
import { isElevationRequired, requestDeveloperPassword } from "../elevation";
import { toast } from "../store";
import { tryCopyClipboardText } from "./clipboard";
import "./workbench.css";

export type ExternalTier = "diagnose" | "readonly" | "execute" | "propose";

export interface RescueExternalToken {
  id: string;
  label: string;
  tokenPrefix: string;
  tier: ExternalTier | string;
  workspace?: string | null;
  workspaceRoots?: string[] | null;
  rateLimitPerMin?: number | null;
  maxConcurrent?: number | null;
  maxToolCalls?: number | null;
  maxWallSeconds?: number | null;
  allowThinking?: boolean | null;
  createdAt?: string | null;
  lastUsedAt?: string | null;
  revoked?: boolean;
  usedCount?: number | null;
  runningCount?: number | null;
}

export interface RescueExternalTask {
  taskId: string;
  tokenId?: string;
  tokenLabel?: string;
  label?: string;
  requestId?: string;
  status: string;
  stopReason?: string | null;
  createdAt?: string | number | null;
  submittedAt?: string | number | null;
  startedAt?: string | number | null;
  finishedAt?: string | number | null;
  durationMs?: number | null;
  toolCalls?: number | null;
  guardInterventions?: number | null;
  workdir?: string | null;
  summary?: string | null;
  answer?: string | null;
  prompt?: string | null;
  proposal?: { prompt?: string; [key: string]: unknown } | null;
  guardActions?: unknown;
  outcome?: { guardActions?: unknown; [key: string]: unknown } | null;
}

interface IssueFormState {
  label: string;
  tier: ExternalTier;
  workspace: string;
  workspaceRoots: string;
  rateLimitPerMin: string;
  maxConcurrent: string;
  maxToolCalls: string;
  maxWallSeconds: string;
  allowThinking: boolean;
}

const INITIAL_FORM: IssueFormState = {
  label: "",
  tier: "diagnose",
  workspace: "",
  workspaceRoots: "",
  rateLimitPerMin: "20",
  maxConcurrent: "2",
  maxToolCalls: "25",
  maxWallSeconds: "300",
  allowThinking: false,
};

const TIER_META: Record<string, { label: string; hint: string; cls: string }> = {
  diagnose: {
    label: "环境检查 diagnose",
    hint: "仅开放只读面板诊断工具（实例诊断/日志/JVM/网络探测），不含 Bash 或文件读写，最安全，适合日常外部诊断。",
    cls: "tier-diagnose",
  },
  readonly: {
    label: "只读 readonly",
    hint: "兼容旧档：允许读取文件与查看状态，禁止文件写入与 Bash 执行。",
    cls: "tier-readonly",
  },
  propose: {
    label: "提案审批 propose",
    hint: "外部 Agent 只能产出修改提案，由人工审批后落地，适合代码评审场景。",
    cls: "tier-propose",
  },
  execute: {
    label: "受限执行 execute",
    hint: "允许在限定工作目录内执行命令与修改文件（仍受硬护栏约束）；品牌 Agent 自身已有 shell，此档一般不需要，仅特殊情况给可信调用方。",
    cls: "tier-execute",
  },
};

const TASK_STATUS_META: Record<string, { label: string; cls: string }> = {
  running: { label: "运行中", cls: "status-running" },
  queued: { label: "排队中", cls: "status-queued" },
  propose_pending: { label: "待审批提案", cls: "status-blocked" },
  rejected: { label: "已拒绝", cls: "status-cancelled" },
  completed: { label: "已完成", cls: "status-completed" },
  failed: { label: "失败", cls: "status-failed" },
  blocked: { label: "已拦截", cls: "status-blocked" },
  cancelled: { label: "已终止", cls: "status-cancelled" },
};

const TERMINAL_TASK_STATUS = new Set(["completed", "failed", "blocked", "cancelled", "rejected"]);

function jsonPost(body?: unknown): RequestInit {
  return {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body ?? {}),
  };
}

async function extFetch<T>(path: string, init?: RequestInit): Promise<T> {
  const url = `${basePath().replace(/\/+$/, "")}${path}`;
  const call = async () => {
    const res = await fetch(url, { credentials: "same-origin", cache: "no-store", ...init });
    const text = res.status === 204 ? "" : await res.text();
    let body: unknown = null;
    try { body = text ? JSON.parse(text) : null; } catch { body = null; }
    if (!res.ok) {
      const errCode = body && typeof body === "object" && typeof (body as { error?: unknown }).error === "string"
        ? (body as { error: string }).error : "";
      const human = body && typeof body === "object" && typeof (body as { message?: unknown }).message === "string"
        ? (body as { message: string }).message : "";
      throw new ApiError(res.status, human || errCode || `请求失败（HTTP ${res.status}）`);
    }
    return body as T;
  };
  try {
    return await call();
  } catch (e) {
    if (!isElevationRequired(e)) throw e;
    const ok = await requestDeveloperPassword();
    if (!ok) throw e;
    return call();
  }
}

function fmtTime(v?: string | number | null): string {
  if (v === null || v === undefined || v === "") return "—";
  const d = typeof v === "number" ? new Date(v) : new Date(v);
  return Number.isNaN(d.getTime()) ? String(v) : d.toLocaleString();
}

function fmtDuration(ms?: number | null): string {
  if (ms === null || ms === undefined || Number.isNaN(ms)) return "—";
  if (ms < 1000) return `${Math.round(ms)} ms`;
  const s = ms / 1000;
  if (s < 60) return `${s.toFixed(1)} s`;
  return `${Math.floor(s / 60)}m ${Math.round(s % 60)}s`;
}

function positiveInt(raw: string, fallback: number): number {
  const n = Number(raw);
  return Number.isFinite(n) && n > 0 ? Math.floor(n) : fallback;
}

function shellQuote(s: string): string {
  return `'${s.replace(/'/g, `'\\''`)}'`;
}

export function RescueExternalPanel() {
  const [tokens, setTokens] = useState<RescueExternalToken[]>([]);
  const [tasks, setTasks] = useState<RescueExternalTask[]>([]);
  const [loadingTokens, setLoadingTokens] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [showIssue, setShowIssue] = useState(false);
  const [form, setForm] = useState<IssueFormState>(INITIAL_FORM);
  const [busy, setBusy] = useState(false);
  const [issued, setIssued] = useState<{ token: string; label: string } | null>(null);
  const [savedChecked, setSavedChecked] = useState(false);
  const [expandedTasks, setExpandedTasks] = useState<Record<string, boolean>>({});
  const [simPrompt, setSimPrompt] = useState("");
  const [simTier, setSimTier] = useState<"diagnose" | "propose" | "execute">("diagnose");
  const [simSubmitting, setSimSubmitting] = useState(false);
  const [simTaskId, setSimTaskId] = useState<string | null>(null);
  const [simSnapshot, setSimSnapshot] = useState<RescueExternalTask | null>(null);
  const [rejectReasons, setRejectReasons] = useState<Record<string, string>>({});
  const [proposalBusyId, setProposalBusyId] = useState<string | null>(null);
  const [confirmState, setConfirmState] = useState<
    | { kind: "revoke"; token: RescueExternalToken }
    | { kind: "revokeAll" }
    | { kind: "cancelTask"; task: RescueExternalTask }
    | null
  >(null);
  const taskSeqRef = useRef(0);

  const origin = window.location.origin;
  const submitUrl = `${origin}${basePath().replace(/\/+$/, "")}/api/rescue-ext/submit`;
  const curlExample = useMemo(() => {
    const flags = window.location.protocol === "https:" ? "-k " : "";
    return [
      `curl ${flags}-sS -X POST ${shellQuote(submitUrl)} \\`,
      `  -H 'Content-Type: application/json' \\`,
      `  -H 'Authorization: Bearer <你的外部 token>' \\`,
      `  -d '{"prompt":"列出当前目录文件并总结用途","requestId":"'\"$(date +%s%N)\"'","wait":true,"waitSeconds":90}'`,
    ].join("\n");
  }, [submitUrl]);

  const pythonExample = useMemo(() => {
    const verifyLine = window.location.protocol === "https:"
      ? "    verify=False,  # 自签证书临时跳过；生产环境请改用受信 CA 证书并设 verify=True"
      : "    # 如面板启用自签 HTTPS，请传 verify=False（仅限临时测试；生产请用受信证书）";
    return [
      "import time, uuid, requests",
      "",
      `SUBMIT_URL = ${JSON.stringify(submitUrl)}`,
      "TOKEN = '<你的外部 token>'",
      "headers = {'Authorization': f'Bearer {TOKEN}'}",
      "",
      "# 1) 异步提交（wait=false 立即返回 taskId）",
      "r = requests.post(",
      "    SUBMIT_URL, headers=headers, timeout=30,",
      "    json={'prompt': '阅读 README 并总结项目结构', 'requestId': str(uuid.uuid4()), 'wait': False},",
      verifyLine,
      ")",
      "r.raise_for_status()",
      "data = r.json()",
      "task_id = data['taskId']",
      "",
      "# 2) 轮询任务结果（服务端同路径 GET /api/rescue-ext/tasks/{taskId}）",
      "poll_url = SUBMIT_URL.rsplit('/submit', 1)[0] + f'/tasks/{task_id}'",
      "while True:",
      "    p = requests.get(poll_url, headers=headers, timeout=30).json()",
      "    if p.get('status') not in ('queued', 'running', 'propose_pending'):",
      "        print(p.get('status'), p.get('answer'))",
      "        break",
      "    time.sleep(2)",
    ].join("\n");
  }, [submitUrl]);

  const loadTokens = useCallback(async () => {
    try {
      const res = await extFetch<{ tokens?: RescueExternalToken[] }>("/api/rescue-ext/admin/tokens");
      setTokens(res.tokens ?? []);
      setLoadError(null);
    } catch (e) {
      setLoadError(e instanceof Error ? e.message : "读取外部 token 失败");
    } finally {
      setLoadingTokens(false);
    }
  }, []);

  const loadTasks = useCallback(async () => {
    const seq = ++taskSeqRef.current;
    try {
      const res = await extFetch<{ tasks?: RescueExternalTask[] }>("/api/rescue-ext/tasks");
      if (seq !== taskSeqRef.current) return;
      setTasks(res.tasks ?? []);
    } catch {
      // 轮询失败静默，保留上一次快照
    }
  }, []);

  useEffect(() => { void loadTokens(); }, [loadTokens]);

  // 每 4 秒轮询任务；页签切走或浏览器不可见时停止轮询
  useEffect(() => {
    let timer: number | null = null;
    const stop = () => { if (timer !== null) { window.clearInterval(timer); timer = null; } };
    const start = () => {
      stop();
      if (document.visibilityState !== "visible") return;
      void loadTasks();
      timer = window.setInterval(() => {
        if (document.visibilityState === "visible") void loadTasks();
      }, 4000);
    };
    const onVis = () => start();
    start();
    document.addEventListener("visibilitychange", onVis);
    return () => { stop(); document.removeEventListener("visibilitychange", onVis); };
  }, [loadTasks]);

  const simTaskFromList = useMemo(
    () => (simTaskId ? tasks.find((t) => t.taskId === simTaskId) ?? null : null),
    [tasks, simTaskId],
  );

  // 模拟无头调用：每 2 秒从任务列表刷新匹配 taskId 的快照，终态后停止（组件卸载时清理）
  useEffect(() => {
    if (!simTaskId) return;
    let stopped = false;
    const tick = async () => {
      try {
        const res = await extFetch<{ tasks?: RescueExternalTask[] }>("/api/rescue-ext/tasks");
        if (stopped) return;
        const list = res.tasks ?? [];
        const found = list.find((t) => t.taskId === simTaskId) ?? null;
        if (found) {
          setSimSnapshot(found);
          if (TERMINAL_TASK_STATUS.has(found.status)) {
            setTasks(list);
            window.clearInterval(timer);
          }
        }
      } catch {
        // 轮询失败静默，继续重试
      }
    };
    const timer = window.setInterval(() => { void tick(); }, 2000);
    void tick();
    return () => { stopped = true; window.clearInterval(timer); };
  }, [simTaskId]);

  const simTask = simSnapshot ?? simTaskFromList;

  const submitSimulate = async () => {
    if (!simPrompt.trim()) { toast("error", "请填写要提交的提示词"); return; }
    setSimSubmitting(true);
    try {
      const res = await extFetch<{ taskId?: string }>(
        "/api/rescue-ext/admin/simulate",
        jsonPost({ prompt: simPrompt.trim(), tier: simTier }),
      );
      if (!res.taskId) throw new Error("服务端未返回 taskId");
      setSimTaskId(res.taskId);
      setSimSnapshot({ taskId: res.taskId, status: "queued" });
      toast("success", "已提交无头模拟任务");
      void loadTasks();
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "模拟调用提交失败");
    } finally {
      setSimSubmitting(false);
    }
  };

  const reviewProposal = async (task: RescueExternalTask, action: "approve" | "reject") => {
    setProposalBusyId(task.taskId);
    try {
      const reason = (rejectReasons[task.taskId] ?? "").trim();
      const path = `/api/rescue-ext/admin/proposals/${encodeURIComponent(task.taskId)}/${action}`;
      await extFetch(path, jsonPost(action === "reject" && reason ? { reason } : {}));
      toast("success", action === "approve" ? "已批准提案，开始执行" : "已拒绝该提案");
      void loadTasks();
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "审批操作失败");
    } finally {
      setProposalBusyId(null);
    }
  };

  const pendingProposals = useMemo(() => tasks.filter((t) => t.status === "propose_pending"), [tasks]);

  const copy = async (text: string, label: string) => {
    const ok = await tryCopyClipboardText(text);
    if (ok) toast("success", `已复制${label}`);
    else toast("error", "复制失败，请手动选中复制");
  };

  const submitIssue = async () => {
    if (!form.label.trim()) { toast("error", "请填写 token 名称（label）"); return; }
    setBusy(true);
    try {
      const roots = form.workspaceRoots.split("\n").map((s) => s.trim()).filter(Boolean);
      const body: Record<string, unknown> = {
        label: form.label.trim(),
        tier: form.tier,
        rateLimitPerMin: positiveInt(form.rateLimitPerMin, 20),
        maxConcurrent: positiveInt(form.maxConcurrent, 2),
        maxToolCalls: positiveInt(form.maxToolCalls, 25),
        maxWallSeconds: positiveInt(form.maxWallSeconds, 300),
        allowThinking: form.allowThinking,
      };
      if (form.workspace.trim()) body.workspace = form.workspace.trim();
      if (roots.length) body.workspaceRoots = roots;
      const res = await extFetch<{ token: string }>("/api/rescue-ext/admin/tokens", jsonPost(body));
      setIssued({ token: res.token, label: form.label.trim() });
      setSavedChecked(false);
      setShowIssue(false);
      setForm(INITIAL_FORM);
      void loadTokens();
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "签发失败");
    } finally {
      setBusy(false);
    }
  };

  const runConfirmed = async () => {
    if (!confirmState) return;
    setBusy(true);
    try {
      if (confirmState.kind === "revoke") {
        const r = await extFetch<{ revoked?: boolean; cancelledTasks?: number }>(
          `/api/rescue-ext/admin/tokens/${encodeURIComponent(confirmState.token.id)}/revoke`, jsonPost(),
        );
        toast("success", `已吊销「${confirmState.token.label}」，终止 ${r.cancelledTasks ?? 0} 个运行中任务`);
        void loadTokens();
        void loadTasks();
      } else if (confirmState.kind === "revokeAll") {
        const r = await extFetch<{ revoked?: number; cancelledTasks?: number }>(
          "/api/rescue-ext/admin/revoke-all", jsonPost(),
        );
        toast("success", `熔断完成：吊销 ${r.revoked ?? 0} 个 token，终止 ${r.cancelledTasks ?? 0} 个任务`);
        void loadTokens();
        void loadTasks();
      } else {
        await extFetch(`/api/rescue-ext/tasks/${encodeURIComponent(confirmState.task.taskId)}/cancel`, jsonPost());
        toast("success", "已发送终止指令");
        void loadTasks();
      }
      setConfirmState(null);
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "操作失败");
    } finally {
      setBusy(false);
    }
  };

  const activeTokens = tokens.filter((t) => !t.revoked).length;

  return (
    <div className="rwx-panel">
      <div className="rwx-toolbar">
        <div className="rwx-toolbar-text">
          外部调用仅允许本机回环（127.0.0.1 / ::1）直连，明文 token 只在签发时返回一次；管理操作需要网页登录与开发者密码授权。
        </div>
        <div className="rwx-actions">
          <button className="btn btn-outline" onClick={() => void loadTokens()}>刷新</button>
          <button
            className="btn btn-raised danger"
            onClick={() => setConfirmState({ kind: "revokeAll" })}
            disabled={busy}
          >
            一键熔断
          </button>
        </div>
      </div>

      {issued && (
        <section className="rw-auth-card-block rwx-secret-box">
          <div className="rwx-secret-title">⚠ 请立即保存「{issued.label}」的外部 token（明文仅此一次）</div>
          <p className="chat-settings-hint" style={{ margin: 0 }}>
            关闭此提示后将再也无法查看完整 token；服务端只保存哈希。请妥善存入调用方凭据库，切勿写入仓库或聊天记录。
          </p>
          <code className="rwx-secret-value">{issued.token}</code>
          <div className="rwx-actions">
            <button className="btn btn-raised" onClick={() => void copy(issued.token, " token 明文")}>复制 token</button>
            <button className="btn btn-outline" onClick={() => void copy(curlExample, " curl 示例")}>复制 curl 示例</button>
            <button className="btn btn-outline" onClick={() => void copy(pythonExample, " Python 示例")}>复制 Python 示例</button>
          </div>
          <label className="rwx-check-row">
            <input
              type="checkbox"
              checked={savedChecked}
              onChange={(e) => setSavedChecked(e.target.checked)}
            />
            我已妥善保存好该 token（确认后关闭）
          </label>
          <div className="rwx-actions">
            <button
              className="btn btn-raised"
              disabled={!savedChecked}
              onClick={() => { setIssued(null); setSavedChecked(false); }}
            >我已保存好，关闭提示</button>
          </div>
        </section>
      )}

      {/* 模拟无头调用卡片 */}
      <section className="rw-auth-card-block">
        <div className="rwx-card-head">
          <div>
            <div style={{ fontWeight: 600 }}>模拟无头调用（网页直接试一条外部请求）</div>
            <p className="chat-settings-hint" style={{ margin: "4px 0 0" }}>
              在这里以无头外部方式提交一条提示词（服务端自动注入不可信来源声明并使用对应外部策略），用于不用开外部工具就能测试外部通道。
            </p>
          </div>
        </div>
        <label className="rwx-field">
          <textarea
            className="input"
            rows={3}
            value={simPrompt}
            placeholder="例如：用 panel_diagnose_instance 看看有哪些实例，汇总它们的运行状态"
            onChange={(e) => setSimPrompt(e.target.value)}
          />
        </label>
        <div className="rwx-actions">
          <select
            className="input"
            style={{ width: "auto" }}
            value={simTier}
            onChange={(e) => setSimTier(e.target.value as "diagnose" | "propose" | "execute")}
          >
            <option value="diagnose">diagnose · 环境检查（默认）</option>
            <option value="propose">propose · 提案审批</option>
            <option value="execute">execute · 受限执行</option>
          </select>
          <button
            className="btn btn-raised"
            disabled={simSubmitting || !simPrompt.trim()}
            onClick={() => void submitSimulate()}
          >
            {simSubmitting ? "提交中…" : "以无头方式提交"}
          </button>
        </div>
        {simTask && (
          <div style={{ display: "flex", flexDirection: "column", gap: 8 }}>
            <div className="rwx-token-line">
              <span className={`rw-tag rwx-status ${(TASK_STATUS_META[simTask.status] ?? { cls: "status-queued" }).cls}`}>
                {(simTask.status === "running" || simTask.status === "queued") && <span className="rwx-spinner" />}
                {(TASK_STATUS_META[simTask.status] ?? { label: simTask.status }).label}
              </span>
              <span>护栏拦截：{simTask.guardInterventions ?? 0} 次</span>
              <span>工具调用：{simTask.toolCalls ?? 0} 次</span>
              <code className="rwx-mono rwx-muted">{simTask.taskId}</code>
            </div>
            <div className="rwx-muted">stopReason：<code>{simTask.stopReason || "—"}</code></div>
            {(simTask.answer || simTask.summary) && (
              <pre className="rwx-pre">{simTask.answer || simTask.summary}</pre>
            )}
            {simTask.status === "propose_pending" && (
              <p className="chat-settings-hint" style={{ margin: 0 }}>该任务生成了提案，请在下方「提案审批」卡片中处理。</p>
            )}
            {simTask.status !== "propose_pending" && !simTask.answer && (
              <p className="chat-settings-hint" style={{ margin: 0 }}>
                列表摘要不含完整回答，详细回答可前往对应会话（sessionId）或外部任务详情查看。
              </p>
            )}
          </div>
        )}
      </section>

      {/* propose 提案审批卡片区（无待审批提案时不显示） */}
      {pendingProposals.length > 0 && (
        <section className="rw-auth-card-block">
          <div className="rwx-card-head">
            <div>
              <div style={{ fontWeight: 600 }}>提案审批（{pendingProposals.length} 条待处理）</div>
              <p className="chat-settings-hint" style={{ margin: "4px 0 0" }}>
                以下 propose 外部任务正在等待人工审批，批准后才允许落地执行。
              </p>
            </div>
          </div>
          <div className="rwx-token-list">
            {pendingProposals.map((t) => {
              const promptText = t.prompt || t.proposal?.prompt || t.summary || "（暂无提案内容摘要）";
              const isBusy = proposalBusyId === t.taskId;
              return (
                <div key={t.taskId} className="rwx-token-row">
                  <div className="rwx-token-main">
                    <div className="rwx-token-line">
                      <strong>{t.tokenLabel || t.label || t.tokenId || "外部 token"}</strong>
                      <span className="rw-tag rwx-status status-blocked">待审批提案</span>
                    </div>
                    <div className="rwx-muted">
                      workdir：<span className="rwx-mono">{t.workdir || "默认目录"}</span>
                      {" · "}提交时间：{fmtTime(t.createdAt ?? t.submittedAt)}
                    </div>
                    <details>
                      <summary className="rwx-muted" style={{ cursor: "pointer" }}>提案内容（点击展开/收起）</summary>
                      <pre className="rwx-pre">{promptText}</pre>
                    </details>
                    <div className="rwx-actions">
                      <button className="btn btn-raised" disabled={isBusy} onClick={() => void reviewProposal(t, "approve")}>
                        {isBusy ? "处理中…" : "批准执行"}
                      </button>
                      <input
                        className="input"
                        style={{ flex: 1, minWidth: 160 }}
                        placeholder="拒绝理由（可选）"
                        value={rejectReasons[t.taskId] ?? ""}
                        onChange={(e) => setRejectReasons((prev) => ({ ...prev, [t.taskId]: e.target.value }))}
                      />
                      <button className="btn btn-outline danger" disabled={isBusy} onClick={() => void reviewProposal(t, "reject")}>拒绝</button>
                    </div>
                  </div>
                </div>
              );
            })}
          </div>
        </section>
      )}

      {/* Token 管理卡片 */}
      <section className="rw-auth-card-block">
        <div className="rwx-card-head">
          <div>
            <div style={{ fontWeight: 600 }}>外部 Token 管理</div>
            <p className="chat-settings-hint" style={{ margin: "4px 0 0" }}>
              共 {tokens.length} 个，未吊销 {activeTokens} 个。默认建议只签发 diagnose 档。
            </p>
          </div>
          <button className="btn btn-raised" onClick={() => setShowIssue((v) => !v)}>
            {showIssue ? "收起签发表单" : "签发外部 token"}
          </button>
        </div>

        {showIssue && (
          <div className="rwx-form">
            <div className="rwx-form-grid">
              <label className="rwx-field">
                <span>名称（label，必填）</span>
                <input className="input" value={form.label} placeholder="例如：kimi-code 子代理"
                  onChange={(e) => setForm({ ...form, label: e.target.value })} />
              </label>
              <label className="rwx-field">
                <span>档位（tier）</span>
                <select className="input" value={form.tier}
                  onChange={(e) => setForm({ ...form, tier: e.target.value as ExternalTier })}>
                  <option value="diagnose">diagnose · 环境检查（默认，最安全）</option>
                  <option value="readonly">readonly · 只读（兼容旧档）</option>
                  <option value="propose">propose · 提案审批</option>
                  <option value="execute">execute · 受限执行</option>
                </select>
              </label>
            </div>
            <p className="chat-settings-hint" style={{ margin: 0 }}>
              安全说明：{TIER_META[form.tier].hint}
            </p>
            <label className="rwx-field">
              <span>工作目录 workspace（留空表示默认 &lt;data&gt;/rescue/ext-ws/&lt;id&gt;）</span>
              <input className="input" value={form.workspace} placeholder="留空使用独立默认工作目录"
                onChange={(e) => setForm({ ...form, workspace: e.target.value })} />
            </label>
            <label className="rwx-field">
              <span>允许 workdir 根目录白名单 workspaceRoots（一行一个绝对路径，可留空）</span>
              <textarea className="input" rows={2} value={form.workspaceRoots} placeholder={"/data/projects/a\n/data/projects/b"}
                onChange={(e) => setForm({ ...form, workspaceRoots: e.target.value })} />
            </label>
            <div className="rwx-form-grid four">
              <label className="rwx-field">
                <span>每分钟频率上限</span>
                <input className="input" type="number" min={1} value={form.rateLimitPerMin}
                  onChange={(e) => setForm({ ...form, rateLimitPerMin: e.target.value })} />
              </label>
              <label className="rwx-field">
                <span>最大并发任务</span>
                <input className="input" type="number" min={1} value={form.maxConcurrent}
                  onChange={(e) => setForm({ ...form, maxConcurrent: e.target.value })} />
              </label>
              <label className="rwx-field">
                <span>单任务工具调用上限</span>
                <input className="input" type="number" min={1} value={form.maxToolCalls}
                  onChange={(e) => setForm({ ...form, maxToolCalls: e.target.value })} />
              </label>
              <label className="rwx-field">
                <span>单任务最长秒数</span>
                <input className="input" type="number" min={1} value={form.maxWallSeconds}
                  onChange={(e) => setForm({ ...form, maxWallSeconds: e.target.value })} />
              </label>
            </div>
            <p className="chat-settings-hint" style={{ margin: 0 }}>
              限额说明：默认 20 次/分钟、并发 2、工具调用 25 次、最长 300 秒；超限会触发 budget_exhausted 优雅收尾，防止烧模型额度。
            </p>
            <label className="rwx-check-row">
              <input type="checkbox" checked={form.allowThinking}
                onChange={(e) => setForm({ ...form, allowThinking: e.target.checked })} />
              允许返回思考过程 allowThinking（默认关闭，避免上下文污染）
            </label>
            <div className="rwx-actions">
              <button className="btn btn-raised" disabled={busy || !form.label.trim()} onClick={() => void submitIssue()}>
                {busy ? "签发中…" : "确认签发"}
              </button>
              <button className="btn btn-text" disabled={busy} onClick={() => setShowIssue(false)}>取消</button>
            </div>
          </div>
        )}

        {loadingTokens ? (
          <div className="rw-empty-small">加载中…</div>
        ) : loadError ? (
          <div className="rw-auth-msg err">{loadError}</div>
        ) : tokens.length === 0 ? (
          <div className="rw-empty-small">尚未签发任何外部 token。点击上方「签发外部 token」创建第一个只读令牌。</div>
        ) : (
          <div className="rwx-token-list">
            {tokens.map((t) => {
              const meta = TIER_META[t.tier] ?? { label: t.tier, cls: "" };
              return (
                <div key={t.id} className={`rwx-token-row${t.revoked ? " revoked" : ""}`}>
                  <div className="rwx-token-main">
                    <div className="rwx-token-line">
                      <strong>{t.label}</strong>
                      <span className={`rw-tag rwx-tier ${meta.cls}`}>{meta.label}</span>
                      {t.revoked && <span className="rw-tag">已吊销</span>}
                      {(t.runningCount ?? 0) > 0 && <span className="rw-tag on">运行中 {t.runningCount}</span>}
                    </div>
                    <div className="rwx-mono rwx-muted">{t.tokenPrefix}… · 已调用 {t.usedCount ?? 0} 次 · 最近使用：{fmtTime(t.lastUsedAt)}</div>
                    <div className="rwx-muted">
                      工作目录：<span className="rwx-mono">{t.workspace || "默认目录"}</span>
                      {t.workspaceRoots && t.workspaceRoots.length > 0 && <> · 白名单：{t.workspaceRoots.join(", ")}</>}
                    </div>
                    <div className="rwx-muted">
                      限额：{t.rateLimitPerMin ?? 20}/分 · 并发 {t.maxConcurrent ?? 2} · 工具 {t.maxToolCalls ?? 25} · 时长 {t.maxWallSeconds ?? 300}s
                      {t.allowThinking ? " · 返回思考" : ""} · 签发：{fmtTime(t.createdAt)}
                    </div>
                  </div>
                  {!t.revoked && (
                    <button className="btn btn-text danger" disabled={busy}
                      onClick={() => setConfirmState({ kind: "revoke", token: t })}>吊销</button>
                  )}
                </div>
              );
            })}
          </div>
        )}
      </section>

      {/* 任务监视卡片 */}
      <section className="rw-auth-card-block">
        <div className="rwx-card-head">
          <div>
            <div style={{ fontWeight: 600 }}>外部任务监视</div>
            <p className="chat-settings-hint" style={{ margin: "4px 0 0" }}>
              页面可见时每 4 秒自动刷新；点击任意行展开停止原因与护栏拦截明细。
            </p>
          </div>
          <button className="btn btn-text" onClick={() => void loadTasks()}>立即刷新</button>
        </div>
        {tasks.length === 0 ? (
          <div className="rw-empty-small">暂无外部任务</div>
        ) : (
          <div className="rwx-table-wrap">
            <table className="rwx-table">
              <thead>
                <tr>
                  <th>Token</th><th>requestId</th><th>workdir</th><th>状态</th>
                  <th>耗时</th><th>工具</th><th>护栏</th><th>操作</th>
                </tr>
              </thead>
              <tbody>
                {tasks.map((t) => {
                  const sm = TASK_STATUS_META[t.status] ?? { label: t.status, cls: "status-queued" };
                  const open = !!expandedTasks[t.taskId];
                  const guards = t.guardActions ?? t.outcome?.guardActions;
                  return (
                    <Fragment key={t.taskId}>
                      <tr className="rwx-task-tr" onClick={() => setExpandedTasks((p) => ({ ...p, [t.taskId]: !p[t.taskId] }))}>
                        <td>{t.tokenLabel || t.tokenId || "—"}</td>
                        <td className="rwx-mono rwx-ellipsis" title={t.requestId ?? ""}>{t.requestId || "—"}</td>
                        <td className="rwx-mono rwx-ellipsis" title={t.workdir ?? ""}>{t.workdir || "—"}</td>
                        <td>
                          <span className={`rw-tag rwx-status ${sm.cls}`}>
                            {t.status === "running" && <span className="rwx-spinner" />}{sm.label}
                          </span>
                        </td>
                        <td>{fmtDuration(t.durationMs)}</td>
                        <td>{t.toolCalls ?? 0}</td>
                        <td>
                          {(t.guardInterventions ?? 0) > 0
                            ? <span className="rwx-guard-warn">{t.guardInterventions} 次</span>
                            : <span>{t.guardInterventions ?? 0}</span>}
                        </td>
                        <td onClick={(e) => e.stopPropagation()}>
                          {(t.status === "running" || t.status === "queued") && (
                            <button className="btn btn-text danger" onClick={() => setConfirmState({ kind: "cancelTask", task: t })}>终止</button>
                          )}
                        </td>
                      </tr>
                      {open && (
                        <tr key={`${t.taskId}-detail`} className="rwx-detail-tr">
                          <td colSpan={8}>
                            <div>任务 ID：<code>{t.taskId}</code> · stopReason：<code>{t.stopReason || "—"}</code></div>
                            <div>创建：{fmtTime(t.createdAt)} · 开始：{fmtTime(t.startedAt)} · 结束：{fmtTime(t.finishedAt)}</div>
                            {guards !== undefined && guards !== null && (
                              <pre className="rwx-pre">护栏明细：{JSON.stringify(guards, null, 2)}</pre>
                            )}
                          </td>
                        </tr>
                      )}
                    </Fragment>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
      </section>

      {/* 接入示例卡片 */}
      <section className="rw-auth-card-block">
        <div className="rwx-card-head">
          <div style={{ fontWeight: 600 }}>接入示例（仅回环本机可用）</div>
        </div>
        <p className="chat-settings-hint" style={{ margin: 0 }}>
          接口地址：<code className="rwx-mono">{submitUrl}</code>。仅允许面板本机直连（禁止携带 X-Forwarded-For 头）。
          面板为自签 HTTPS 时，下方 curl 示例使用 <code>-k</code>、Python 使用 <code>verify=False</code> 跳过证书校验；
          生产环境请务必改用受信 CA 证书并开启证书校验（移除 -k / 设 verify=True）。
        </p>
        <div className="rwx-example-head"><span>curl 示例（readonly 同步等待）</span>
          <button className="btn btn-text" onClick={() => void copy(curlExample, " curl 示例")}>复制</button>
        </div>
        <pre className="rwx-pre">{curlExample}</pre>
        <div className="rwx-example-head"><span>Python requests 示例（异步提交 + 轮询 poll）</span>
          <button className="btn btn-text" onClick={() => void copy(pythonExample, " Python 示例")}>复制</button>
        </div>
        <pre className="rwx-pre">{pythonExample}</pre>
      </section>

      <ConfirmDialog
        open={!!confirmState}
        title={confirmState?.kind === "revokeAll" ? "确认一键熔断？" : confirmState?.kind === "revoke" ? "确认吊销 token？" : "确认终止任务？"}
        danger
        busy={busy}
        confirmLabel={confirmState?.kind === "revokeAll" ? "立即熔断" : confirmState?.kind === "revoke" ? "确认吊销" : "确认终止"}
        message={
          confirmState?.kind === "revokeAll"
            ? "将立即吊销全部外部 token，并终止所有正在排队或运行的外部任务。外部调用方需要重新申领 token 才能继续使用。确定执行？"
            : confirmState?.kind === "revoke"
              ? `将吊销「${confirmState.token.label}」，并立即终止它名下所有运行中任务。`
              : `确定终止任务 ${confirmState?.task.taskId ?? ""}？`
        }
        onConfirm={() => void runConfirmed()}
        onCancel={() => { if (!busy) setConfirmState(null); }}
      />
    </div>
  );
}
