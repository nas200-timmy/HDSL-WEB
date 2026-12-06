import { useLocation } from "react-router-dom";
import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
  type ReactNode,
} from "react";
import { api, type TranscodeMediaMetadata } from "./api";
import { withBase } from "./base";
import { errMsg } from "./utils";

/// One audio file in a folder queue.
export interface MusicTrack {
  path: string;
  name: string;
  title: string;
  artist: string;
  album: string;
  duration: number;
  coverUrl: string;
}

type MusicStatus = "idle" | "loading" | "playing" | "paused" | "error";
type RepeatMode = "off" | "all" | "one";

interface MusicState {
  queue: MusicTrack[];
  index: number;
  status: MusicStatus;
  progress: number;
  duration: number;
  volume: number;
  repeat: RepeatMode;
  shuffle: boolean;
  prepareProgress: number;
  error: string;
}

interface MusicApi extends MusicState {
  current: MusicTrack | null;
  /// Fills the queue from a folder's audio files.
  ///
  /// `recursive` decides what "the folder" means: `false` — exactly the files
  /// directly inside it (a folder used as a playlist); `true` — everything
  /// under it, subfolders included (the "play all music" action). Default is
  /// recursive for the older callers.
  playFolder: (folder: string, startPath?: string, options?: { recursive?: boolean }) => Promise<void>;
  toggle: () => void;
  next: () => void;
  previous: () => void;
  seek: (seconds: number) => void;
  setVolume: (value: number) => void;
  toggleRepeat: () => void;
  toggleShuffle: () => void;
  stop: () => void;
}

const EMPTY: MusicState = {
  queue: [],
  index: 0,
  status: "idle",
  progress: 0,
  duration: 0,
  volume: 0.8,
  repeat: "off",
  shuffle: false,
  prepareProgress: 0,
  error: "",
};

const MUSIC_STATE_KEY = "hdsl.music.state";
const MAX_PERSIST_TRACKS = 2000;

interface PersistedMusic {
  queue: MusicTrack[];
  index: number;
  progress: number;
  duration: number;
  volume: number;
  repeat: RepeatMode;
  shuffle: boolean;
}

function restoredTrack(value: unknown): MusicTrack | null {
  if (!value || typeof value !== "object") return null;
  const item = value as Record<string, unknown>;
  if (typeof item.path !== "string" || typeof item.name !== "string") return null;
  const number = (key: string) => typeof item[key] === "number" && Number.isFinite(item[key]) ? item[key] as number : 0;
  const text = (key: string) => typeof item[key] === "string" ? item[key] as string : "";
  return {
    path: item.path,
    name: item.name,
    title: text("title"),
    artist: text("artist"),
    album: text("album"),
    duration: number("duration"),
    coverUrl: text("coverUrl"),
  };
}

/// Reads the last queue/position so a refresh keeps the player control visible.
/// Playback itself is not resumed (browsers require a gesture); the bar comes
/// back paused at the saved position and the first play re-prepares the URL.
function loadPersistedMusic(): PersistedMusic | null {
  try {
    const raw = localStorage.getItem(MUSIC_STATE_KEY);
    if (!raw) return null;
    const value = JSON.parse(raw) as Record<string, unknown>;
    if (!value || !Array.isArray(value.queue)) return null;
    const queue = value.queue.slice(0, MAX_PERSIST_TRACKS)
      .map(restoredTrack)
      .filter((track): track is MusicTrack => track != null);
    if (queue.length === 0) return null;
    const index = typeof value.index === "number" && Number.isInteger(value.index)
      ? Math.max(0, Math.min(value.index, queue.length - 1)) : 0;
    const volume = typeof value.volume === "number" && Number.isFinite(value.volume)
      ? Math.max(0, Math.min(1, value.volume)) : 0.8;
    const repeat: RepeatMode = value.repeat === "all" || value.repeat === "one" || value.repeat === "off"
      ? value.repeat : "off";
    return {
      queue,
      index,
      progress: typeof value.progress === "number" && Number.isFinite(value.progress)
        ? Math.max(0, value.progress) : 0,
      duration: typeof value.duration === "number" && Number.isFinite(value.duration)
        ? Math.max(0, value.duration) : 0,
      volume,
      repeat,
      shuffle: value.shuffle === true,
    };
  } catch {
    return null;
  }
}

function persistMusic(state: MusicState) {
  try {
    if (state.queue.length === 0) {
      localStorage.removeItem(MUSIC_STATE_KEY);
      return;
    }
    const queue = state.queue.slice(0, MAX_PERSIST_TRACKS);
    const index = Math.min(state.index, queue.length - 1);
    localStorage.setItem(MUSIC_STATE_KEY, JSON.stringify({
      queue,
      index,
      progress: state.progress,
      duration: state.duration,
      volume: state.volume,
      repeat: state.repeat,
      shuffle: state.shuffle,
    } satisfies PersistedMusic));
  } catch {
    // Quota/unavailable storage is not a playback failure.
  }
}

function initialMusicState(): MusicState {
  const restored = loadPersistedMusic();
  return {
    ...EMPTY,
    ...(restored ?? {}),
    volume: restored?.volume ?? Number(localStorage.getItem("hdsl.music.volume") ?? 0.8),
    repeat: restored?.repeat ?? ((localStorage.getItem("hdsl.music.repeat") as RepeatMode) || "off"),
    shuffle: restored?.shuffle ?? localStorage.getItem("hdsl.music.shuffle") === "1",
    status: restored ? "paused" : "idle",
    prepareProgress: 0,
    error: "",
  };
}

const MusicContext = createContext<MusicApi | null>(null);

function coverOf(path: string): string {
  return withBase(`/api/transcode/media/cover?path=${encodeURIComponent(path)}`);
}

function trackOf(entry: { path: string; name: string }, meta?: TranscodeMediaMetadata): MusicTrack {
  return {
    path: entry.path,
    name: entry.name,
    title: meta?.title || entry.name.replace(/\.[^.]+$/, ""),
    artist: meta?.artist || meta?.album_artist || "",
    album: meta?.album || "",
    duration: meta?.durationSeconds ?? 0,
    coverUrl: meta?.hasCover ? coverOf(entry.path) : "",
  };
}

export function MusicProvider({ children }: { children: ReactNode }) {
  const audioRef = useRef<HTMLAudioElement | null>(null);
  const [state, setState] = useState<MusicState>(() => initialMusicState());
  const stateRef = useRef(state);
  const tokenRef = useRef(0);
  const pendingSeekRef = useRef(0);
  const metaCache = useRef(new Map<string, TranscodeMediaMetadata>());

  const update = useCallback((patch: Partial<MusicState>) => {
    stateRef.current = { ...stateRef.current, ...patch };
    setState(stateRef.current);
  }, []);

  // Progress changes every few hundred ms; persist on state transitions and a
  // coarse interval, not on every `timeupdate`.
  useEffect(() => {
    const save = () => persistMusic(stateRef.current);
    const timer = window.setInterval(save, 5000);
    const onVisibility = () => {
      if (document.visibilityState === "hidden") save();
    };
    window.addEventListener("beforeunload", save);
    document.addEventListener("visibilitychange", onVisibility);
    return () => {
      window.clearInterval(timer);
      window.removeEventListener("beforeunload", save);
      document.removeEventListener("visibilitychange", onVisibility);
    };
  }, []);

  useEffect(() => {
    persistMusic(stateRef.current);
  }, [state.queue, state.index, state.status, state.volume, state.repeat, state.shuffle, state.duration]);

  const setSource = useCallback((url: string) => {
    const audio = audioRef.current;
    if (!audio) return;
    audio.src = withBase(url);
    audio.load();
  }, []);

  const playIndex = useCallback(async (index: number, autoplay = true, startAt = 0) => {
    const queue = stateRef.current.queue;
    if (index < 0 || index >= queue.length) return;
    const token = ++tokenRef.current;
    const track = queue[index];
    pendingSeekRef.current = startAt > 0 ? startAt : 0;
    update({ index, status: "loading", progress: startAt > 0 ? startAt : 0,
      duration: track.duration, prepareProgress: 0, error: "" });
    try {
      let meta = metaCache.current.get(track.path);
      if (!meta) {
        meta = await api.transcode.mediaMetadata(track.path);
        metaCache.current.set(track.path, meta);
      }
      if (token !== tokenRef.current) return;
      const queueNext = stateRef.current.queue.slice();
      queueNext[index] = trackOf(track, meta);
      update({
        queue: queueNext,
        duration: meta.durationSeconds ?? track.duration,
      });

      let playback = await api.transcode.mediaPlay(track.path);
      if (token !== tokenRef.current) return;
      let attempts = 0;
      while (playback.mode === "preparing" && playback.id && attempts++ < 900) {
        await new Promise((resolve) => setTimeout(resolve, 800));
        if (token !== tokenRef.current) return;
        playback = await api.transcode.mediaPlayStatus(playback.id);
        update({ prepareProgress: playback.progress ?? 0 });
      }
      if (token !== tokenRef.current) return;
      if (!playback.url) {
        throw new Error(playback.error || "这个文件无法播放");
      }
      setSource(playback.url);
      update({ status: "loading", prepareProgress: 1 });
      if (autoplay) {
        const audio = audioRef.current;
        if (audio) {
          await audio.play().catch(() => {
            update({ status: "paused" });
          });
        }
      }
    } catch (e) {
      if (token === tokenRef.current) {
        update({ status: "error", error: errMsg(e) });
      }
    }
  }, [setSource, update]);

  const next = useCallback(() => {
    const { queue, index, repeat, shuffle } = stateRef.current;
    if (queue.length === 0) return;
    let nextIndex = index + 1;
    if (shuffle) {
      nextIndex = queue.length === 1 ? 0 : Math.floor(Math.random() * (queue.length - 1));
      if (nextIndex >= index) nextIndex += 1;
    } else if (repeat === "all" && nextIndex >= queue.length) {
      nextIndex = 0;
    }
    if (nextIndex >= queue.length) {
      update({ status: "paused", progress: 0 });
      return;
    }
    void playIndex(nextIndex);
  }, [playIndex, update]);

  const previous = useCallback(() => {
    const { index } = stateRef.current;
    if (index <= 0) {
      const audio = audioRef.current;
      if (audio && audio.currentSrc) {
        audio.currentTime = 0;
      } else {
        void playIndex(0, true, 0);
      }
      return;
    }
    void playIndex(index - 1);
  }, [playIndex]);

  const playFolder = useCallback(async (folder: string, startPath?: string,
                                       options?: { recursive?: boolean }) => {
    try {
      const scan = await api.transcode.mediaScan(folder, options?.recursive ?? true, 5000);
      const tracks = scan.entries
        .filter((entry) => entry.kind === "audio")
        .sort((a, b) => a.path.localeCompare(b.path))
        .map((entry) => trackOf(entry));
      if (tracks.length === 0) {
        throw new Error("这个文件夹里没有音乐");
      }
      const start = Math.max(0, tracks.findIndex((track) => track.path === startPath));
      update({ queue: tracks, index: start, status: "loading", error: "" });
      await playIndex(start);
    } catch (e) {
      update({ status: "error", error: errMsg(e) });
    }
  }, [playIndex, update]);

  const toggle = useCallback(() => {
    const audio = audioRef.current;
    const current = stateRef.current;
    if (!audio || current.queue.length === 0 || current.status === "loading") return;
    // 刷新后控制条还在，但 audio 没有 src：第一次点播放要重新准备 URL，
    // 并从上次的进度继续。
    if (!audio.currentSrc || audio.readyState === 0) {
      void playIndex(current.index, true, current.progress);
      return;
    }
    if (audio.paused) {
      void audio.play().catch(() => update({ status: "paused" }));
    } else {
      audio.pause();
    }
  }, [playIndex, update]);

  const seek = useCallback((seconds: number) => {
    const audio = audioRef.current;
    if (!Number.isFinite(seconds)) return;
    const target = Math.max(0, seconds);
    if (audio && audio.currentSrc && audio.readyState > 0) {
      audio.currentTime = target;
      update({ progress: audio.currentTime });
    } else {
      // Restored-after-refresh state has no media source yet; remember the
      // target so the next play starts there.
      pendingSeekRef.current = target;
      update({ progress: target });
    }
  }, [update]);

  const setVolume = useCallback((value: number) => {
    const volume = Math.max(0, Math.min(1, value));
    localStorage.setItem("hdsl.music.volume", String(volume));
    if (audioRef.current) audioRef.current.volume = volume;
    update({ volume });
  }, [update]);

  const toggleRepeat = useCallback(() => {
    const order: RepeatMode[] = ["off", "all", "one"];
    const repeat = order[(order.indexOf(stateRef.current.repeat) + 1) % order.length];
    localStorage.setItem("hdsl.music.repeat", repeat);
    update({ repeat });
  }, [update]);

  const toggleShuffle = useCallback(() => {
    const shuffle = !stateRef.current.shuffle;
    localStorage.setItem("hdsl.music.shuffle", shuffle ? "1" : "0");
    update({ shuffle });
  }, [update]);

  const stop = useCallback(() => {
    const audio = audioRef.current;
    if (audio) {
      audio.pause();
      audio.removeAttribute("src");
      audio.load();
    }
    pendingSeekRef.current = 0;
    update({ ...EMPTY, volume: stateRef.current.volume, repeat: stateRef.current.repeat, shuffle: stateRef.current.shuffle });
  }, [update]);

  useEffect(() => {
    const audio = audioRef.current;
    if (!audio) return;
    audio.volume = stateRef.current.volume;
    // timeupdate 一秒能来四次；进度条和「mm:ss」只要秒级精度。每次 update 都会换掉
    // context value，让全局挂着的 MusicBar 重渲染一次——而它是一整块 backdrop-filter
    // 模糊面板（media.css .music-bar），播放音乐时等于每秒四次模糊重绘，挂在后台也在跑。
    const onTime = () => {
      const next = audio.currentTime;
      if (Math.floor(next) === Math.floor(stateRef.current.progress)) return;
      update({ progress: next });
    };
    const onDuration = () => update({ duration: audio.duration || stateRef.current.duration });
    const onPlay = () => update({ status: "playing" });
    const onPause = () => {
      if (stateRef.current.status !== "loading" && stateRef.current.status !== "error") {
        update({ status: "paused" });
      }
    };
    const onEnded = () => {
      const { repeat } = stateRef.current;
      if (repeat === "one") {
        audio.currentTime = 0;
        void audio.play();
        return;
      }
      next();
    };
    const onError = () => update({ status: "error", error: "这个音频无法播放" });
    const onLoadedMetadata = () => {
      const pending = pendingSeekRef.current;
      if (pending > 0) {
        const limit = Number.isFinite(audio.duration)
          ? Math.max(0, audio.duration - 0.25) : pending;
        audio.currentTime = Math.min(pending, limit);
        pendingSeekRef.current = 0;
        update({ progress: audio.currentTime, duration: audio.duration || stateRef.current.duration });
      }
    };
    audio.addEventListener("timeupdate", onTime);
    audio.addEventListener("durationchange", onDuration);
    audio.addEventListener("loadedmetadata", onLoadedMetadata);
    audio.addEventListener("play", onPlay);
    audio.addEventListener("pause", onPause);
    audio.addEventListener("ended", onEnded);
    audio.addEventListener("error", onError);
    return () => {
      audio.removeEventListener("timeupdate", onTime);
      audio.removeEventListener("durationchange", onDuration);
      audio.removeEventListener("loadedmetadata", onLoadedMetadata);
      audio.removeEventListener("play", onPlay);
      audio.removeEventListener("pause", onPause);
      audio.removeEventListener("ended", onEnded);
      audio.removeEventListener("error", onError);
    };
  }, [next, update]);

  const current = state.queue[state.index] ?? null;
  const apiValue = useMemo<MusicApi>(() => ({
    ...state,
    current,
    playFolder,
    toggle,
    next,
    previous,
    seek,
    setVolume,
    toggleRepeat,
    toggleShuffle,
    stop,
  }), [current, next, playFolder, previous, seek, setVolume, state, stop, toggle, toggleRepeat, toggleShuffle]);

  return (
    <MusicContext.Provider value={apiValue}>
      {children}
      <audio ref={audioRef} preload="metadata" />
    </MusicContext.Provider>
  );
}

export function useMusic(): MusicApi {
  const value = useContext(MusicContext);
  if (!value) throw new Error("useMusic must be used inside MusicProvider");
  return value;
}

function PlayPauseIcon({ playing }: { playing: boolean }) {
  return playing ? (
    <svg viewBox="0 0 24 24" width="16" height="16" aria-hidden="true">
      <path fill="currentColor" d="M6 5h4v14H6zM14 5h4v14h-4z" />
    </svg>
  ) : (
    <svg viewBox="0 0 24 24" width="16" height="16" aria-hidden="true">
      <path fill="currentColor" d="M8 5v14l11-7z" />
    </svg>
  );
}

function PreviousIcon() {
  return (
    <svg viewBox="0 0 24 24" width="16" height="16" aria-hidden="true">
      <path fill="currentColor" d="M6 6h2v12H6zm3.5 6 8.5 6V6z" />
    </svg>
  );
}

function NextIcon() {
  return (
    <svg viewBox="0 0 24 24" width="16" height="16" aria-hidden="true">
      <path fill="currentColor" d="M16 6h2v12h-2zM6 6l8.5 6L6 18z" />
    </svg>
  );
}

export function MusicBar() {
  const music = useMusic();
  const location = useLocation();
  const [mini, setMini] = useState<boolean>(() => {
    const saved = localStorage.getItem("hdsl.music.mini");
    if (saved === "1") return true;
    if (saved === "0") return false;
    // 手机上默认就是一张小卡片；桌面第一次出现时展开。
    return typeof window !== "undefined" && window.matchMedia("(max-width: 860px)").matches;
  });
  // 播放条只属于主界面与媒体库；其他页面保持播放，但不放控制条。
  const onMain = location.pathname === "/";
  const onLibrary = location.pathname === "/transcode"
    && new URLSearchParams(location.search).get("tab") === "library";
  const visibleRoute = onMain || onLibrary;
  const hasTrack = music.status !== "idle" && music.queue.length > 0 && music.current != null;
  useEffect(() => {
    if (!visibleRoute || !hasTrack) return;
    document.body.classList.add("has-music-bar");
    return () => document.body.classList.remove("has-music-bar");
  }, [visibleRoute, hasTrack]);

  // 键盘操作只在播放条出现的页面上生效；输入框、选择器和弹窗里不抢键。
  const musicRef = useRef(music);
  musicRef.current = music;
  useEffect(() => {
    if (!visibleRoute) return;
    const onKey = (event: KeyboardEvent) => {
      const target = event.target as HTMLElement | null;
      if (target && (target.isContentEditable
        || target.tagName === "INPUT"
        || target.tagName === "TEXTAREA"
        || target.tagName === "SELECT")) return;
      if (event.metaKey || event.ctrlKey || event.altKey) return;
      if (document.querySelector(".pi-modal-backdrop, .dialog-backdrop, [role='dialog']")) return;
      const m = musicRef.current;
      if (m.queue.length === 0) return;
      switch (event.code) {
        case "Space": {
          if (target?.tagName === "BUTTON" || target?.tagName === "A" || event.repeat) return;
          event.preventDefault();
          m.toggle();
          break;
        }
        case "ArrowLeft":
          event.preventDefault();
          m.seek(Math.max(0, m.progress - 5));
          break;
        case "ArrowRight":
          event.preventDefault();
          m.seek(Math.min(m.duration || Infinity, m.progress + 5));
          break;
        case "ArrowUp":
          event.preventDefault();
          m.setVolume(Math.min(1, m.volume + 0.05));
          break;
        case "ArrowDown":
          event.preventDefault();
          m.setVolume(Math.max(0, m.volume - 0.05));
          break;
        case "KeyN":
          if (event.repeat) return;
          event.preventDefault();
          m.next();
          break;
        case "KeyP":
          if (event.repeat) return;
          event.preventDefault();
          m.previous();
          break;
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [visibleRoute]);
  if (!visibleRoute) return null;
  if (music.status === "idle" || music.queue.length === 0 || !music.current) return null;
  const track = music.current;
  const total = music.duration || track.duration || 0;
  const setMiniMode = (next: boolean) => {
    localStorage.setItem("hdsl.music.mini", next ? "1" : "0");
    setMini(next);
  };
  return (
    <div className={`music-bar${mini ? " mini" : ""}`}>
      <div className="music-head">
        <div className="music-cover">
          {track.coverUrl ? <img src={track.coverUrl} alt="" onError={(e) => { e.currentTarget.style.display = "none"; }} /> : null}
          <span>♪</span>
        </div>
        <div className="music-meta">
          <div className="music-title" title={track.path}>{track.title || track.name}</div>
          <div className="music-artist">{[track.artist, track.album].filter(Boolean).join(" · ") || "未知艺术家"}</div>
        </div>
        <div className="music-actions">
          {mini && (
            <button
              type="button"
              className="music-btn primary"
              title={music.status === "playing" ? "暂停" : "播放"}
              aria-label={music.status === "playing" ? "暂停" : "播放"}
              onClick={music.toggle}
            >
              {music.status === "loading" ? <span className="music-loading">…</span>
                : <PlayPauseIcon playing={music.status === "playing"} />}
            </button>
          )}
          <button
            type="button"
            className="music-btn"
            title={mini ? "展开播放器" : "收起为卡片"}
            aria-label={mini ? "展开播放器" : "收起为卡片"}
            aria-expanded={!mini}
            onClick={() => setMiniMode(!mini)}
          >
            {mini ? "⤢" : "⤡"}
          </button>
          <button type="button" className="music-btn" title="关闭" aria-label="关闭播放器" onClick={music.stop}>✕</button>
        </div>
      </div>
      <div className="music-controls">
        <button type="button" className="music-btn wide" title="随机" onClick={music.toggleShuffle}
                style={{ opacity: music.shuffle ? 1 : 0.45 }}>随机</button>
        <button type="button" className="music-btn" title="上一首（P）" aria-label="上一首" onClick={music.previous}>
          <PreviousIcon />
        </button>
        <button type="button" className="music-btn primary"
                title={music.status === "playing" ? "暂停（空格）" : "播放（空格）"}
                aria-label={music.status === "playing" ? "暂停" : "播放"}
                onClick={music.toggle}>
          {music.status === "loading" ? <span className="music-loading">…</span>
            : <PlayPauseIcon playing={music.status === "playing"} />}
        </button>
        <button type="button" className="music-btn" title="下一首（N）" aria-label="下一首" onClick={music.next}>
          <NextIcon />
        </button>
        <button type="button" className="music-btn wide" title={`循环：${music.repeat}`} onClick={music.toggleRepeat}
                style={{ opacity: music.repeat === "off" ? 0.45 : 1 }}>
          {music.repeat === "one" ? "单曲" : "循环"}
        </button>
      </div>
      <div className="music-progress">
        <span>{formatTime(music.progress)}</span>
        <input
          type="range"
          min={0}
          max={Math.max(1, total)}
          step={0.5}
          value={Math.min(music.progress, total || 1)}
          onChange={(event) => music.seek(Number(event.target.value))}
        />
        <span>{formatTime(total)}</span>
      </div>
      <div className="music-volume">
        <span>音量</span>
        <input
          type="range"
          min={0}
          max={1}
          step={0.01}
          value={music.volume}
          onChange={(event) => music.setVolume(Number(event.target.value))}
        />
      </div>
      <div className="music-hints">
        <span><kbd>空格</kbd>播放</span>
        <span><kbd>←</kbd><kbd>→</kbd>快进/退</span>
        <span><kbd>↑</kbd><kbd>↓</kbd>音量</span>
        <span><kbd>N</kbd>/<kbd>P</kbd>切歌</span>
      </div>
      {music.status === "loading" && music.prepareProgress > 0 && music.prepareProgress < 1 && (
        <span className="music-prepare">准备 {Math.round(music.prepareProgress * 100)}%</span>
      )}
      {music.status === "error" && <span className="music-error" title={music.error}>播放失败</span>}
    </div>
  );
}

function formatTime(seconds: number): string {
  if (!Number.isFinite(seconds) || seconds < 0) return "0:00";
  const total = Math.floor(seconds);
  const m = Math.floor(total / 60);
  const s = total % 60;
  return `${m}:${String(s).padStart(2, "0")}`;
}
