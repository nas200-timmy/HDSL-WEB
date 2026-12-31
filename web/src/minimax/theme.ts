import { useEffect, useMemo, type CSSProperties } from "react";
import { getSeed, monetCssVars, useThemeMode, useThemeSeed } from "../theme";
import { refreshWallpapers, useWallpaperUrl } from "../wallpaper";
import {
  decorateResolvedVars,
  presetById,
  useRescueAppearance,
  type RescueAppearance,
} from "../rescue/rescueAppearance";

export interface MinimaxThemeStyle {
  rootStyle: CSSProperties;
  isDark: boolean;
  appearance: RescueAppearance;
  classes: string;
}

/**
 * 与 Rescue 工作台同一套 Monet 种子色 + 壁纸 + 气泡衬底计算。
 * 外观偏好直接共享 Rescue 的存储（用户在 Rescue 调好的配色/磨砂/壁纸直接生效）。
 */
export function useMinimaxTheme(): MinimaxThemeStyle {
  const appearance = useRescueAppearance();
  const panelThemeMode = useThemeMode();
  const panelThemeSeed = useThemeSeed();
  const panelWallpaperUrl = useWallpaperUrl();

  useEffect(() => {
    if (appearance.wallpaper) void refreshWallpapers();
  }, [appearance.wallpaper]);

  return useMemo(() => {
    const resolvedDark = typeof document !== "undefined" && document.documentElement.dataset.theme === "dark";
    const isDark = appearance.mode === "panel" ? resolvedDark : appearance.mode === "dark";
    const meta = presetById(appearance.palette, appearance.customSeed);
    const seed = appearance.palette === "panel" ? getSeed() || panelThemeSeed : meta.seed;
    const baseVars = monetCssVars(seed, isDark);
    const resolved = decorateResolvedVars(appearance, isDark, baseVars);
    const hasWallpaper = Boolean(appearance.wallpaper && panelWallpaperUrl);
    const rootStyle: CSSProperties = {
      ...(resolved.vars as CSSProperties),
      ...(hasWallpaper ? { backgroundImage: `url(${panelWallpaperUrl})` } : {}),
      "--mm-bubble-bg": resolved.bubbleBg ?? "",
      "--mm-user-bubble-bg": resolved.userBubbleBg ?? "",
      "--mm-scrim": resolved.scrimBg ?? "",
      "--mm-think-bg": resolved.thinkBg ?? "",
      "--mm-tool-bg": resolved.toolBg ?? "",
      "--mm-card-fill-alpha": String(((appearance.chatBgOpacity ?? 100) / 100) * 0.9),
      "--mm-card-blur": `${appearance.wallpaperBlur ?? 0}px`,
    } as CSSProperties;
    const classes = [
      "mm-root",
      "rescue-theme",
      appearance.frost ? "mm-frost-on" : "",
      hasWallpaper ? "mm-wallpaper-on" : "",
    ]
      .filter(Boolean)
      .join(" ");
    return { rootStyle, isDark: resolved.isDark, appearance, classes };
    // panelThemeMode 触发重算以跟随面板明暗切换。
  }, [appearance, panelThemeMode, panelThemeSeed, panelWallpaperUrl]);
}
