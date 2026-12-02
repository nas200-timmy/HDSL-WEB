// Studio 素材页——复用面板样式，专注素材管理

import { useEffect, useState } from "react";
import { useStudio } from "../StudioContext";
import type { Asset } from "../studioApi";
import { ArchiveIcon, DownloadIcon, DeleteIcon, StarIcon } from "../../components/icons";

export default function StudioAssetsPage() {
  const { api } = useStudio();
  const [assets, setAssets] = useState<Asset[]>([]);
  const [loading, setLoading] = useState(true);
  const [selected, setSelected] = useState<string | null>(null);
  const [filter, setFilter] = useState<"all" | "image" | "video">("all");

  useEffect(() => {
    loadAssets();
  }, [api, filter]);

  const loadAssets = async () => {
    setLoading(true);
    try {
      const kind = filter === "all" ? "" : filter;
      const res = await api.get<{ assets: Asset[] }>(`assets?limit=100&kind=${kind}`);
      setAssets(res.assets ?? []);
    } catch {
      setAssets([]);
    } finally {
      setLoading(false);
    }
  };

  const download = async (asset: Asset) => {
    const url = api.assetUrl(`api/assets/${asset.id}/file`);
    const a = document.createElement("a");
    a.href = url;
    a.download = `${asset.prompt?.slice(0, 20) || asset.id}.${asset.mime.split("/")[1] || "png"}`;
    a.click();
  };

  const toggleFavorite = async (asset: Asset) => {
    try {
      await api.post(`assets/${asset.id}/favorite`, { favorite: !asset.favorite });
      loadAssets();
    } catch { /* 忽略 */ }
  };

  const deleteAsset = async (asset: Asset) => {
    if (!confirm("确定删除这个素材？")) return;
    try {
      await api.delete(`assets/${asset.id}`);
      loadAssets();
    } catch { /* 忽略 */ }
  };

  const selectedAsset = assets.find((a) => a.id === selected);

  return (
    <div style={{ display: "flex", height: "100%" }}>
      {/* 左侧素材网格 */}
      <div style={{ flex: 1, display: "flex", flexDirection: "column", minWidth: 0 }}>
        {/* 工具栏 */}
        <div style={{
          padding: "12px 16px",
          borderBottom: "1px solid var(--monet-outline-variant)",
          display: "flex",
          gap: 8,
          alignItems: "center",
        }}>
          <button
            className={`btn btn-text${filter === "all" ? " is-active" : ""}`}
            onClick={() => setFilter("all")}
          >
            全部
          </button>
          <button
            className={`btn btn-text${filter === "image" ? " is-active" : ""}`}
            onClick={() => setFilter("image")}
          >
            <ArchiveIcon size={16} /> 图片
          </button>
          <button
            className={`btn btn-text${filter === "video" ? " is-active" : ""}`}
            onClick={() => setFilter("video")}
          >
            视频
          </button>
          <span style={{ flex: 1 }} />
          <span style={{ fontSize: 13, color: "var(--monet-on-surface-variant)" }}>
            {assets.length} 个素材
          </span>
        </div>

        {/* 素材网格 */}
        <div style={{ flex: 1, overflow: "auto", padding: 16 }}>
          {loading ? (
            <div className="loading-block" />
          ) : assets.length === 0 ? (
            <div style={{ textAlign: "center", padding: 48, color: "var(--monet-on-surface-variant)" }}>
              <ArchiveIcon size={48} style={{ opacity: 0.3 }} />
              <p>暂无素材</p>
              <p style={{ fontSize: 13 }}>生成的图片和视频会出现在这里</p>
            </div>
          ) : (
            <div style={{
              display: "grid",
              gridTemplateColumns: "repeat(auto-fill, minmax(160px, 1fr))",
              gap: 12,
            }}>
              {assets.map((a) => (
                <div
                  key={a.id}
                  className={`asset-card${selected === a.id ? " is-selected" : ""}`}
                  onClick={() => setSelected(a.id)}
                  style={{
                    border: selected === a.id 
                      ? "2px solid var(--monet-primary)" 
                      : "1px solid var(--monet-outline-variant)",
                    borderRadius: 8,
                    overflow: "hidden",
                    cursor: "pointer",
                    transition: "border-color 0.2s",
                  }}
                >
                  <div style={{ position: "relative", aspectRatio: "1", background: "#000" }}>
                    <img
                      src={api.assetUrl(`api/assets/${a.id}/thumb`)}
                      alt={a.prompt ?? ""}
                      style={{ width: "100%", height: "100%", objectFit: "cover" }}
                      loading="lazy"
                    />
                    {a.favorite && (
                      <div style={{
                        position: "absolute",
                        top: 4,
                        right: 4,
                        background: "rgba(0,0,0,0.6)",
                        borderRadius: "50%",
                        padding: 4,
                      }}>
                        <StarIcon size={14} style={{ color: "#ffd700" }} />
                      </div>
                    )}
                  </div>
                  <div style={{ padding: 8, fontSize: 12 }}>
                    <div style={{
                      overflow: "hidden",
                      textOverflow: "ellipsis",
                      whiteSpace: "nowrap",
                      color: "var(--monet-on-surface)",
                    }}>
                      {a.prompt ?? "无提示词"}
                    </div>
                    <div style={{ color: "var(--monet-on-surface-variant)", marginTop: 4, fontSize: 11 }}>
                      {a.model ?? a.provider ?? "未知"}
                    </div>
                  </div>
                </div>
              ))}
            </div>
          )}
        </div>
      </div>

      {/* 右侧详情面板 */}
      {selectedAsset && (
        <div style={{
          width: 320,
          flexShrink: 0,
          borderLeft: "1px solid var(--monet-outline-variant)",
          display: "flex",
          flexDirection: "column",
          overflow: "auto",
        }}>
          <div style={{ padding: 16, borderBottom: "1px solid var(--monet-outline-variant)" }}>
            <h3 style={{ margin: 0, fontSize: 16 }}>素材详情</h3>
          </div>
          <div style={{ padding: 16, flex: 1 }}>
            <img
              src={api.assetUrl(`api/assets/${selectedAsset.id}/file`)}
              alt={selectedAsset.prompt ?? ""}
              style={{ width: "100%", borderRadius: 8, marginBottom: 16 }}
            />
            <div style={{ fontSize: 13 }}>
              <div style={{ marginBottom: 12 }}>
                <div style={{ color: "var(--monet-on-surface-variant)", marginBottom: 4 }}>提示词</div>
                <div style={{ whiteSpace: "pre-wrap" }}>{selectedAsset.prompt || "无"}</div>
              </div>
              <div style={{ marginBottom: 12 }}>
                <div style={{ color: "var(--monet-on-surface-variant)", marginBottom: 4 }}>模型</div>
                <div>{selectedAsset.model || selectedAsset.provider || "未知"}</div>
              </div>
              <div style={{ marginBottom: 12 }}>
                <div style={{ color: "var(--monet-on-surface-variant)", marginBottom: 4 }}>尺寸</div>
                <div>{selectedAsset.width} × {selectedAsset.height}</div>
              </div>
              <div style={{ marginBottom: 12 }}>
                <div style={{ color: "var(--monet-on-surface-variant)", marginBottom: 4 }}>创建时间</div>
                <div>{new Date(selectedAsset.createdAt).toLocaleString()}</div>
              </div>
              {selectedAsset.seed != null && (
                <div style={{ marginBottom: 12 }}>
                  <div style={{ color: "var(--monet-on-surface-variant)", marginBottom: 4 }}>种子</div>
                  <div style={{ fontFamily: "monospace" }}>{selectedAsset.seed}</div>
                </div>
              )}
            </div>
          </div>
          <div style={{
            padding: 16,
            borderTop: "1px solid var(--monet-outline-variant)",
            display: "flex",
            gap: 8,
          }}>
            <button className="btn btn-text" onClick={() => download(selectedAsset)}>
              <DownloadIcon size={16} /> 下载
            </button>
            <button className="btn btn-text" onClick={() => toggleFavorite(selectedAsset)}>
              <StarIcon size={16} /> {selectedAsset.favorite ? "取消收藏" : "收藏"}
            </button>
            <button className="btn btn-text btn-danger" onClick={() => deleteAsset(selectedAsset)}>
              <DeleteIcon size={16} /> 删除
            </button>
          </div>
        </div>
      )}
    </div>
  );
}
