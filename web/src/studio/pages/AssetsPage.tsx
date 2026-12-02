// Studio 素材页——简化版，展示素材库网格

import { useEffect, useState } from "react";
import { useStudio } from "../StudioContext";
import type { Asset } from "../studioApi";

export default function StudioAssetsPage() {
  const { api } = useStudio();
  const [assets, setAssets] = useState<Asset[]>([]);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    api.get<{ assets: Asset[] }>("assets?limit=100")
      .then((res) => setAssets(res.assets ?? []))
      .catch(() => {})
      .finally(() => setLoading(false));
  }, [api]);

  if (loading) return <div style={{ padding: 16 }}>加载中...</div>;
  if (assets.length === 0) return <div style={{ padding: 16 }}>暂无素材</div>;

  return (
    <div style={{ padding: 16 }}>
      <div style={{
        display: "grid",
        gridTemplateColumns: "repeat(auto-fill, minmax(180px, 1fr))",
        gap: 8,
      }}>
        {assets.map((a) => (
          <div key={a.id} style={{
            border: "1px solid var(--monet-outline-variant, #ccc)",
            borderRadius: 4,
            overflow: "hidden",
          }}>
            <img
              src={api.assetUrl(`api/assets/${a.id}/thumb`)}
              alt={a.prompt ?? ""}
              style={{ width: "100%", aspectRatio: "1", objectFit: "cover" }}
            />
            <div style={{ padding: 8, fontSize: 12 }}>
              <div style={{ overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" }}>
                {a.prompt ?? "无提示词"}
              </div>
              <div style={{ color: "var(--monet-on-surface-variant)", marginTop: 4 }}>
                {a.model ?? a.provider ?? "未知模型"}
              </div>
            </div>
          </div>
        ))}
      </div>
    </div>
  );
}
