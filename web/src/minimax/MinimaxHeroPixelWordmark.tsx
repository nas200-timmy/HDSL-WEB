import { useEffect, useRef } from "react";
import { buildPixelWordmark, createWordmarkPixels, isPixelVisible, wordmarkPhase } from "./pixelWordmark";
import type { WordmarkGrid, WordmarkPixel } from "./pixelWordmark";

const FULL = buildPixelWordmark("MINIMAX CODE");
const COMPACT = buildPixelWordmark("MINIMAX");
const FRAME_MS = 1000 / 30;
const COMPACT_WIDTH = 560;

function drawWordmark(
  ctx: CanvasRenderingContext2D,
  width: number,
  height: number,
  pixels: readonly WordmarkPixel[],
  wordmark: WordmarkGrid,
  spread: number,
  dissolve: number,
  dark: boolean,
): void {
  ctx.clearRect(0, 0, width, height);
  const pitch = Math.max(3, Math.min(
    Math.floor((width - 24) / wordmark.columns),
    Math.floor(120 / wordmark.rows),
    18,
  ));
  const gap = pitch >= 10 ? 2 : 1;
  const size = Math.max(1, pitch - gap);
  const originX = Math.round((width - wordmark.columns * pitch) / 2);
  const originY = Math.round((height - wordmark.rows * pitch) / 2);
  const phase = { cycle: 0, spread, dissolve };
  for (const pixel of pixels) {
    if (!isPixelVisible(pixel, phase)) continue;
    ctx.globalAlpha = pixel.alpha * (dark ? 1.35 : 1);
    ctx.fillStyle = pixel.color;
    ctx.fillRect(originX + pixel.x * pitch + gap / 2, originY + pixel.y * pitch + gap / 2, size, size);
  }
  ctx.globalAlpha = 1;
}

/** 首页背景像素字标：字标成形后停留、再随机消散，后台隐藏或开启减少动态效果时静止。 */
export function MinimaxHeroPixelWordmark() {
  const canvasRef = useRef<HTMLCanvasElement>(null);

  useEffect(() => {
    const canvas = canvasRef.current;
    if (!canvas) return undefined;
    const ctx = canvas.getContext("2d");
    if (!ctx) return undefined;

    let raf = 0;
    let lastTick = 0;
    let elapsed = 2.2;
    let pixels: readonly WordmarkPixel[] = [];
    let pixelKey = "";
    let dpr = 1;

    const render = () => {
      const rect = canvas.getBoundingClientRect();
      dpr = Math.min(window.devicePixelRatio || 1, 2);
      const w = Math.max(1, rect.width);
      const h = Math.max(1, rect.height);
      if (canvas.width !== Math.round(w * dpr) || canvas.height !== Math.round(h * dpr)) {
        canvas.width = Math.round(w * dpr);
        canvas.height = Math.round(h * dpr);
      }
      ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
      const wordmark = w < COMPACT_WIDTH ? COMPACT : FULL;
      const phase = wordmarkPhase(elapsed);
      const key = `${wordmark.text}:${phase.cycle}`;
      if (key !== pixelKey) {
        pixelKey = key;
        pixels = createWordmarkPixels(wordmark, phase.cycle);
      }
      const dark = Boolean(canvas.closest(".mm-root")?.classList.contains("mm-dark"));
      drawWordmark(ctx, w, h, pixels, wordmark, phase.spread, phase.dissolve, dark);
    };

    const stop = () => {
      if (raf) cancelAnimationFrame(raf);
      raf = 0;
    };

    const tick = (now: number) => {
      raf = 0;
      if (document.hidden) return;
      if (now - lastTick >= FRAME_MS) {
        if (lastTick > 0) elapsed += (now - lastTick) / 1000;
        lastTick = now;
        render();
      }
      raf = requestAnimationFrame(tick);
    };

    const reduced = window.matchMedia("(prefers-reduced-motion: reduce)");
    const start = () => {
      stop();
      lastTick = 0;
      render();
      if (!reduced.matches) raf = requestAnimationFrame(tick);
    };

    const onVisibility = () => {
      if (document.hidden) stop();
      else start();
    };

    start();
    const observer = new ResizeObserver(() => render());
    observer.observe(canvas);
    document.addEventListener("visibilitychange", onVisibility);
    reduced.addEventListener("change", start);

    return () => {
      stop();
      observer.disconnect();
      document.removeEventListener("visibilitychange", onVisibility);
      reduced.removeEventListener("change", start);
    };
  }, []);

  return <canvas ref={canvasRef} className="mm-hero-wordmark-canvas" aria-hidden="true" />;
}
