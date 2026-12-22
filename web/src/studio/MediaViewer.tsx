// Studio 媒体查看器：居中模态窗（不是全屏），图片缩放/平移，视频用原生播放器。
// 视觉上沿用面板媒体库的 .media-player-backdrop 遮罩语义，内部重排为
// 顶部工具条 + 左侧舞台 + 右侧信息面板；100% 时在窗内滚动，不撑破页面。

import { useCallback, useEffect, useRef, useState } from "react";
import { createPortal } from "react-dom";
import {
  ArrowBackIcon, ArrowForwardIcon, CloseIcon, DeleteIcon, DownloadIcon,
  InfoIcon, MusicNoteIcon, StarIcon,
} from "../components/icons";
import { useStudioMobile } from "./StudioContext";

export interface MediaViewerField {
  label: string;
  value: React.ReactNode;
  /** 等宽字体（seed、任务号）。 */
  mono?: boolean;
}

export interface MediaViewerItem {
  id: string;
  kind: "image" | "video" | "audio";
  /** 原图/原片地址。 */
  src: string;
  /** 视频首帧封面（后端缩略图）。 */
  poster?: string;
  title?: string;
  subtitle?: string;
  /** 提示词，单独一整段展示。 */
  prompt?: string;
  favorite?: boolean;
  fields?: MediaViewerField[];
}

interface Props {
  items: MediaViewerItem[];
  index: number;
  onIndexChange: (index: number) => void;
  onClose: () => void;
  onDownload?: (item: MediaViewerItem) => void;
  onToggleFavorite?: (item: MediaViewerItem) => void;
  onDelete?: (item: MediaViewerItem) => void;
}

type Gesture =
  | {
      kind: "pan";
      startX: number;
      startY: number;
      startScrollLeft: number;
      startScrollTop: number;
    }
  | { kind: "pinch"; startDist: number; startScale: number };

const MIN_SCALE = 0.05;
const MAX_SCALE = 12;

function clampScale(value: number): number {
  return Math.min(MAX_SCALE, Math.max(MIN_SCALE, value));
}

function pointerDistance(
  a: { x: number; y: number },
  b: { x: number; y: number }
): number {
  return Math.hypot(a.x - b.x, a.y - b.y);
}

export function MediaViewer({
  items,
  index,
  onIndexChange,
  onClose,
  onDownload,
  onToggleFavorite,
  onDelete,
}: Props) {
  const item = items[index];
  const mobile = useStudioMobile();
  const scrollRef = useRef<HTMLDivElement | null>(null);
  const pointersRef = useRef<Map<number, { x: number; y: number }>>(new Map());
  const gestureRef = useRef<Gesture | null>(null);
  const scaleRef = useRef(1);

  const [scale, setScale] = useState(1);
  const [fitMode, setFitMode] = useState(true);
  const [fitScale, setFitScale] = useState(1);
  const [natural, setNatural] = useState<{ w: number; h: number } | null>(null);
  const [viewport, setViewport] = useState({ w: 0, h: 0 });
  const [dragging, setDragging] = useState(false);
  const [infoOpen, setInfoOpen] = useState(!mobile);

  scaleRef.current = scale;

  // 窄屏默认把信息面板收起（工具栏上的「信息」按钮可再打开）。
  useEffect(() => {
    setInfoOpen(!mobile);
  }, [mobile]);

  const hasPrev = index > 0;
  const hasNext = index < items.length - 1;
  const isImage = item?.kind === "image";

  const goPrev = useCallback(() => {
    if (index > 0) onIndexChange(index - 1);
  }, [index, onIndexChange]);
  const goNext = useCallback(() => {
    if (index < items.length - 1) onIndexChange(index + 1);
  }, [index, items.length, onIndexChange]);

  // Esc 关闭、左右方向键翻页；打开时锁住页面滚动。
  useEffect(() => {
    const onKey = (event: KeyboardEvent) => {
      if (event.key === "Escape") {
        event.stopPropagation();
        onClose();
      } else if (event.key === "ArrowLeft") {
        event.preventDefault();
        goPrev();
      } else if (event.key === "ArrowRight") {
        event.preventDefault();
        goNext();
      }
    };
    window.addEventListener("keydown", onKey, true);
    const previous = document.body.style.overflow;
    document.body.style.overflow = "hidden";
    return () => {
      window.removeEventListener("keydown", onKey, true);
      document.body.style.overflow = previous;
    };
  }, [onClose, goPrev, goNext]);

  // 舞台尺寸：适应大小随窗口/信息面板变化重算。
  useEffect(() => {
    const el = scrollRef.current;
    if (!el) return;
    const measure = () => setViewport({ w: el.clientWidth, h: el.clientHeight });
    measure();
    const observer = new ResizeObserver(measure);
    observer.observe(el);
    return () => observer.disconnect();
  }, []);

  // 切换素材：回到「适应」，滚动归零。
  useEffect(() => {
    setFitMode(true);
    setNatural(null);
    setScale(1);
    scaleRef.current = 1;
    pointersRef.current.clear();
    gestureRef.current = null;
    setDragging(false);
    const el = scrollRef.current;
    if (el) {
      el.scrollLeft = 0;
      el.scrollTop = 0;
    }
  }, [item?.id]);

  // 适应比例 = 图片完整放进窗内（不放大超过 100%）。
  useEffect(() => {
    if (!natural || viewport.w <= 0 || viewport.h <= 0) return;
    const fit = Math.min(viewport.w / natural.w, viewport.h / natural.h, 1);
    setFitScale(fit);
    if (fitMode) {
      setScale(fit);
      scaleRef.current = fit;
      const el = scrollRef.current;
      if (el) {
        el.scrollLeft = 0;
        el.scrollTop = 0;
      }
    }
  }, [natural, viewport.w, viewport.h, fitMode]);

  /// 以锚点（窗内坐标）为中心缩放；不传锚点就围绕视口中心。
  const zoomTo = (next: number, anchorX?: number, anchorY?: number) => {
    const el = scrollRef.current;
    if (!el) return;
    const from = scaleRef.current;
    const to = clampScale(next);
    if (Math.abs(to - from) < 0.000001) return;
    const ax = anchorX ?? el.clientWidth / 2;
    const ay = anchorY ?? el.clientHeight / 2;
    const contentX = el.scrollLeft + ax;
    const contentY = el.scrollTop + ay;
    const ratio = to / from;
    setFitMode(false);
    setScale(to);
    scaleRef.current = to;
    requestAnimationFrame(() => {
      const node = scrollRef.current;
      if (!node) return;
      node.scrollLeft = contentX * ratio - ax;
      node.scrollTop = contentY * ratio - ay;
    });
  };

  // 滚轮缩放：原生 passive:false 监听，按鼠标位置做锚点。
  useEffect(() => {
    const el = scrollRef.current;
    if (!el) return;
    const onWheel = (event: WheelEvent) => {
      if (!isImage) return;
      event.preventDefault();
      const rect = el.getBoundingClientRect();
      zoomTo(
        scaleRef.current * Math.exp(-event.deltaY * 0.0015),
        event.clientX - rect.left,
        event.clientY - rect.top
      );
    };
    el.addEventListener("wheel", onWheel, { passive: false });
    return () => el.removeEventListener("wheel", onWheel);
    // zoomTo 只依赖 ref/state setter，不随渲染变化。
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [isImage, item?.id]);

  const applyFit = () => {
    const el = scrollRef.current;
    setFitMode(true);
    setScale(fitScale);
    scaleRef.current = fitScale;
    if (el) {
      el.scrollLeft = 0;
      el.scrollTop = 0;
    }
  };

  const applyActual = () => {
    setFitMode(false);
    setScale(1);
    scaleRef.current = 1;
    requestAnimationFrame(() => {
      const el = scrollRef.current;
      if (!el) return;
      // 100% 时从图片中心开始看，超出部分在窗内滚动。
      el.scrollLeft = (el.scrollWidth - el.clientWidth) / 2;
      el.scrollTop = (el.scrollHeight - el.clientHeight) / 2;
    });
  };

  // ---------------------------------------------------------- 拖拽 / 双指缩放

  const onPointerDown = (event: React.PointerEvent<HTMLImageElement>) => {
    if (!isImage || (event.pointerType === "mouse" && event.button !== 0)) return;
    event.preventDefault();
    event.currentTarget.setPointerCapture?.(event.pointerId);
    pointersRef.current.set(event.pointerId, { x: event.clientX, y: event.clientY });
    const el = scrollRef.current;
    if (pointersRef.current.size === 1) {
      gestureRef.current = {
        kind: "pan",
        startX: event.clientX,
        startY: event.clientY,
        startScrollLeft: el?.scrollLeft ?? 0,
        startScrollTop: el?.scrollTop ?? 0,
      };
      setDragging(true);
    } else if (pointersRef.current.size === 2) {
      const [a, b] = [...pointersRef.current.values()];
      gestureRef.current = {
        kind: "pinch",
        startDist: Math.max(pointerDistance(a, b), 1),
        startScale: scaleRef.current,
      };
    }
  };

  const onPointerMove = (event: React.PointerEvent<HTMLImageElement>) => {
    if (!pointersRef.current.has(event.pointerId)) return;
    pointersRef.current.set(event.pointerId, { x: event.clientX, y: event.clientY });
    const gesture = gestureRef.current;
    if (!gesture) return;

    if (pointersRef.current.size >= 2) {
      if (gesture.kind !== "pinch") return;
      const [a, b] = [...pointersRef.current.values()];
      const next = clampScale(
        gesture.startScale * (pointerDistance(a, b) / gesture.startDist)
      );
      const el = scrollRef.current;
      if (el) {
        const rect = el.getBoundingClientRect();
        const ax = (a.x + b.x) / 2 - rect.left;
        const ay = (a.y + b.y) / 2 - rect.top;
        const from = scaleRef.current;
        const contentX = el.scrollLeft + ax;
        const contentY = el.scrollTop + ay;
        const ratio = next / from;
        el.scrollLeft = contentX * ratio - ax;
        el.scrollTop = contentY * ratio - ay;
      }
      setFitMode(false);
      setScale(next);
      scaleRef.current = next;
      return;
    }

    if (gesture.kind === "pan") {
      const el = scrollRef.current;
      if (!el) return;
      el.scrollLeft = gesture.startScrollLeft - (event.clientX - gesture.startX);
      el.scrollTop = gesture.startScrollTop - (event.clientY - gesture.startY);
    }
  };

  const endPointer = (event: React.PointerEvent<HTMLImageElement>) => {
    pointersRef.current.delete(event.pointerId);
    event.currentTarget.releasePointerCapture?.(event.pointerId);
    const el = scrollRef.current;
    if (pointersRef.current.size === 1) {
      const [point] = [...pointersRef.current.values()];
      gestureRef.current = {
        kind: "pan",
        startX: point.x,
        startY: point.y,
        startScrollLeft: el?.scrollLeft ?? 0,
        startScrollTop: el?.scrollTop ?? 0,
      };
    } else if (pointersRef.current.size === 0) {
      gestureRef.current = null;
      setDragging(false);
    }
  };

  if (!item) return null;

  const percent = Math.round(scale * 100);
  const panning = scale > fitScale * 1.01;
  const canvasStyle = isImage && natural
    ? {
        width: Math.max(viewport.w, natural.w * scale),
        height: Math.max(viewport.h, natural.h * scale),
      }
    : undefined;

  return createPortal(
    <div
      className="media-player-backdrop studio-viewer-backdrop"
      onMouseDown={(event) => {
        if (event.target === event.currentTarget) onClose();
      }}
    >
      <div
        className={`studio-viewer${infoOpen ? " has-info" : ""}`}
        role="dialog"
        aria-modal="true"
        aria-label={item.title || "媒体查看器"}
      >
        <header className="studio-viewer-bar">
          <div className="studio-viewer-heading">
            <div className="studio-viewer-title" title={item.title}>
              {item.title || "未命名素材"}
            </div>
            <div className="studio-viewer-sub">
              {[item.subtitle, `${index + 1} / ${items.length}`].filter(Boolean).join(" · ")}
            </div>
          </div>
          <div className="studio-viewer-actions">
            {onDownload && (
              <button
                type="button"
                className="studio-viewer-btn"
                title="下载原文件"
                aria-label="下载"
                onClick={() => onDownload(item)}
              >
                <DownloadIcon size={18} />
                <span>下载</span>
              </button>
            )}
            {onToggleFavorite && (
              <button
                type="button"
                className={`studio-viewer-btn${item.favorite ? " is-starred" : ""}`}
                title={item.favorite ? "取消收藏" : "收藏"}
                aria-label={item.favorite ? "取消收藏" : "收藏"}
                onClick={() => onToggleFavorite(item)}
              >
                <StarIcon size={18} />
                <span>{item.favorite ? "已收藏" : "收藏"}</span>
              </button>
            )}
            {onDelete && (
              <button
                type="button"
                className="studio-viewer-btn danger"
                title="删除素材"
                aria-label="删除"
                onClick={() => onDelete(item)}
              >
                <DeleteIcon size={18} />
                <span>删除</span>
              </button>
            )}
            <button
              type="button"
              className="studio-viewer-btn studio-viewer-info-btn"
              title={infoOpen ? "隐藏信息面板" : "显示信息面板"}
              aria-label="信息面板"
              aria-pressed={infoOpen}
              onClick={() => setInfoOpen((open) => !open)}
            >
              <InfoIcon size={18} />
            </button>
            <button
              type="button"
              className="studio-viewer-btn studio-viewer-close"
              title="关闭（Esc）"
              aria-label="关闭"
              onClick={onClose}
            >
              <CloseIcon size={20} />
            </button>
          </div>
        </header>

        <div className="studio-viewer-main">
          <div className="studio-viewer-stage">
            <div
              className="studio-viewer-scroll"
              ref={scrollRef}
              style={{ cursor: isImage && panning ? (dragging ? "grabbing" : "grab") : "default" }}
              onMouseDown={(event) => {
                if (event.target === event.currentTarget) onClose();
              }}
            >
              <div
                className="studio-viewer-canvas"
                style={canvasStyle}
                onMouseDown={(event) => {
                  if (event.target === event.currentTarget) onClose();
                }}
              >
                {item.kind === "image" ? (
                  <img
                    key={item.id}
                    className="studio-viewer-image"
                    src={item.src}
                    alt={item.title || ""}
                    draggable={false}
                    style={natural
                      ? { width: natural.w * scale, height: natural.h * scale }
                      : { maxWidth: "100%", maxHeight: "100%" }}
                    onLoad={(event) => {
                      const img = event.currentTarget;
                      setNatural({ w: img.naturalWidth || 1, h: img.naturalHeight || 1 });
                    }}
                    onPointerDown={onPointerDown}
                    onPointerMove={onPointerMove}
                    onPointerUp={endPointer}
                    onPointerCancel={endPointer}
                    onDoubleClick={() => {
                      if (fitMode) applyActual();
                      else applyFit();
                    }}
                  />
                ) : item.kind === "video" ? (
                  <video
                    key={item.id}
                    className="studio-viewer-video"
                    src={item.src}
                    poster={item.poster}
                    controls
                    playsInline
                    preload="metadata"
                  />
                ) : (
                  <div className="studio-viewer-audio">
                    <span className="studio-viewer-audio-mark"><MusicNoteIcon size={64} /></span>
                    <audio key={item.id} src={item.src} controls preload="metadata" />
                  </div>
                )}
              </div>
            </div>

            <button
              type="button"
              className="studio-viewer-nav prev"
              aria-label="上一张"
              title="上一张（←）"
              disabled={!hasPrev}
              onClick={goPrev}
            >
              <ArrowBackIcon size={22} />
            </button>
            <button
              type="button"
              className="studio-viewer-nav next"
              aria-label="下一张"
              title="下一张（→）"
              disabled={!hasNext}
              onClick={goNext}
            >
              <ArrowForwardIcon size={22} />
            </button>

            {isImage && (
              <div className="studio-viewer-zoombar" onMouseDown={(event) => event.stopPropagation()}>
                <button
                  type="button"
                  className={`studio-viewer-zoom-btn${fitMode ? " is-active" : ""}`}
                  onClick={applyFit}
                >
                  适应
                </button>
                <button
                  type="button"
                  className={`studio-viewer-zoom-btn${!fitMode && Math.abs(scale - 1) < 0.001 ? " is-active" : ""}`}
                  onClick={applyActual}
                >
                  100%
                </button>
                <span className="studio-viewer-zoom-sep" />
                <button
                  type="button"
                  className="studio-viewer-zoom-btn square"
                  aria-label="缩小"
                  title="缩小"
                  onClick={() => zoomTo(scaleRef.current / 1.25)}
                >
                  −
                </button>
                <span className="studio-viewer-percent">{percent}%</span>
                <button
                  type="button"
                  className="studio-viewer-zoom-btn square"
                  aria-label="放大"
                  title="放大"
                  onClick={() => zoomTo(scaleRef.current * 1.25)}
                >
                  +
                </button>
              </div>
            )}
          </div>

          <aside className={`studio-viewer-info${infoOpen ? " is-open" : ""}`}>
            <div className="studio-viewer-info-head">
              <span>素材信息</span>
              <button
                type="button"
                className="icon-btn on-variant"
                aria-label="关闭信息面板"
                title="关闭信息面板"
                onClick={() => setInfoOpen(false)}
              >
                <CloseIcon size={16} />
              </button>
            </div>
            <div className="studio-viewer-info-body">
              <div className="studio-viewer-info-title">{item.title || "未命名素材"}</div>
              {item.subtitle && <div className="studio-viewer-info-sub">{item.subtitle}</div>}
              {item.fields && item.fields.length > 0 && (
                <dl className="studio-viewer-fields">
                  {item.fields.map((field) => (
                    <div className="studio-viewer-field" key={field.label}>
                      <dt>{field.label}</dt>
                      <dd className={field.mono ? "mono" : undefined}>{field.value}</dd>
                    </div>
                  ))}
                </dl>
              )}
              {item.prompt && (
                <div className="studio-viewer-prompt">
                  <div className="studio-viewer-prompt-head">提示词</div>
                  <div className="studio-viewer-prompt-body">{item.prompt}</div>
                </div>
              )}
            </div>
          </aside>
        </div>
      </div>
    </div>,
    document.body
  );
}
