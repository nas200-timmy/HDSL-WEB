// Studio 设置页——简化版，只保留核心配置（模型管理）

import { useEffect, useState } from "react";
import { useStudio } from "../StudioContext";
import type { LlmProfileInfo, ProviderInfo } from "../studioApi";

export default function StudioSettingsPage() {
  const { api } = useStudio();
  const [services, setServices] = useState<LlmProfileInfo[]>([]);
  const [providers, setProviders] = useState<ProviderInfo[]>([]);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    Promise.all([
      api.get<LlmProfileInfo[]>("llm/services"),
      api.get<ProviderInfo[]>("providers"),
    ])
      .then(([ss, ps]) => {
        setServices(ss);
        setProviders(ps);
      })
      .catch(() => {})
      .finally(() => setLoading(false));
  }, [api]);

  if (loading) return <div style={{ padding: 16 }}>加载中...</div>;

  return (
    <div style={{ padding: 16, maxWidth: 800 }}>
      <h3 style={{ marginBottom: 16 }}>语言模型服务</h3>
      {services.map((s) => (
        <div key={s.id} style={{
          padding: 12,
          marginBottom: 8,
          border: "1px solid var(--monet-outline-variant, #ccc)",
          borderRadius: 4,
          display: "flex",
          justifyContent: "space-between",
          alignItems: "center",
        }}>
          <div>
            <div style={{ fontWeight: 500 }}>{s.label}</div>
            <div style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
              {s.configured ? `已配置：${s.model}` : "未配置"}
            </div>
          </div>
          <span style={{
            padding: "2px 8px",
            borderRadius: 4,
            fontSize: 12,
            background: s.configured ? "var(--monet-primary-container, #c8e6c9)" : "var(--monet-surface-container, #f5f5f5)",
          }}>
            {s.configured ? "已连接" : "未连接"}
          </span>
        </div>
      ))}

      <h3 style={{ marginTop: 24, marginBottom: 16 }}>媒体供应商</h3>
      {providers.map((p) => (
        <div key={p.id} style={{
          padding: 12,
          marginBottom: 8,
          border: "1px solid var(--monet-outline-variant, #ccc)",
          borderRadius: 4,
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
            padding: "2px 8px",
            borderRadius: 4,
            fontSize: 12,
            background: p.configured ? "var(--monet-primary-container, #c8e6c9)" : "var(--monet-surface-container, #f5f5f5)",
          }}>
            {p.configured ? "已配置" : "未配置"}
          </span>
        </div>
      ))}

      <p style={{ marginTop: 24, fontSize: 13, color: "var(--monet-on-surface-variant)" }}>
        详细配置（API Key、模型选择等）请在面板的「设置 → 模型服务」中统一管理。
      </p>
    </div>
  );
}
