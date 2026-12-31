import { useCallback, useEffect, useState } from "react";
import { ConfirmDialog } from "../components/Dialog";
import { toast } from "../store";
import { requestDeveloperPassword, isElevationRequired } from "../elevation";
import { basePath } from "../base";

type TokenRow = {
  id: string;
  label: string;
  tokenPrefix: string;
  tier: string;
  revoked: boolean;
  runningCount?: number;
  lastUsedAt?: string;
};

type TaskRow = {
  taskId: string;
  status: string;
  stopReason?: string;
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

function tierLabel(tier: string): string {
  if (tier === "diagnose") return "环境检查";
  if (tier === "propose") return "提案审批";
  if (tier === "readonly") return "只读(旧)";
  return "受限执行";
}

export default function RescueExternalCard() {
  const [tokens, setTokens] = useState<TokenRow[]>([]);
  const [tasks, setTasks] = useState<TaskRow[]>([]);
  const [error, setError] = useState<string | null>(null);
  const [tier, setTier] = useState("diagnose");
  const [bindLabel, setBindLabel] = useState("");
  const [minting, setMinting] = useState(false);
  const [minted, setMinted] = useState<string | null>(null);
  const [revokeAllOpen, setRevokeAllOpen] = useState(false);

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
      setError(e instanceof Error ? e.message : "读取外部票状态失败");
    }
  }, []);

  useEffect(() => { void refresh(); }, [refresh]);

  const pendingProposals = tasks.filter((t) => t.status === "propose_pending");
  const activeTokens = tokens.filter((t) => !t.revoked);

  /// 与面板原有「把票交给 agent」一致：拼一段完整的话（地址、token、怎么调、能干什么、红线），
  /// 一键复制给 agent，人不需要手动处理 token 字符串。
  const buildPrompt = (token: string, selectedTier: string, label: string): string => {
    const proto = window.location.protocol === "https:" ? "https:" : "http:";
    const port = window.location.port || (proto === "https:" ? "443" : "3080");
    const base = `${proto}//127.0.0.1:${port}${basePath()}`;
    const curlPrefix = proto === "https:" ? "curl -sk" : "curl -s";
    const lines = [
      `你现在获得了一张 HDSL-web 面板「应急 Agent（Rescue）」的外部调用票${label ? `（${label}）` : ""}。`,
      "",
      `调用入口：${base}/api/rescue-ext/submit`,
      `请求头：Authorization: Bearer ${token} 以及 Content-Type: application/json`,
      `档位：${tierLabel(selectedTier)}（由服务端强制，你传更高的 tier 会被拒绝）`,
      "",
      "用法：POST JSON 到上面的入口：",
      `{"prompt":"要让应急 Agent 做的事","requestId":"每次唯一字符串","tier":"${selectedTier}","wait":true,"waitSeconds":90}`,
      `示例命令：${curlPrefix} -X POST "${base}/api/rescue-ext/submit" -H "Authorization: Bearer ${token}" -H "Content-Type: application/json" -d '{"prompt":"只读检查面板状态","requestId":"task-001","tier":"${selectedTier}","wait":true}'`,
      "",
      "返回 JSON：取 answer（最终回复正文）与 outcome（改动文件、被护栏拦截记录）；若 status=running，用 GET 到同一地址目录下的 /api/rescue-ext/tasks/<taskId> 轮询进度。",
      "规则：",
      "1. 本票仅本机回环（127.0.0.1）可用，禁止带 X-Forwarded-For 头。自签 HTTPS 请忽略证书校验。",
      "2. 只能使用本票档位允许的工具；派生子代理、SSH 出站、提权、改权限模式都会被面板直接拒绝。",
      "3. 若你提交的是 propose（提案审批）档，返回 status=propose_pending 后不会立即执行，需等面板操作员在网页批准。",
      "4. 重复重试必须带同一个 requestId，不要换 requestId 重跑同一个写操作。",
    ];
    return lines.join("\n");
  };

  const mintForAgent = async () => {
    setMinting(true);
    setError(null);
    const labelText = bindLabel.trim() || `外部 ${tierLabel(tier)}`;
    try {
      const answer = await extFetch<{ token: string }>("/api/rescue-ext/admin/tokens", jsonPost({
        label: labelText,
        tier,
      }));
      const text = buildPrompt(answer.token, tier, labelText);
      const copied = await copyText(text);
      setMinted(text);
      toast(copied ? "success" : "info",
        copied ? "提示词已复制，直接粘进品牌 Agent 的输入框即可" : "已生成，请手动复制下面的文字");
      await refresh();
    } catch (e) {
      setError(e instanceof Error ? e.message : "签发票失败");
    } finally {
      setMinting(false);
    }
  };

  const revoke = async (t: TokenRow) => {
    try {
      await extFetch(`/api/rescue-ext/admin/tokens/${encodeURIComponent(t.id)}/revoke`, jsonPost());
      await refresh();
      toast("success", `已掐掉「${t.label}」的票`);
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "吊销失败");
    }
  };

  const reviewProposal = async (taskId: string, approve: boolean) => {
    try {
      await extFetch(`/api/rescue-ext/admin/proposals/${encodeURIComponent(taskId)}/${approve ? "approve" : "reject"}`,
        jsonPost(approve ? {} : { reason: "操作员拒绝" }));
      toast("success", approve ? "已批准提案，开始执行" : "已拒绝提案");
      await refresh();
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "操作失败");
    }
  };

  const doRevokeAll = async () => {
    try {
      await extFetch("/api/rescue-ext/admin/revoke-all", jsonPost());
      toast("success", "已全部吊销外部票并终止运行任务");
      setRevokeAllOpen(false);
      setMinted(null);
      await refresh();
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "操作失败");
    }
  };

  return (
    <div className="card">
      <div className="comp-row">
        <span className="comp-label">应急 Agent 外部票</span>
        <span className="comp-value">
          <span className={`tag ${activeTokens.length > 0 ? "running" : "plain"}`}>当前授权 {activeTokens.length} 张</span>
          <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>仅限本机回环 127.0.0.1</span>
        </span>
      </div>
      <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", padding: "4px 8px 0", lineHeight: 1.6 }}>
        给本机品牌 Agent / 子代理用的独立外部票：默认「环境检查」档只能调用面板「应急 Agent」的<b>只读诊断工具</b>（诊断实例、看面板日志、JVM 与网络探测），
        与面板其它 agent 票完全隔离。一键生成后把自动拼好的提示词粘给品牌 Agent 就行，不需要自己处理 token。
      </p>

      {error && <div className="form-error" style={{ margin: "4px 8px 0" }}>{error}</div>}

      <div className="comp-row" style={{ alignItems: "flex-start" }}>
        <span className="comp-label" style={{ paddingTop: 2 }}>把外部票交给 agent</span>
        <span className="comp-value" style={{ display: "grid", gap: 6, maxWidth: 760 }}>
          <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", lineHeight: 1.6 }}>
            按下面选的档位签一张票，同时自动生成一段包含本机回环地址、token、调用方法与安全红线的提示词并复制到剪贴板。
          </span>
          <div style={{ display: "flex", alignItems: "center", gap: 8, flexWrap: "wrap" }}>
            <select className="input" style={{ maxWidth: 210 }} value={tier} disabled={minting} onChange={(e) => setTier(e.target.value)}>
              <option value="diagnose">环境检查（只读诊断工具，推荐）</option>
              <option value="propose">提案审批（人工批准后执行）</option>
            </select>
            <input
              className="input"
              style={{ maxWidth: 200 }}
              placeholder="备注（可选，如 kimi-code）"
              value={bindLabel}
              onChange={(e) => setBindLabel(e.target.value)}
            />
            <button className="btn btn-raised ripple-host" disabled={minting} onClick={() => void mintForAgent()}>
              {minting ? "生成中…" : "生成外部票并复制给 agent"}
            </button>
            {minted && (
              <button className="btn btn-outline ripple-host" onClick={async () => {
                const ok = await copyText(minted);
                toast(ok ? "success" : "error", ok ? "已再次复制提示词" : "复制失败，请手动选中下面文字复制");
              }}>再次复制</button>
            )}
          </div>
          {minted && (
            <>
              <textarea
                readOnly
                value={minted}
                rows={11}
                onFocus={(e) => e.currentTarget.select()}
                style={{
                  width: "100%",
                  fontSize: 12,
                  lineHeight: 1.55,
                  fontFamily: "ui-monospace, SFMono-Regular, Menlo, monospace",
                  resize: "vertical",
                }}
              />
              <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                票只在服务端记哈希，原始 token 仅包含在这段话里。复制失败的话，点一下上面的框全选再复制。
              </span>
            </>
          )}
        </span>
      </div>

      {pendingProposals.length > 0 && (
        <div className="comp-row" style={{ alignItems: "flex-start" }}>
          <span className="comp-label" style={{ paddingTop: 2 }}>待审批提案</span>
          <span className="comp-value" style={{ display: "grid", gap: 6 }}>
            {pendingProposals.map((p) => (
              <div key={p.taskId} style={{ display: "flex", alignItems: "center", gap: 8, fontSize: 12.5, flexWrap: "wrap" }}>
                <span style={{ flex: 1, minWidth: 160, overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" }}>{p.summary || p.taskId}</span>
                <button className="btn btn-outline ripple-host" onClick={() => void reviewProposal(p.taskId, false)}>拒绝</button>
                <button className="btn btn-raised ripple-host" onClick={() => void reviewProposal(p.taskId, true)}>批准执行</button>
              </div>
            ))}
          </span>
        </div>
      )}

      <div className="comp-row" style={{ borderBottom: "none" }}>
        <span className="comp-label">当前外部票</span>
        <span className="comp-value" style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 8, fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
          <span>{activeTokens.length === 0 ? "还没有品牌 Agent 拿着外部票。" : `${activeTokens.length} 张外部票正在有效`}</span>
          {activeTokens.length > 0 && (
            <button className="btn btn-text danger ripple-host" onClick={() => setRevokeAllOpen(true)}>全部掐掉</button>
          )}
        </span>
      </div>
      {activeTokens.length > 0 && (
        <div style={{ display: "grid", gap: 4, padding: "0 8px 8px" }}>
          {activeTokens.map((t) => (
            <div key={t.id} style={{ display: "grid", gridTemplateColumns: "minmax(100px, 1fr) 90px auto auto", alignItems: "center", gap: 10, fontSize: 13 }}>
              <span style={{ overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" }}>{t.label}</span>
              <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>{tierLabel(t.tier)}</span>
              <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>{t.runningCount ? `运行 ${t.runningCount}` : t.tokenPrefix}</span>
              <button className="btn btn-text danger ripple-host" onClick={() => void revoke(t)}>掐掉</button>
            </div>
          ))}
        </div>
      )}

      <ConfirmDialog
        open={revokeAllOpen}
        title="掐掉全部外部票"
        confirmLabel="全部掐掉"
        danger
        onCancel={() => setRevokeAllOpen(false)}
        onConfirm={() => void doRevokeAll()}
        message={`将吊销全部 ${activeTokens.length} 张外部票并立即终止正在运行的外部任务。确定执行？`}
      />
    </div>
  );
}
