import { useSyncExternalStore } from "react";

/**
 * MiniMax 工作台独立外观偏好（localStorage key: minimax.appearance.v1）。
 *
 * 与 Rescue / 面板 Monet 主题完全解耦：默认采用浅色产品风设计 token
 * （浅色白底灰侧栏 + 近黑主按钮 + #0094fc 强调蓝；暗色 #171717 + 白主按钮）。
 * 壁纸、模糊、表面透明度与强调色作为本工作台自己的特色设置保留。
 */
export interface MinimaxAppearance {
  mode: "system" | "light" | "dark";
  /** 强调色 hex，默认官方蓝 #0094FC。 */
  accent: string;
  wallpaper: boolean;
  /** 壁纸可见度 5~80（越大壁纸越清晰）。 */
  wallpaperOpacity: number;
  /** 磨砂表面不透明度 55~100（有壁纸时生效）。 */
  surfaceOpacity: number;
  /** 背景磨砂模糊半径 0~24px（有壁纸时生效）。 */
  wallpaperBlur: number;
}

export const DEFAULT_MINIMAX_APPEARANCE: MinimaxAppearance = {
  mode: "light",
  accent: "#0094FC",
  wallpaper: false,
  wallpaperOpacity: 36,
  surfaceOpacity: 78,
  wallpaperBlur: 14,
};

export const MINIMAX_ACCENT_PRESETS: { id: string; label: string; value: string }[] = [
  { id: "blue", label: "官方蓝", value: "#0094FC" },
  { id: "cyan", label: "品牌青", value: "#008E94" },
  { id: "indigo", label: "靛蓝", value: "#3B5BFD" },
];

const STORAGE_KEY = "minimax.appearance.v1";

function clampInt(v: unknown, min: number, max: number, fallback: number): number {
  if (typeof v !== "number" || !Number.isFinite(v)) return fallback;
  return Math.max(min, Math.min(max, Math.round(v)));
}

export function normalizeMinimaxAppearance(raw: unknown): MinimaxAppearance {
  const o = (raw && typeof raw === "object" ? raw : {}) as Record<string, unknown>;
  const mode = o.mode === "light" || o.mode === "dark" || o.mode === "system" ? o.mode : "light";
  const accentRaw = typeof o.accent === "string" ? o.accent.trim() : "";
  const accent = /^#[0-9a-fA-F]{6}$/.test(accentRaw) ? accentRaw.toUpperCase() : DEFAULT_MINIMAX_APPEARANCE.accent;
  return {
    mode,
    accent,
    wallpaper: typeof o.wallpaper === "boolean" ? o.wallpaper : DEFAULT_MINIMAX_APPEARANCE.wallpaper,
    wallpaperOpacity: clampInt(o.wallpaperOpacity, 5, 80, DEFAULT_MINIMAX_APPEARANCE.wallpaperOpacity),
    surfaceOpacity: clampInt(o.surfaceOpacity, 55, 100, DEFAULT_MINIMAX_APPEARANCE.surfaceOpacity),
    wallpaperBlur: clampInt(o.wallpaperBlur, 0, 24, DEFAULT_MINIMAX_APPEARANCE.wallpaperBlur),
  };
}

export function hexToRgba(hex: string, alpha: number): string {
  const m = /^#([0-9a-f]{6})$/i.exec(hex.trim());
  if (!m) return hex;
  const n = parseInt(m[1], 16);
  const r = (n >> 16) & 255;
  const g = (n >> 8) & 255;
  const b = n & 255;
  const a = Math.max(0, Math.min(1, alpha)).toFixed(3);
  return `rgba(${r},${g},${b},${a})`;
}

function load(): MinimaxAppearance {
  try {
    const raw = globalThis.localStorage?.getItem(STORAGE_KEY);
    if (!raw) return { ...DEFAULT_MINIMAX_APPEARANCE };
    return normalizeMinimaxAppearance(JSON.parse(raw));
  } catch {
    return { ...DEFAULT_MINIMAX_APPEARANCE };
  }
}

export function persistMinimaxAppearance(value: MinimaxAppearance): void {
  try {
    globalThis.localStorage?.setItem(STORAGE_KEY, JSON.stringify(value));
  } catch {
    // 隐私模式下 localStorage 不可写时仅保留内存状态。
  }
}

let current = load();
const listeners = new Set<() => void>();

function emit() { for (const l of [...listeners]) l(); }

export function updateMinimaxAppearance(patch: Partial<MinimaxAppearance>): void {
  current = normalizeMinimaxAppearance({ ...current, ...patch });
  persistMinimaxAppearance(current);
  emit();
}

export function resetMinimaxAppearance(): void {
  current = { ...DEFAULT_MINIMAX_APPEARANCE };
  persistMinimaxAppearance(current);
  emit();
}

export function useMinimaxAppearance(): MinimaxAppearance {
  return useSyncExternalStore(
    (listener) => { listeners.add(listener); return () => { listeners.delete(listener); }; },
    () => current,
  );
}

export interface MinimaxTokenVars {
  vars: Record<string, string>;
  isDark: boolean;
  wallpaperActive: boolean;
}

/**
 * 官方 MiniMax Code 设计 token（参考官方浅色 .light 与深色 .dark 语义色）。
 * 所有值都是具体颜色字符串，不引用任何面板 --monet-* 变量。
 */
export function buildMinimaxTokens(a: MinimaxAppearance, isDark: boolean, wallpaperUrl: string): MinimaxTokenVars {
  const wallpaperActive = Boolean(a.wallpaper && wallpaperUrl);
  const base = isDark
    ? {
        bg: "#171717",
        bgScrim: "#171717",
        bgSecondary: "#262626",
        bgSidebar: "#171717",
        bgElevated: "#262626",
        bgHover: "rgba(255,255,255,0.05)",
        bgActive: "rgba(255,255,255,0.09)",
        bgSelected: "rgba(255,255,255,0.05)",
        userBubble: "#262626",
        primary: "#FFFFFF",
        onPrimary: "#171717",
        text: "#EDEDED",
        textSecondary: "#949494",
        textTertiary: "#666666",
        border: "rgba(255,255,255,0.09)",
        borderLight: "rgba(255,255,255,0.05)",
        codeInlineBg: "rgba(255,255,255,0.07)",
        danger: "#EF4D3E",
        composerShadow: "0 0 24px rgba(0,0,0,0.36)",
        popoverShadow: "0 8px 28px rgba(0,0,0,0.42)",
        modalShadow: "0 20px 64px rgba(0,0,0,0.55)",
        scrimBase: "#171717",
      }
    : {
        bg: "#FFFFFF",
        bgScrim: "#FAFAFA",
        bgSecondary: "#F5F5F5",
        bgSidebar: "#F5F5F5",
        bgElevated: "#FFFFFF",
        bgHover: "rgba(10,10,10,0.05)",
        bgActive: "rgba(10,10,10,0.09)",
        bgSelected: "rgba(10,10,10,0.05)",
        userBubble: "#F5F5F5",
        primary: "#171717",
        onPrimary: "#FFFFFF",
        text: "#171717",
        textSecondary: "#666666",
        textTertiary: "#949494",
        border: "rgba(10,10,10,0.09)",
        borderLight: "rgba(10,10,10,0.05)",
        codeInlineBg: "rgba(10,10,10,0.05)",
        danger: "#DC3341",
        composerShadow: "0 0 20px rgba(10,10,10,0.08)",
        popoverShadow: "0 6px 24px rgba(10,10,10,0.12)",
        modalShadow: "0 20px 60px rgba(10,10,10,0.2)",
        scrimBase: "#FAFAFA",
      };

  const surfaceAlpha = wallpaperActive ? a.surfaceOpacity / 100 : 1;
  const surfaceHex = isDark ? "#262626" : "#FFFFFF";
  const sidebarHex = isDark ? "#171717" : "#F5F5F5";
  const alphaNum = Math.round(surfaceAlpha * 1000) / 1000;
  const surfaceColor = (hex: string) => (wallpaperActive ? hexToRgba(hex, alphaNum) : hex);

  const vars: Record<string, string> = {
    "--mm-bg": wallpaperActive ? surfaceColor(base.bg) : base.bg,
    "--mm-bg-scrim": base.bgScrim,
    "--mm-bg-secondary": base.bgSecondary,
    "--mm-bg-sidebar": wallpaperActive ? hexToRgba(sidebarHex, alphaNum) : base.bgSidebar,
    "--mm-bg-elevated": wallpaperActive ? hexToRgba(surfaceHex, Math.min(0.96, alphaNum + 0.06)) : base.bgElevated,
    "--mm-bg-solid": base.bg,
    "--mm-popover-bg": base.bgElevated,
    "--mm-bg-hover": base.bgHover,
    "--mm-bg-active": base.bgActive,
    "--mm-bg-selected": base.bgSelected,
    "--mm-user-bubble": wallpaperActive ? hexToRgba(isDark ? "#262626" : "#F5F5F5", Math.min(1, alphaNum + 0.12)) : base.userBubble,
    "--mm-primary": base.primary,
    "--mm-on-primary": base.onPrimary,
    "--mm-text": base.text,
    "--mm-text-secondary": base.textSecondary,
    "--mm-text-tertiary": base.textTertiary,
    "--mm-border": base.border,
    "--mm-border-light": base.borderLight,
    "--mm-code-inline-bg": base.codeInlineBg,
    "--mm-danger": base.danger,
    "--mm-accent": a.accent,
    "--mm-accent-soft": hexToRgba(a.accent, isDark ? 0.2 : 0.1),
    "--mm-surface-blur": wallpaperActive ? `${a.wallpaperBlur}px` : "0px",
    "--mm-composer-shadow": base.composerShadow,
    "--mm-popover-shadow": base.popoverShadow,
    "--mm-modal-shadow": base.modalShadow,
    "--mm-scrim-color": hexToRgba(base.scrimBase, 1 - a.wallpaperOpacity / 100),
  };
  return { vars, isDark, wallpaperActive };
}
