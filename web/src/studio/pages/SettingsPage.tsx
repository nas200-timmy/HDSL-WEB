// Studio 设置页——集成面板账户和同伴实例

import { useEffect, useState } from "react";
import { useStudio } from "../StudioContext";
import { api as panelApi } from "../../api";
import type { LlmProfileInfo, ProviderInfo } from "../studioApi";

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
  const [services, setServices] = useState<LlmProfileInfo[]>([]);
  const [providers, setProviders] = useState<ProviderInfo[]>([]);
  const [accounts, setAccounts] = useState<AccountInfo[]>([]);
  const [peers, setPeers] = useState<PeerInfo[]>([]);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    Promise.all([
      api.get<LlmProfileInfo[]>("llm/services"),
      api.get<ProviderInfo[]>("providers"),
      // 从面板直接读取账户和同伴（不走 Studio 实例代理）
      panelApi.get<{ accounts: AccountInfo[] }>("/api/studio/accounts").then(r => r.accounts).catch(() => []),
      panelApi.get<{ peers: PeerInfo[] }>("/api/studio/peers").then(r => r.peers).catch(() => []),
    ])
      .then(([ss, ps, accs, prs]) => {
        setServices(ss);
        setProviders(ps);
        setAccounts(accs);
        setPeers(prs);
      })
      .catch(() => {})
      .finally(() => setLoading(false));
  }, [api]);

  if (loading) return <div style={{ padding: 16 }}>加载中...</div>;

  return (
    <div style={{ padding: 16, maxWidth: 1000 }}>
      {/* 面板账户 */}
      <section style={{ marginBottom: 32 }}>
        <h3 style={{ marginBottom: 16, display: "flex", alignItems: "center", gap: 8 }}>
          <span>🔑</span> 面板账户（LLM）
        </h3>
        <p style={{ fontSize: 13, color: "var(--monet-on-surface-variant)", marginBottom: 12 }}>
          Studio 复用面板的账户体系，无需独立配置 API key。
        </p>
        {accounts.length === 0 ? (
          <div style={{ padding: 16, background: "var(--monet-surface-container)", borderRadius: 8, textAlign: "center" }}>
            面板暂无账户，请在面板的「设置 → 账户」中添加
          </div>
        ) : (
          <div style={{ display: "grid", gap: 8 }}>
            {accounts.map((acc) => (
              <div key={acc.id} style={{
                padding: 12,
                border: "1px solid var(--monet-outline-variant)",
                borderRadius: 8,
                display: "flex",
                justifyContent: "space-between",
                alignItems: "center",
              }}>
                <div>
                  <div style={{ fontWeight: 500 }}>
                    {acc.vendor}{acc.label ? ` · ${acc.label}` : ""}
                  </div>
                  <div style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", marginTop: 4 }}>
                    {acc.endpoint || "默认端点"} · {acc.model || "默认模型"}
                  </div>
                </div>
                <div style={{ textAlign: "right" }}>
                  <div style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                    {acc.keyTail || "未配置"}
                  </div>
                  <div style={{ fontSize: 11, color: "var(--monet-on-surface-variant)", marginTop: 2 }}>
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
        <p style={{ fontSize: 13, color: "var(--monet-on-surface-variant)", marginBottom: 12 }}>
          Studio 可以调用面板上的其他实例来代打（ComfyUI 生成图片/视频，其他 agent 执行复杂任务）。
        </p>
        {peers.length === 0 ? (
          <div style={{ padding: 16, background: "var(--monet-surface-container)", borderRadius: 8, textAlign: "center" }}>
            暂无运行的同伴实例
          </div>
        ) : (
          <div style={{ display: "grid", gap: 8 }}>
            {peers.map((peer) => (
              <div key={peer.instanceId} style={{
                padding: 12,
                border: "1px solid var(--monet-outline-variant)",
                borderRadius: 8,
                display: "flex",
                justifyContent: "space-between",
                alignItems: "center",
              }}>
                <div>
                  <div style={{ fontWeight: 500 }}>
                    {peer.kind === "comfyui" ? "🎨" : "🤖"} {peer.name}
                  </div>
                  <div style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", marginTop: 4 }}>
                    {peer.kind === "comfyui" ? "ComfyUI" : peer.brand}
                    {peer.capabilities && ` · ${peer.capabilities}`}
                  </div>
                </div>
                <div style={{
                  padding: "4px 8px",
                  background: "var(--monet-primary-container)",
                  borderRadius: 4,
                  fontSize: 12,
                }}>
                  运行中
                </div>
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
        <p style={{ fontSize: 13, color: "var(--monet-on-surface-variant)", marginBottom: 12 }}>
          媒体供应商需要独立配置 API key（用于图片/视频生成）。
        </p>
        {providers.map((p) => (
          <div key={p.id} style={{
            padding: 12,
            marginBottom: 8,
            border: "1px solid var(--monet-outline-variant)",
            borderRadius: 8,
            display: "flex",
            justifyContent: "space-between",
            alignItems: "center",
          }}>
            <div>
              <div style={{ fontWeight: 500 }}>{p.label}</div>
              <div style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                {p.capabilities.join(", ")}
              </div>
            </div>
            <span style={{
              padding: "4px 8px",
              borderRadius: 4,
              fontSize: 12,
              background: p.configured ? "var(--monet-primary-container)" : "var(--monet-surface-container)",
            }}>
              {p.configured ? "已配置" : "未配置"}
            </span>
          </div>
        ))}
      </section>
    </div>
  );
}
