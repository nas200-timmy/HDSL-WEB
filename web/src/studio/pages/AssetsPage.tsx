// Studio 素材页——左侧二级列表放分类筛选，主区是素材网格。
// 点缩略图（单击/双击）打开全屏查看器：图片缩放/平移，视频原生播放。

import { useEffect, useMemo, useState } from "react";
import { StudioSecondary, useStudio } from "../StudioContext";
import { assetList, type Asset } from "../studioApi";
import { ArchiveIcon, MusicNoteIcon, StarIcon } from "../../components/icons";
import { MediaViewer, type MediaViewerItem } from "../MediaViewer";

type KindFilter = "all" | "image" | "video";

const FILTERS: { key: KindFilter; label: string }[] = [
  { key: "all", label: "全部素材" },
  { key: "image", label: "图片" },
  { key: "video", label: "视频" },
];

function assetKind(asset: Asset): MediaViewerItem["kind"] {
  if (asset.kind === "video") return "video";
  if (asset.kind === "audio") return "audio";
  return "image";
}

export default function StudioAssetsPage() {
  const { api } = useStudio();
  const [assets, setAssets] = useState<Asset[]>([]);
  const [loading, setLoading] = useState(true);
  /// 区分「真的没有素材」和「读失败了」：以前 catch 里直接 setAssets([])，
  /// 任何失败（401、代理 502、超时）都显示成「0 个素材」，用户没有任何线索。
  const [error, setError] = useState<string | null>(null);
  const [viewerIndex, setViewerIndex] = useState<number | null>(null);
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

  const download = (asset: Asset) => {
    const a = document.createElement("a");
    a.href = api.assetUrl(`api/assets/${asset.id}/file`);
    a.download = `${(asset.prompt ?? asset.id).slice(0, 24)}.${asset.mime.split("/")[1] || "png"}`;
    a.click();
  };

  const toggleFavorite = async (asset: Asset) => {
    try {
      await api.post(`assets/${asset.id}/favorite`, { favorite: !asset.favorite });
      setAssets((current) => current.map((item) => (
        item.id === asset.id ? { ...item, favorite: !item.favorite } : item
      )));
    } catch {
      /* 实例未起时由页面本身报错 */
    }
  };

  const remove = async (asset: Asset) => {
    if (!window.confirm("确定删除这个素材？")) return;
    try {
      await api.delete(`assets/${asset.id}`);
      setViewerIndex(null);
      loadAssets();
    } catch {
      /* 同上 */
    }
  };

  const viewerItems = useMemo<MediaViewerItem[]>(
    () => assets.map((asset) => ({
      id: asset.id,
      kind: assetKind(asset),
      src: api.assetUrl(`api/assets/${asset.id}/file`),
      poster: asset.kind === "video"
        ? api.assetUrl(`api/assets/${asset.id}/thumb`)
        : undefined,
      title: asset.prompt ?? "未命名素材",
      subtitle: [asset.provider, asset.model].filter(Boolean).join(" · "),
      favorite: asset.favorite,
      prompt: asset.prompt ?? "",
      fields: [
        {
          label: "模型",
          value: [asset.provider, asset.model].filter(Boolean).join(" / ") || "—",
        },
        {
          label: "尺寸",
          value: asset.width != null && asset.height != null
            ? `${asset.width} × ${asset.height}`
            : "—",
        },
        { label: "Seed", value: asset.seed != null ? String(asset.seed) : "—", mono: true },
        { label: "任务号", value: asset.jobId ?? "—", mono: true },
        {
          label: "生成时间",
          value: new Date(asset.createdAt).toLocaleString(),
        },
      ],
    })),
    [assets, api]
  );

  return (
    <>
      <StudioSecondary>
        <div className="studio-secondary-panel">
          <div className="studio-secondary-section">
            <div className="studio-secondary-label">素材类型</div>
            {FILTERS.map((entry) => (
              <button
                key={entry.key}
                type="button"
                className={`studio-side-item${filter === entry.key ? " is-active" : ""}`}
                aria-pressed={filter === entry.key}
                onClick={() => setFilter(entry.key)}
              >
                <span>{entry.label}</span>
              </button>
            ))}
          </div>
          <div className="studio-secondary-hint">
            {loading ? "读取中…" : `${assets.length} 个素材`}
          </div>
        </div>
      </StudioSecondary>

      <div className="studio-assets">
        <div className="studio-assets-scroll">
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
              <span className="chat-session-empty-hint">
                在「创作」里生成图片或视频，产物会自动归档到这里。
              </span>
            </div>
          ) : (
            <div className="studio-asset-grid">
              {assets.map((asset, index) => (
                <button
                  key={asset.id}
                  type="button"
                  className="studio-asset-card"
                  onClick={() => setViewerIndex(index)}
                  title={asset.prompt ?? "打开素材"}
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
                      <div className="studio-asset-play"><MusicNoteIcon size={22} /></div>
                    ) : (
                      <img
                        src={api.assetUrl(`api/assets/${asset.id}/thumb`)}
                        alt={asset.prompt ?? ""}
                        loading="lazy"
                      />
                    )}
                    {asset.favorite && (
                      <span className="studio-asset-star">
                        <StarIcon size={12} />
                      </span>
                    )}
                    {asset.width != null && asset.height != null && asset.height > asset.width * 1.6 && (
                      <span className="studio-asset-long" title="长截图已在网格中裁剪，点击查看完整图片">长图</span>
                    )}
                  </div>
                  <div className="studio-asset-meta">
                    <div className="studio-asset-prompt">{asset.prompt ?? "无提示词"}</div>
                    <div className="studio-asset-model">{asset.model ?? asset.provider ?? "未知模型"}</div>
                  </div>
                </button>
              ))}
            </div>
          )}
        </div>
      </div>

      {viewerIndex != null && viewerItems[viewerIndex] && (
        <MediaViewer
          items={viewerItems}
          index={viewerIndex}
          onIndexChange={setViewerIndex}
          onClose={() => setViewerIndex(null)}
          onDownload={(item) => {
            const asset = assets.find((entry) => entry.id === item.id);
            if (asset) download(asset);
          }}
          onToggleFavorite={(item) => {
            const asset = assets.find((entry) => entry.id === item.id);
            if (asset) void toggleFavorite(asset);
          }}
          onDelete={(item) => {
            const asset = assets.find((entry) => entry.id === item.id);
            if (asset) void remove(asset);
          }}
        />
      )}
    </>
  );
}
