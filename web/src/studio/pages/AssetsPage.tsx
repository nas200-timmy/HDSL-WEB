// Studio 素材页——面板样式的素材库：左网格、右检查器。

import { useEffect, useState } from "react";
import { useStudio } from "../StudioContext";
import { assetList, type Asset } from "../studioApi";
import { ArchiveIcon, DeleteIcon, DownloadIcon, StarIcon } from "../../components/icons";

type KindFilter = "all" | "image" | "video";

export default function StudioAssetsPage() {
  const { api } = useStudio();
  const [assets, setAssets] = useState<Asset[]>([]);
  const [loading, setLoading] = useState(true);
  /// 区分「真的没有素材」和「读失败了」：以前 catch 里直接 setAssets([])，
  /// 任何失败（401、代理 502、超时）都显示成「0 个素材」，用户没有任何线索。
  const [error, setError] = useState<string | null>(null);
  const [selected, setSelected] = useState<string | null>(null);
  const [playing, setPlaying] = useState<Asset | null>(null);
  const [filter, setFilter] = useState<KindFilter>("all");

  const loadAssets = () => {
    setLoading(true);
    setError(null);
    // 只在选了具体类型时带 kind；空字符串会被后端当成「kind = ''」的筛选条件。
    const query = new URLSearchParams({ limit: "200" });
    if (filter !== "all") query.set("kind", filter);
    api
      .get<Asset[] | { assets?: Asset[] }>(`assets?${query.toString()}`)
      .then((res) => setAssets(assetList(res)))
      .catch((e: unknown) => {
        setAssets([]);
        setError((e as Error).message || "读取素材失败");
      })
      .finally(() => setLoading(false));
  };

  useEffect(loadAssets, [api, filter]);

  useEffect(() => {
    if (!playing) return;
    const onKey = (event: KeyboardEvent) => {
      if (event.key === "Escape") setPlaying(null);
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [playing]);

  const selectedAsset = assets.find((a) => a.id === selected) ?? null;

  const download = (asset: Asset) => {
    const a = document.createElement("a");
    a.href = api.assetUrl(`api/assets/${asset.id}/file`);
    a.download = `${(asset.prompt ?? asset.id).slice(0, 24)}.${asset.mime.split("/")[1] || "png"}`;
    a.click();
  };

  const toggleFavorite = async (asset: Asset) => {
    try {
      await api.post(`assets/${asset.id}/favorite`, { favorite: !asset.favorite });
      loadAssets();
    } catch {
      /* 实例未起时由页面本身报错 */
    }
  };

  const remove = async (asset: Asset) => {
    if (!window.confirm("确定删除这个素材？")) return;
    try {
      await api.delete(`assets/${asset.id}`);
      if (selected === asset.id) setSelected(null);
      loadAssets();
    } catch {
      /* 同上 */
    }
  };

  return (
    <div style={{ display: "flex", height: "100%", minHeight: 0 }}>
      <div className="studio-main">
        <div className="studio-filter-row">
          <button className={`btn btn-text${filter === "all" ? " is-active" : ""}`} onClick={() => setFilter("all")}>
            全部
          </button>
          <button className={`btn btn-text${filter === "image" ? " is-active" : ""}`} onClick={() => setFilter("image")}>
            图片
          </button>
          <button className={`btn btn-text${filter === "video" ? " is-active" : ""}`} onClick={() => setFilter("video")}>
            视频
          </button>
          <span className="spacer" />
          <span className="studio-filter-count">{assets.length} 个素材</span>
        </div>

        <div style={{ flex: 1, minHeight: 0, overflow: "auto", padding: 16 }}>
          {loading ? (
            <div className="studio-loading"><span className="spinner" />加载中…</div>
          ) : error ? (
            <div className="chat-session-empty" style={{ paddingTop: 64 }}>
              <span className="chat-session-empty-icon">
                <ArchiveIcon size={40} />
              </span>
              <span>读不到素材</span>
              <span className="chat-session-empty-hint">{error}</span>
              <button className="btn btn-text" style={{ marginTop: 8 }} onClick={loadAssets}>
                重试
              </button>
            </div>
          ) : assets.length === 0 ? (
            <div className="chat-session-empty" style={{ paddingTop: 64 }}>
              <span className="chat-session-empty-icon">
                <ArchiveIcon size={40} />
              </span>
              <span>暂无素材</span>
              <span className="chat-session-empty-hint">在「创作」里生成图片或视频，产物会自动归档到这里。</span>
            </div>
          ) : (
            <div className="studio-asset-grid">
              {assets.map((asset) => (
                <div
                  key={asset.id}
                  className={`studio-asset-card${selected === asset.id ? " is-selected" : ""}`}
                  onClick={() => {
                    // 视频点开直接播（与面板媒体库一致），详情仍可点右侧检查器。
                    if (asset.kind === "video") setPlaying(asset);
                    else setSelected(asset.id);
                  }}
                >
                  <div className="studio-asset-thumb">
                    {asset.kind === "video" ? (
                      <>
                        <video
                          src={api.assetUrl(`api/assets/${asset.id}/file`)}
                          poster={api.assetUrl(`api/assets/${asset.id}/thumb`)}
                          preload="metadata"
                          muted
                          playsInline
                        />
                        <span className="studio-asset-play">▶</span>
                      </>
                    ) : asset.kind === "audio" ? (
                      <div className="studio-asset-play">♪</div>
                    ) : (
                      <img src={api.assetUrl(`api/assets/${asset.id}/thumb`)} alt={asset.prompt ?? ""} loading="lazy" />
                    )}
                    {asset.favorite && (
                      <span className="studio-asset-star">
                        <StarIcon size={12} />
                      </span>
                    )}
                  </div>
                  <div className="studio-asset-meta">
                    <div className="studio-asset-prompt">{asset.prompt ?? "无提示词"}</div>
                    <div className="studio-asset-model">{asset.model ?? asset.provider ?? "未知模型"}</div>
                  </div>
                </div>
              ))}
            </div>
          )}
        </div>
      </div>

      {selectedAsset && (
        <aside className="studio-inspector">
          <div className="studio-filter-row" style={{ justifyContent: "space-between" }}>
            <strong>素材详情</strong>
            <button className="btn btn-text" onClick={() => setSelected(null)}>关闭</button>
          </div>
          <div style={{ padding: 16, flex: 1, overflow: "auto" }}>
            {selectedAsset.kind === "video" ? (
              // 点开就用 controls 播放；poster 是后端 ffmpeg 抽的首帧，没有也能自己出帧。
              <video
                className="studio-inspector-media"
                src={api.assetUrl(`api/assets/${selectedAsset.id}/file`)}
                poster={api.assetUrl(`api/assets/${selectedAsset.id}/thumb`)}
                controls
                autoPlay
                playsInline
              />
            ) : selectedAsset.kind === "audio" ? (
              <audio
                className="studio-inspector-media"
                src={api.assetUrl(`api/assets/${selectedAsset.id}/file`)}
                controls
              />
            ) : (
              <img
                src={api.assetUrl(`api/assets/${selectedAsset.id}/file`)}
                alt={selectedAsset.prompt ?? ""}
                style={{ width: "100%", borderRadius: 4, border: "1px solid var(--monet-outline-variant)" }}
              />
            )}
            <dl style={{ fontSize: 13, marginTop: 16, display: "grid", gridTemplateColumns: "72px 1fr", gap: "8px 12px" }}>
              <dt style={{ color: "var(--monet-on-surface-variant)" }}>提示词</dt>
              <dd style={{ margin: 0, whiteSpace: "pre-wrap" }}>{selectedAsset.prompt || "无"}</dd>
              <dt style={{ color: "var(--monet-on-surface-variant)" }}>模型</dt>
              <dd style={{ margin: 0 }}>{selectedAsset.model || selectedAsset.provider || "未知"}</dd>
              <dt style={{ color: "var(--monet-on-surface-variant)" }}>尺寸</dt>
              <dd style={{ margin: 0 }}>{selectedAsset.width ?? "?"} × {selectedAsset.height ?? "?"}</dd>
              {selectedAsset.seed != null && (
                <>
                  <dt style={{ color: "var(--monet-on-surface-variant)" }}>种子</dt>
                  <dd style={{ margin: 0, fontFamily: "monospace" }}>{selectedAsset.seed}</dd>
                </>
              )}
              <dt style={{ color: "var(--monet-on-surface-variant)" }}>创建</dt>
              <dd style={{ margin: 0 }}>{new Date(selectedAsset.createdAt).toLocaleString()}</dd>
            </dl>
          </div>
          <div className="studio-filter-row" style={{ borderTop: "1px solid var(--monet-outline-variant)", borderBottom: 0 }}>
            <button className="btn btn-text" onClick={() => download(selectedAsset)}>
              <DownloadIcon size={16} /> 下载
            </button>
            <button className="btn btn-text" onClick={() => void toggleFavorite(selectedAsset)}>
              <StarIcon size={16} /> {selectedAsset.favorite ? "取消收藏" : "收藏"}
            </button>
            <span className="spacer" />
            <button className="btn btn-text danger" onClick={() => void remove(selectedAsset)}>
              <DeleteIcon size={16} /> 删除
            </button>
          </div>
        </aside>
      )}

      {playing && (
        <div
          className="media-player-backdrop"
          onMouseDown={(event) => {
            if (event.target === event.currentTarget) setPlaying(null);
          }}
        >
          <div className="media-player">
            <header>
              <div>
                <div className="media-player-title">{playing.prompt || "视频预览"}</div>
                <div className="media-player-meta">
                  {[playing.provider, playing.model].filter(Boolean).join(" · ")}
                </div>
              </div>
              <button type="button" className="icon-btn on-variant" onClick={() => setPlaying(null)} aria-label="关闭">
                ✕
              </button>
            </header>
            <div className="media-player-body">
              <video
                src={api.assetUrl(`api/assets/${playing.id}/file`)}
                poster={api.assetUrl(`api/assets/${playing.id}/thumb`)}
                controls
                autoPlay
                playsInline
              />
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
