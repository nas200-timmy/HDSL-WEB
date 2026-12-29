import { useSyncExternalStore } from "react";

/*
 * Rescue 工作台外观偏好（存 localStorage，仅当前浏览器设备生效，与壁纸库一致）。
 * 默认项严格等于「当前原版外观」：RESCUE_SEED 靛蓝 + 跟随面板深浅色 + 无壁纸 + 无磨砂，
 * 任何时候点「恢复默认外观」都能一键回到原样。
 */

export type RescuePaletteId =
  | "default"
  | "panel"
  | "deep-sea"
  | "pine"
  | "amber"
  | "graphite"
  | "custom"
  | "rose"
  | "paper"
  | "oled";

export type RescueModePref = "panel" | "light" | "dark";

export interface RescueAppearance {
  palette: RescuePaletteId;
  /** 自定义种子色（palette 为 "custom" 时生效），格式 #RRGGBB。 */
  customSeed?: string;
  mode: RescueModePref;
  /** 对话区显示壁纸（只跟随面板当前壁纸，不提供 Rescue 独立壁纸库）。 */
  wallpaper: boolean;
  /** 壁纸可见浓度 5~100（数值越大壁纸越明显、蒙版越薄），仅在 wallpaper=true 时生效。 */
  wallpaperOpacity: number;
  /** 聊天区域大卡底色填充浓度百分比 40~100（100 严格等于当前默认填充效果，40 为当前浓度的 0.4 倍）。 */
  chatBgOpacity: number;
  /** 大卡背景磨砂模糊半径 0~20px（0 为无高斯模糊、壁纸原图清晰透出）。 */
  wallpaperBlur: number;
  /** 文字气泡衬底浓度 50~100%（大卡很透时也能保证文字底下的衬底浓实清晰）。 */
  bubbleOpacity: number;
  /** 气泡磨砂半透明开关（默认关）。 */
  frost: boolean;
}

export const DEFAULT_RESCUE_APPEARANCE: RescueAppearance = {
  palette: "panel",
  mode: "panel",
  wallpaper: true,
  wallpaperOpacity: 20,
  chatBgOpacity: 100,
  wallpaperBlur: 0,
  bubbleOpacity: 92,
  frost: false,
};

export interface PalettePresetMeta {
  id: RescuePaletteId;
  name: string;
  desc: string;
  seed: string; // "panel" 时表示动态读取面板种子
  swatch: [string, string, string];
  oled?: boolean;
}

export const RESCUE_PALETTE_PRESETS: PalettePresetMeta[] = [
  { id: "panel", name: "跟随面板", desc: "直接使用面板当前主题种子色", seed: "panel", swatch: ["#4352A5", "#E8EAF6", "#5C6BC0"] },
  { id: "default", name: "经典靛蓝", desc: "面板默认靛蓝种子 #5C6BC0", seed: "#5C6BC0", swatch: ["#4352A5", "#E8EAF6", "#5C6BC0"] },
  { id: "deep-sea", name: "深海蓝", desc: "深蓝种子 #1565C0", seed: "#1565C0", swatch: ["#1565C0", "#D6EAFF", "#0D47A1"] },
  { id: "pine", name: "松林绿", desc: "墨绿种子 #1E7D5B", seed: "#1E7D5B", swatch: ["#1E7D5B", "#D6F2E6", "#145C43"] },
  { id: "amber", name: "暖棕琥珀", desc: "暖棕种子 #A86414", seed: "#A86414", swatch: ["#A86414", "#FBEAD3", "#7A4708"] },
  { id: "graphite", name: "石墨灰", desc: "低饱和灰蓝种子 #5A6472", seed: "#5A6472", swatch: ["#5A6472", "#E2E6EC", "#38404B"] },
];

const STORAGE_KEY = "rescue.appearance.v2";

export function clampWallpaperOpacity(v: number): number {
  if (!Number.isFinite(v)) return DEFAULT_RESCUE_APPEARANCE.wallpaperOpacity;
  return Math.max(5, Math.min(100, Math.round(v)));
}

export function clampChatBgOpacity(v: number): number {
  if (!Number.isFinite(v)) return DEFAULT_RESCUE_APPEARANCE.chatBgOpacity;
  return Math.max(40, Math.min(100, Math.round(v)));
}

export function clampWallpaperBlur(v: number): number {
  if (!Number.isFinite(v)) return DEFAULT_RESCUE_APPEARANCE.wallpaperBlur;
  return Math.max(0, Math.min(20, Math.round(v)));
}

export function clampBubbleOpacity(v: number): number {
  if (!Number.isFinite(v)) return DEFAULT_RESCUE_APPEARANCE.bubbleOpacity;
  return Math.max(50, Math.min(100, Math.round(v)));
}

export function normalizeAppearance(raw: unknown): RescueAppearance {
  const o = (raw && typeof raw === "object" ? raw : {}) as Partial<RescueAppearance>;
  const presetIds = RESCUE_PALETTE_PRESETS.map((p) => p.id) as string[];
  // "custom" 不在预设数组里（由 CustomSeedRow 单独渲染），必须显式放行，否则会被重置回 panel。
  const palette = typeof o.palette === "string" && (o.palette === "custom" || presetIds.includes(o.palette))
    ? o.palette as RescuePaletteId
    : DEFAULT_RESCUE_APPEARANCE.palette;
  const customSeed = typeof o.customSeed === "string" && /^#[0-9A-Fa-f]{6}$/.test(o.customSeed.trim())
    ? o.customSeed.trim().toUpperCase() : "#0B57D0";
  const mode = o.mode === "light" || o.mode === "dark" ? o.mode : "panel";
  const wallpaper = typeof o.wallpaper === "boolean" ? o.wallpaper : false;
  const frost = typeof o.frost === "boolean" ? o.frost : false;
  const wallpaperOpacity = clampWallpaperOpacity(typeof o.wallpaperOpacity === "number"
    ? o.wallpaperOpacity : DEFAULT_RESCUE_APPEARANCE.wallpaperOpacity);
  const chatBgOpacity = clampChatBgOpacity(typeof o.chatBgOpacity === "number"
    ? o.chatBgOpacity : DEFAULT_RESCUE_APPEARANCE.chatBgOpacity);
  const wallpaperBlur = clampWallpaperBlur(typeof o.wallpaperBlur === "number"
    ? o.wallpaperBlur : DEFAULT_RESCUE_APPEARANCE.wallpaperBlur);
  const bubbleOpacity = clampBubbleOpacity(typeof o.bubbleOpacity === "number"
    ? o.bubbleOpacity : DEFAULT_RESCUE_APPEARANCE.bubbleOpacity);
  return { palette, customSeed, mode, wallpaper, wallpaperOpacity, chatBgOpacity, wallpaperBlur, bubbleOpacity, frost };
}

export function loadAppearance(): RescueAppearance {
  try {
    const raw = globalThis.localStorage?.getItem(STORAGE_KEY);
    if (!raw) return { ...DEFAULT_RESCUE_APPEARANCE };
    return normalizeAppearance(JSON.parse(raw));
  } catch {
    return { ...DEFAULT_RESCUE_APPEARANCE };
  }
}

export function persistAppearance(value: RescueAppearance): void {
  try {
    globalThis.localStorage?.setItem(STORAGE_KEY, JSON.stringify(value));
  } catch {
    // 隐私模式/配额满：内存状态仍然生效，刷新后回默认即可
  }
}

const listeners = new Set<() => void>();
let current = loadAppearance();

function emit() { for (const l of [...listeners]) l(); }
function subscribe(l: () => void) { listeners.add(l); return () => { listeners.delete(l); }; }
function getSnapshot() { return current; }

export function updateAppearance(patch: Partial<RescueAppearance>): void {
  // customSeed is optional in stored data; preserve if not explicitly patched
  current = normalizeAppearance({ ...current, ...patch, customSeed: patch.customSeed !== undefined ? patch.customSeed : current.customSeed });
  persistAppearance(current);
  emit();
}

export function resetAppearance(): void {
  current = { ...DEFAULT_RESCUE_APPEARANCE };
  persistAppearance(current);
  emit();
}

export function useRescueAppearance(): RescueAppearance {
  return useSyncExternalStore(subscribe, getSnapshot);
}

/** 纯函数：#RRGGBB + alpha → rgba(r,g,b,a)（不依赖 color-mix，Chrome 109 安全）。 */
export function hexToRgba(hex: string, alpha: number): string {
  const m = /^#([0-9a-f]{6})$/i.exec(hex.trim());
  if (!m) return hex;
  const n = parseInt(m[1], 16);
  const r = (n >> 16) & 255;
  const g = (n >> 8) & 255;
  const b = n & 255;
  return `rgba(${r},${g},${b},${Math.max(0, Math.min(1, alpha)).toFixed(3)})`;
}

export function presetById(id: RescuePaletteId, customSeed?: string): PalettePresetMeta {
  if (id === "custom") {
    const hex = customSeed && /^#[0-9A-Fa-f]{6}$/.test(customSeed) ? customSeed : "#0B57D0";
    return { id: "custom", name: "自定义种子色", desc: "使用你选取的自定义颜色", seed: hex, swatch: [hex, "#E8EAF6", hex] };
  }
  return RESCUE_PALETTE_PRESETS.find((p) => p.id === id) ?? RESCUE_PALETTE_PRESETS[0];
}

export interface ResolvedRescueStyle {
  vars: Record<string, string>;
  isDark: boolean;
  bubbleBg?: string;
  userBubbleBg?: string;
  scrimBg?: string;
  thinkBg?: string;
  toolBg?: string;
}


/** WCAG 相对亮度（0~1）。 */
function relativeLuminance(hex: string): number | null {
  const m = /^#([0-9a-f]{6})$/i.exec((hex || "").trim());
  if (!m) return null;
  const n = parseInt(m[1], 16);
  const c = [(n >> 16) & 255, (n >> 8) & 255, n & 255].map((v) => {
    const s = v / 255;
    return s <= 0.03928 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4);
  });
  return 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2];
}

function contrastRatio(a: string, b: string): number {
  const la = relativeLuminance(a);
  const lb = relativeLuminance(b);
  if (la === null || lb === null) return 21;
  return (Math.max(la, lb) + 0.05) / (Math.min(la, lb) + 0.05);
}

/** 保证前景与背景对比度达标：深底强制白字、浅底强制深字，不再出现蓝底黑字/黑图标。 */
export function ensureContrastVars(vars: Record<string, string>): void {
  const pairs: [string, string][] = [
    ["--monet-primary", "--monet-on-primary"],
    ["--monet-primary-container", "--monet-on-primary-container"],
    ["--monet-secondary", "--monet-on-secondary"],
    ["--monet-secondary-container", "--monet-on-secondary-container"],
    ["--monet-error", "--monet-on-error"],
    ["--monet-surface", "--monet-on-surface"],
  ];
  for (const [bgKey, fgKey] of pairs) {
    const bg = vars[bgKey];
    const fg = vars[fgKey];
    if (!bg) continue;
    const bgLum = relativeLuminance(bg);
    if (bgLum === null) continue;
    if (contrastRatio(bg, fg || "") >= 4.5) continue;
    // Prefer white on dark background, near-black on light background.
    vars[fgKey] = bgLum < 0.35 ? "#FFFFFF" : "#121318";
  }
}

/** 给定已解析的调色板变量与当前模式/壁纸参数，叠加 OLED 纯黑覆盖与气泡/蒙版 rgba 色值。 */
export function decorateResolvedVars(
  a: RescueAppearance,
  isDark: boolean,
  baseVars: Record<string, string>,
): ResolvedRescueStyle {
  const meta = presetById(a.palette, a.customSeed);
  const vars: Record<string, string> = { ...baseVars };
  if (meta.oled && isDark) {
    // OLED 纯黑：背景层纯黑、前景纯白高对比，保留主题色 accent 不刺眼。
    vars["--monet-surface"] = "#000000";
    vars["--monet-background"] = "#000000";
    vars["--monet-surface-container-lowest"] = "#050505";
    vars["--monet-surface-container-low"] = "#0B0B10";
    vars["--monet-surface-container"] = "#121218";
    vars["--monet-surface-container-high"] = "#1B1B24";
    vars["--monet-surface-container-highest"] = "#262633";
    vars["--monet-on-surface"] = "#F5F5FA";
    vars["--monet-outline-variant"] = "#3A3A52";
  } else if (a.palette === "paper") {
    // 纸质护眼：浅色米白羊皮纸+暖墨字；深色暖炭纸（夜读灯色，不走冷蓝黑）。
    if (!isDark) {
      Object.assign(vars, {
        "--monet-surface": "#F4F1EA",
        "--monet-background": "#F4F1EA",
        "--monet-surface-container-lowest": "#FCFBF7",
        "--monet-surface-container-low": "#F9F6F0",
        "--monet-surface-container": "#F1EDE4",
        "--monet-surface-container-high": "#EAE5DA",
        "--monet-surface-container-highest": "#E2DCCD",
        "--monet-on-surface": "#2D2A26",
        "--monet-on-background": "#2D2A26",
        "--monet-on-surface-variant": "#6B645A",
        "--monet-outline-variant": "#DED7C9",
        "--monet-outline": "#BDB3A0",
        "--monet-primary": "#8C5B3F",
        "--monet-on-primary": "#FFFFFF",
        "--monet-primary-container": "#EFE3D2",
        "--monet-on-primary-container": "#3B2A1E",
      });
    } else {
      Object.assign(vars, {
        "--monet-surface": "#24211C",
        "--monet-background": "#24211C",
        "--monet-surface-container-lowest": "#2C2923",
        "--monet-surface-container-low": "#312E27",
        "--monet-surface-container": "#38352D",
        "--monet-surface-container-high": "#423E35",
        "--monet-surface-container-highest": "#4D493F",
        "--monet-on-surface": "#E8E2D6",
        "--monet-on-background": "#E8E2D6",
        "--monet-on-surface-variant": "#B0A797",
        "--monet-outline-variant": "#3F3B32",
        "--monet-outline": "#6E6658",
        "--monet-primary": "#D4A373",
        "--monet-on-primary": "#2B1D0E",
        "--monet-primary-container": "#4A3A28",
        "--monet-on-primary-container": "#F3E3CE",
      });
    }
  }
  ensureContrastVars(vars);
  const surfaceHex = vars["--monet-surface"] || (isDark ? "#121318" : "#F7F8FC");
  const bubbleBase = vars["--monet-surface-container-lowest"] || surfaceHex;
  const userBase = vars["--monet-primary-container"] || vars["--monet-primary"] || "#DCE0F5";
  // 思考过程用与气泡略有区分、但低饱和柔和的表面高阶底色；有壁纸时提高不透明度保证可读。
  const thinkBase = vars["--monet-surface-container-high"] || bubbleBase;
  // 气泡衬底浓度由 bubbleOpacity 独立控制：大卡再透，文字底下仍有可靠衬底，壁纸在气泡周围原样透出。
  const bAlpha = Math.max(0.5, Math.min(1, a.bubbleOpacity / 100));
  const solidSurface = a.wallpaper || a.frost;
  return {
    vars,
    isDark,
    bubbleBg: solidSurface ? hexToRgba(bubbleBase, bAlpha) : bubbleBase,
    userBubbleBg: solidSurface ? hexToRgba(userBase, bAlpha) : userBase,
    scrimBg: hexToRgba(surfaceHex, 1 - a.wallpaperOpacity / 100),
    thinkBg: a.wallpaper ? hexToRgba(thinkBase, Math.max(0.78, bAlpha)) : vars["--monet-surface-container-low"] || thinkBase,
    toolBg: a.wallpaper ? hexToRgba(bubbleBase, Math.max(0.82, bAlpha)) : bubbleBase,
  };
}
