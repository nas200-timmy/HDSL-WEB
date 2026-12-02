// Studio 设置页——集成面板账户和同伴实例

import { useEffect, useState } from "react";
import { useStudio } from "../StudioContext";
import { api as panelApi } from "../../api";
import { providerLabel, type ProviderInfo } from "../studioApi";

interface AccountInfo {
  id: string;
  vendor: string;
  label: string | null;
  endpoint: string | null;
  model: string | null;
  keyTail: string | null;
  kind: string;
}

interface PeerInfo {
  kind: string; // "comfyui" 或 "agent"
  brand: string | null;
  instanceId: string;
  name: string;
  endpoint: string;
  capabilities: string | null;
}

export default function StudioSettingsPage() {
  const { api } = useStudio();
  const [providers, setProviders] = useState<ProviderInfo[]>([]);
  const [accounts, setAccounts] = useState<AccountInfo[]>([]);
  const [peers, setPeers] = useState<PeerInfo[]>([]);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    Promise.all([
      api.get<ProviderInfo[]>("providers").catch(() => [] as ProviderInfo[]),
      // 从面板直接读取账户和同伴（不走 Studio 实例代理）
      panelApi.studioAccounts().then((r) => r.accounts).catch(() => [] as AccountInfo[]),
      panelApi.studioPeers().then((r) => r.peers).catch(() => [] as PeerInfo[]),
    ])
      .then(([ps, accs, prs]) => {
        setProviders(ps);
        setAccounts(accs);
        setPeers(prs);
      })
      .catch(() => {})
      .finally(() => setLoading(false));
  }, [api]);

  if (loading) {
    return (
      <div className="page-content studio-loading">
        <span className="spinner" />
        加载中…
      </div>
    );
  }

  return (
    <div className="page-content" style={{ padding: 16, maxWidth: 1000 }}>
      {/* 面板账户 */}
      <section style={{ marginBottom: 32 }}>
        <h3 style={{ marginBottom: 16, display: "flex", alignItems: "center", gap: 8 }}>
          <span>🔑</span> 面板账户（LLM）
        </h3>
        <p className="studio-muted" style={{ fontSize: 13, marginBottom: 12 }}>
          Studio 复用面板的账户体系，无需独立配置 API key。
        </p>
        {accounts.length === 0 ? (
          <div className="card" style={{ padding: 16, textAlign: "center" }}>
            面板暂无账户，请在面板的「设置 → 账户」中添加
          </div>
        ) : (
          <div style={{ display: "grid", gap: 8 }}>
            {accounts.map((acc) => (
              <div key={acc.id} className="card" style={{
                padding: 12,
                display: "flex",
                justifyContent: "space-between",
                alignItems: "center",
              }}>
                <div>
                  <div style={{ fontWeight: 500 }}>
                    {acc.vendor}{acc.label ? ` · ${acc.label}` : ""}
                  </div>
                  <div className="studio-muted" style={{ fontSize: 12, marginTop: 4 }}>
                    {acc.endpoint || "默认端点"} · {acc.model || "默认模型"}
                  </div>
                </div>
                <div style={{ textAlign: "right" }}>
                  <div className="studio-muted" style={{ fontSize: 12 }}>
                    {acc.keyTail || "未配置"}
                  </div>
                  <div className="studio-muted" style={{ fontSize: 11, marginTop: 2 }}>
                    {acc.kind}
                  </div>
                </div>
              </div>
            ))}
          </div>
        )}
      </section>

      {/* 同伴实例 */}
      <section style={{ marginBottom: 32 }}>
        <h3 style={{ marginBottom: 16, display: "flex", alignItems: "center", gap: 8 }}>
          <span>🤝</span> 同伴实例（代打）
        </h3>
        <p className="studio-muted" style={{ fontSize: 13, marginBottom: 12 }}>
          Studio 可以调用面板上的其他实例来代打（ComfyUI 生成图片/视频，其他 agent 执行复杂任务）。
        </p>
        {peers.length === 0 ? (
          <div className="card" style={{ padding: 16, textAlign: "center" }}>
            暂无运行的同伴实例
          </div>
        ) : (
          <div style={{ display: "grid", gap: 8 }}>
            {peers.map((peer) => (
              <div key={peer.instanceId} className="card" style={{
                padding: 12,
                display: "flex",
                justifyContent: "space-between",
                alignItems: "center",
              }}>
                <div>
                  <div style={{ fontWeight: 500 }}>
                    {peer.kind === "comfyui" ? "🎨" : "🤖"} {peer.name}
                  </div>
                  <div className="studio-muted" style={{ fontSize: 12, marginTop: 4 }}>
                    {peer.kind === "comfyui" ? "ComfyUI" : peer.brand}
                    {peer.capabilities && ` · ${peer.capabilities}`}
                  </div>
                </div>
                <span className="btn btn-text" style={{ pointerEvents: "none" }}>
                  运行中
                </span>
              </div>
            ))}
          </div>
        )}
      </section>

      {/* 媒体供应商 */}
      <section>
        <h3 style={{ marginBottom: 16, display: "flex", alignItems: "center", gap: 8 }}>
          <span>🖼️</span> 媒体供应商（图片/视频生成）
        </h3>
        <p className="studio-muted" style={{ fontSize: 13, marginBottom: 12 }}>
          媒体供应商需要独立配置 API key（用于图片/视频生成）。
        </p>
        {providers.map((p) => (
          <div key={p.id} className="card" style={{
            padding: 12,
            marginBottom: 8,
            display: "flex",
            justifyContent: "space-between",
            alignItems: "center",
          }}>
            <div>
              <div style={{ fontWeight: 500 }}>{providerLabel(p.id)}</div>
              <div className="studio-muted" style={{ fontSize: 12 }}>
                {(p.capabilities ?? []).join(", ") || "无声明能力"}
                {" · "}
                {(p.models ?? []).length} 个模型
              </div>
            </div>
            <span className={`btn ${p.configured ? "btn-raised" : "btn-text"}`} style={{ pointerEvents: "none" }}>
              {p.configured ? "已配置" : "未配置"}
            </span>
          </div>
        ))}
      </section>
    </div>
  );
}
