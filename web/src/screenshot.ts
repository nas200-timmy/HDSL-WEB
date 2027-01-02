import { domToCanvas } from "modern-screenshot";
import { formatDateTime } from "./utils";

/*
 * 长截图：把当前页面内容区（以及它内部所有 overflow 滚动容器）临时展开，
 * 按高 DPI 渲染成一张带浅色底、圆角卡片和页脚的 PNG。
 *
 * 这是「重渲染」而不是浏览器合成结果：modern-screenshot 会把 DOM 克隆进
 * SVG foreignObject 再交给浏览器画一遍，绝大多数 CSS 都忠实，但
 * `backdrop-filter` 这类合成层效果会丢失。
 */

interface SavedProperty {
  name: string;
  value: string;
  priority: string;
}

interface SavedElement {
  element: HTMLElement;
  properties: SavedProperty[];
  scrollTop: number;
  scrollLeft: number;
}

const MAX_SIDE = 30_000;
const MAX_AREA = 120_000_000;
const OUTER_PADDING = 40;
const FOOTER_GAP = 18;
const FOOTER_HEIGHT = 30;
const CARD_RADIUS = 16;

/// 截图的根：优先用页面显式声明的区域，其次退回内容区。
/// 主界面没有 `data-screenshot-root`，也不提供按钮；设置页会显式标注，
/// 避免像旧版那样抓到侧边栏或整页外框。
function findTarget(): HTMLElement | null {
  return (
    document.querySelector<HTMLElement>("[data-screenshot-root]") ??
    document.querySelector<HTMLElement>(".page-content") ??
    document.querySelector<HTMLElement>(".decorator-content")
  );
}

function clipsVertically(element: HTMLElement): boolean {
  const style = getComputedStyle(element);
  if (!/(hidden|auto|scroll|clip)/.test(style.overflowY)) {
    return false;
  }
  return element.scrollHeight > element.clientHeight + 1;
}

function expandElement(element: HTMLElement, saved: SavedElement[], preserveWidth = false): void {
  const width = preserveWidth ? Math.ceil(element.getBoundingClientRect().width) : 0;
  const declarations: Array<[string, string]> = [
    ["height", "auto"],
    ["max-height", "none"],
    ["overflow", "visible"],
    ["overflow-y", "visible"],
  ];
  if (width > 0) {
    // `flex: none` below would otherwise shrink a flex item to its content
    // width; the screenshot must keep the full column it occupies on screen.
    declarations.push(["width", `${width}px`]);
  }
  const parent = element.parentElement;
  const parentStyle = parent ? getComputedStyle(parent) : null;
  if (parentStyle?.display.includes("flex")) {
    declarations.push(["flex", "none"], ["align-self", "flex-start"]);
  }

  const properties: SavedProperty[] = [];
  for (const [name, value] of declarations) {
    properties.push({
      name,
      value: element.style.getPropertyValue(name),
      priority: element.style.getPropertyPriority(name),
    });
    element.style.setProperty(name, value, "important");
  }
  saved.push({
    element,
    properties,
    scrollTop: element.scrollTop,
    scrollLeft: element.scrollLeft,
  });
}

function restore(saved: SavedElement[]): void {
  for (let index = saved.length - 1; index >= 0; index -= 1) {
    const item = saved[index]!;
    for (const property of item.properties) {
      if (property.value) {
        item.element.style.setProperty(property.name, property.value, property.priority);
      } else {
        item.element.style.removeProperty(property.name);
      }
    }
    item.element.scrollTop = item.scrollTop;
    item.element.scrollLeft = item.scrollLeft;
  }
}

async function waitForAssets(target: HTMLElement): Promise<void> {
  if (document.fonts?.ready) {
    await document.fonts.ready.catch(() => undefined);
  }
  const images = Array.from(target.querySelectorAll("img"));
  for (const image of images) {
    image.loading = "eager";
  }
  await Promise.all(
    images.map((image) => (image.decode ? image.decode().catch(() => undefined) : Promise.resolve())),
  );
  await new Promise<void>((resolve) => {
    requestAnimationFrame(() => requestAnimationFrame(() => resolve()));
  });
}

function renderScale(width: number, height: number): number {
  const bySide = MAX_SIDE / Math.max(width, height);
  const byArea = Math.sqrt(MAX_AREA / Math.max(1, width * height));
  const scale = Math.min(2, bySide, byArea);
  if (scale < 0.35) {
    throw new Error("页面太长，单张图片放不下；请先收起部分内容再试");
  }
  return Math.max(0.35, scale);
}

function cssVariable(name: string, fallback: string): string {
  const value = getComputedStyle(document.documentElement).getPropertyValue(name).trim();
  return value || fallback;
}

function roundedRect(
  context: CanvasRenderingContext2D,
  x: number,
  y: number,
  width: number,
  height: number,
  radius: number,
): void {
  context.beginPath();
  if (typeof context.roundRect === "function") {
    context.roundRect(x, y, width, height, radius);
    return;
  }
  const r = Math.min(radius, width / 2, height / 2);
  context.moveTo(x + r, y);
  context.arcTo(x + width, y, x + width, y + height, r);
  context.arcTo(x + width, y + height, x, y + height, r);
  context.arcTo(x, y + height, x, y, r);
  context.arcTo(x, y, x, y, r);
  context.closePath();
}

function slug(text: string): string {
  const cleaned = text.replace(/[\\/:*?"<>|]+/g, "-").replace(/\s+/g, "-").replace(/^-+|-+$/g, "");
  return cleaned || "page";
}

function timestamp(date: Date): string {
  const two = (value: number) => String(value).padStart(2, "0");
  return `${date.getFullYear()}${two(date.getMonth() + 1)}${two(date.getDate())}-${two(date.getHours())}${two(date.getMinutes())}${two(date.getSeconds())}`;
}

/// 把当前页面（或 `data-screenshot-root` 标注的区域）展开成长图。
///
/// 展开滚动容器会触发一次重排，调用方应在生成期间盖上遮罩；
/// `finally` 会把所有被改写的样式和滚动位置还原。
export async function capturePageScreenshot(
  title: string,
  version?: string | null,
): Promise<{ blob: Blob; filename: string }> {
  const target = findTarget();
  if (!target) {
    throw new Error("当前页面没有可截图的区域");
  }

  const saved: SavedElement[] = [];
  const windowScrollY = window.scrollY;
  try {
    expandElement(target, saved, true);
    for (const element of Array.from(target.querySelectorAll<HTMLElement>("*"))) {
      if (clipsVertically(element)) {
        expandElement(element, saved);
      }
    }
    await waitForAssets(target);

    const rect = target.getBoundingClientRect();
    const width = Math.max(1, Math.ceil(target.scrollWidth || rect.width));
    const height = Math.max(1, Math.ceil(target.scrollHeight || rect.height));
    const scale = renderScale(width, height);
    const content = await domToCanvas(target, {
      width,
      height,
      scale,
      backgroundColor: null,
    });

    const outer = document.createElement("canvas");
    outer.width = Math.round((width + OUTER_PADDING * 2) * scale);
    outer.height = Math.round(
      (height + OUTER_PADDING * 2 + FOOTER_GAP + FOOTER_HEIGHT) * scale,
    );
    const context = outer.getContext("2d");
    if (!context) {
      throw new Error("无法创建画布（浏览器拒绝了 2D 上下文）");
    }

    const surface = cssVariable("--monet-surface", "#f6f4f9");
    const accent = cssVariable("--monet-surface-container-high", surface);
    const onSurfaceVariant = cssVariable("--monet-on-surface-variant", "#49454f");
    const gradient = context.createLinearGradient(0, 0, outer.width, outer.height);
    gradient.addColorStop(0, accent);
    gradient.addColorStop(1, surface);
    context.fillStyle = gradient;
    context.fillRect(0, 0, outer.width, outer.height);

    const cardX = OUTER_PADDING * scale;
    const cardY = OUTER_PADDING * scale;
    context.save();
    context.shadowColor = "rgba(0, 0, 0, 0.18)";
    context.shadowBlur = 24 * scale;
    context.shadowOffsetY = 8 * scale;
    roundedRect(context, cardX, cardY, content.width, content.height, CARD_RADIUS * scale);
    context.fillStyle = surface;
    context.fill();
    context.restore();

    context.save();
    roundedRect(context, cardX, cardY, content.width, content.height, CARD_RADIUS * scale);
    context.clip();
    context.drawImage(content, cardX, cardY);
    context.restore();

    const footerCenterY = (OUTER_PADDING + height + FOOTER_GAP + FOOTER_HEIGHT / 2) * scale;
    const fontFamily = getComputedStyle(document.body).fontFamily || "sans-serif";
    context.font = `${12 * scale}px ${fontFamily}`;
    context.fillStyle = onSurfaceVariant;
    context.textBaseline = "middle";
    context.textAlign = "left";
    context.fillText(
      `HDSL-web${version ? ` v${version}` : ""} · ${title}`,
      OUTER_PADDING * scale,
      footerCenterY,
    );
    context.textAlign = "right";
    context.fillText(
      formatDateTime(Date.now()),
      outer.width - OUTER_PADDING * scale,
      footerCenterY,
    );

    const blob = await new Promise<Blob | null>((resolve) => {
      outer.toBlob(resolve, "image/png");
    });
    if (!blob) {
      throw new Error("导出 PNG 失败");
    }
    return {
      blob,
      filename: `hdsl-web-${slug(title)}-${timestamp(new Date())}.png`,
    };
  } finally {
    restore(saved);
    window.scrollTo({ top: windowScrollY });
  }
}

/// 生成、尽量复制到剪贴板，再触发下载；返回给 toast 的一句话。
export async function savePageScreenshot(title: string, version?: string | null): Promise<string> {
  const { blob, filename } = await capturePageScreenshot(title, version);

  let copied = false;
  try {
    if (window.isSecureContext && "ClipboardItem" in window && navigator.clipboard) {
      await navigator.clipboard.write([new ClipboardItem({ "image/png": blob })]);
      copied = true;
    }
  } catch {
    // 剪贴板被拒不影响下载。
  }

  const url = URL.createObjectURL(blob);
  const link = document.createElement("a");
  link.href = url;
  link.download = filename;
  link.click();
  window.setTimeout(() => URL.revokeObjectURL(url), 2_000);

  return copied ? "长图已下载，并复制到剪贴板" : "长图已下载";
}
