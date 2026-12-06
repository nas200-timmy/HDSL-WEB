import { useEffect, useMemo, useRef, useState } from "react";
import { api, type TranscodeMediaEntry, type TranscodeMediaListing, type TranscodeMediaMetadata } from "../../api";
import { withBase } from "../../base";
import { useMusic } from "../../music";
import { errMsg } from "../../utils";
import {
  ArrowBackIcon,
  FolderIcon,
  FolderOpenIcon,
  RefreshIcon,
} from "../../components/icons";
import { fmtBytes, fmtDuration } from "./common";

type Filter = "all" | "video" | "audio";

function thumbUrl(path: string, width = 480): string {
  return withBase(`/api/transcode/media/thumb?path=${encodeURIComponent(path)}&w=${width}`);
}

/// The media library: a folder browser with video cards and folder-based music.
export function MediaLibraryPage() {
  const music = useMusic();
  const [path, setPath] = useState("");
  const [listing, setListing] = useState<TranscodeMediaListing | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [filter, setFilter] = useState<Filter>("all");
  const [search, setSearch] = useState("");
  const [playing, setPlaying] = useState<TranscodeMediaEntry | null>(null);

  const load = async (next: string) => {
    setLoading(true);
    setError(null);
    try {
      const answer = await api.transcode.mediaList(next, 0, 500);
      setListing(answer);
      setPath(answer.path);
    } catch (e) {
      setError(errMsg(e));
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    void load("");
  }, []);

  const parent = () => {
    const parts = path.split("/").filter(Boolean);
    parts.pop();
    void load(parts.join("/"));
  };

  const entries = useMemo(() => {
    const term = search.trim().toLowerCase();
    return (listing?.entries ?? []).filter((entry) => {
      if (entry.directory) return term === "" || entry.name.toLowerCase().includes(term);
      if (filter === "video" && entry.kind !== "video") return false;
      if (filter === "audio" && entry.kind !== "audio") return false;
      return term === "" || entry.name.toLowerCase().includes(term);
    });
  }, [filter, listing, search]);

  const playAll = () => {
    // 递归：当前文件夹连同子文件夹里的所有音乐。
    void music.playFolder(path);
  };

  const playFolderOnly = () => {
    // 不递归：这个文件夹下有几首放几首——拿文件夹当歌单用，不串到别的目录。
    void music.playFolder(path, undefined, { recursive: false });
  };

  const breadcrumb = path.split("/").filter(Boolean);

  return (
    <div className="media-library">
      <div className="media-toolbar">
        <button type="button" className="btn btn-text" disabled={!path || loading} onClick={parent}>
          <ArrowBackIcon size={16} />
          上级
        </button>
        <div className="media-crumbs">
          <button type="button" className="media-crumb" onClick={() => void load("")}>媒体根</button>
          {breadcrumb.map((part, index) => (
            <button
              key={index}
              type="button"
              className="media-crumb"
              onClick={() => void load(breadcrumb.slice(0, index + 1).join("/"))}
            >
              / {part}
            </button>
          ))}
        </div>
        <span className="media-spacer" />
        <input
          className="input media-search"
          placeholder="搜索当前文件夹…"
          value={search}
          onChange={(event) => setSearch(event.target.value)}
        />
        <div className="media-segmented">
          {(["all", "video", "audio"] as Filter[]).map((value) => (
            <button
              key={value}
              type="button"
              className={filter === value ? "active" : ""}
              onClick={() => setFilter(value)}
            >
              {value === "all" ? "全部" : value === "video" ? "视频" : "音乐"}
            </button>
          ))}
        </div>
        <button type="button" className="btn btn-text" onClick={playFolderOnly} disabled={loading}
                title="只播放当前文件夹里的音乐，不包含子文件夹">
          播放本文件夹
        </button>
        <button type="button" className="btn btn-text" onClick={playAll} disabled={loading}
                title="播放当前文件夹及所有子文件夹里的音乐">
          播放全部（含子文件夹）
        </button>
        <button type="button" className="icon-btn on-variant" title="刷新" onClick={() => void load(path)}>
          <RefreshIcon size={18} />
        </button>
      </div>

      {error && <div className="media-error">{error}</div>}
      {loading && !listing && <div className="media-loading">正在读取…</div>}

      {!loading && entries.length === 0 && (
        <div className="empty-state">
          <span>{search ? "没有匹配的文件" : "这个目录没有媒体文件"}</span>
        </div>
      )}

      <div className="media-grid">
        {entries.map((entry) => entry.directory ? (
          <button key={entry.path} type="button" className="media-card folder" onClick={() => void load(entry.path)}>
            <div className="media-card-art"><FolderOpenIcon size={42} /></div>
            <div className="media-card-name">{entry.name}</div>
            <div className="media-card-meta">目录</div>
          </button>
        ) : entry.kind === "video" ? (
          <button key={entry.path} type="button" className="media-card" onClick={() => setPlaying(entry)}>
            <div className="media-card-art">
              <img src={thumbUrl(entry.path)} alt="" loading="lazy"
                   onError={(event) => { event.currentTarget.style.display = "none"; }} />
              <span className="media-card-play">▶</span>
            </div>
            <div className="media-card-name" title={entry.name}>{entry.name}</div>
            <div className="media-card-meta">视频 · {fmtBytes(entry.size)}</div>
          </button>
        ) : entry.kind === "audio" ? (
          <button
            key={entry.path}
            type="button"
            className={`media-card ${music.current?.path === entry.path ? "playing" : ""}`}
            onClick={() => void music.playFolder(path, entry.path, { recursive: false })}
          >
            <div className="media-card-art audio">
              <span className="media-card-play">{music.current?.path === entry.path && music.status === "playing" ? "⏸" : "♪"}</span>
            </div>
            <div className="media-card-name" title={entry.name}>{entry.name}</div>
            <div className="media-card-meta">音乐 · {fmtBytes(entry.size)}</div>
          </button>
        ) : (
          <div key={entry.path} className="media-card other">
            <div className="media-card-art"><FolderIcon size={30} /></div>
            <div className="media-card-name" title={entry.name}>{entry.name}</div>
            <div className="media-card-meta">{entry.kind} · {fmtBytes(entry.size)}</div>
          </div>
        ))}
      </div>

      {playing && <VideoPlayer entry={playing} onClose={() => setPlaying(null)} />}
    </div>
  );
}

function VideoPlayer({ entry, onClose }: { entry: TranscodeMediaEntry; onClose: () => void }) {
  const [url, setUrl] = useState<string | null>(null);
  const [progress, setProgress] = useState(0);
  const [error, setError] = useState<string | null>(null);
  const [meta, setMeta] = useState<TranscodeMediaMetadata | null>(null);
  const token = useRef(0);
  const job = useRef<string | null>(null);

  useEffect(() => {
    const current = ++token.current;
    setUrl(null);
    setError(null);
    setProgress(0);
    (async () => {
      try {
        const info = await api.transcode.mediaMetadata(entry.path);
        if (current !== token.current) return;
        setMeta(info);
        let playback = await api.transcode.mediaPlay(entry.path);
        while (playback.mode === "preparing" && playback.id) {
          job.current = playback.id;
          if (current !== token.current) return;
          setProgress(playback.progress ?? 0);
          await new Promise((resolve) => setTimeout(resolve, 800));
          playback = await api.transcode.mediaPlayStatus(playback.id);
        }
        if (current !== token.current) return;
        if (!playback.url) throw new Error(playback.error || "这个文件无法播放");
        job.current = null;
        setProgress(1);
        setUrl(withBase(playback.url));
      } catch (e) {
        if (current === token.current) setError(errMsg(e));
      }
    })();
    return () => {
      token.current++;
      if (job.current) {
        void api.transcode.mediaPlayCancel(job.current).catch(() => {});
      }
    };
  }, [entry.path]);

  useEffect(() => {
    const onKey = (event: KeyboardEvent) => {
      if (event.key === "Escape") onClose();
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [onClose]);

  return (
    <div className="media-player-backdrop" onMouseDown={(event) => {
      if (event.target === event.currentTarget) onClose();
    }}>
      <div className="media-player">
        <header>
          <div>
            <div className="media-player-title">{meta?.title || entry.name}</div>
            <div className="media-player-meta">
              {[meta?.videoCodec, meta?.audioCodec, meta?.width && meta?.height ? `${meta.width}×${meta.height}` : ""]
                .filter(Boolean).join(" · ")}
            </div>
          </div>
          <button type="button" className="icon-btn on-variant" onClick={onClose} aria-label="关闭">✕</button>
        </header>
        <div className="media-player-body">
          {error ? (
            <div className="media-player-error">
              <strong>无法直接播放</strong>
              <span>{error}</span>
              <span>可以到「准备文件」里提交这个文件，生成一份可播放的副本。</span>
            </div>
          ) : url ? (
            <video
              src={url}
              poster={thumbUrl(entry.path, 960)}
              controls
              autoPlay
              playsInline
              onError={() => setError("浏览器无法解码这个文件；请生成可播放副本。")}
            />
          ) : (
            <div className="media-player-loading">
              <div className="spinner" />
              <span>{progress > 0 && progress < 1 ? `正在准备播放 ${Math.round(progress * 100)}%` : "正在读取媒体…"}</span>
            </div>
          )}
        </div>
        {meta?.durationSeconds ? (
          <footer className="media-player-footer">
            {fmtDuration(meta.durationSeconds * 1000)}
            {meta.audioChannels ? ` · ${meta.audioChannels} 声道` : ""}
          </footer>
        ) : null}
      </div>
    </div>
  );
}
