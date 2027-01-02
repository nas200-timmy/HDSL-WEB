import { useEffect, useMemo, type CSSProperties } from "react";
import { useThemeMode } from "../theme";
import { refreshWallpapers, useWallpaperUrl } from "../wallpaper";
import { buildMinimaxTokens, useMinimaxAppearance, type MinimaxAppearance } from "./appearance";

export interface MinimaxThemeStyle {
  rootStyle: CSSProperties;
  isDark: boolean;
  appearance: MinimaxAppearance;
  wallpaperActive: boolean;
  classes: string;
}

/**
 * MiniMax 工作台自己的主题计算：官方设计 token + 独立外观偏好（壁纸特色），
 * 不引用 Rescue 外观，也不引用面板 Monet 种子色。
 */
export function useMinimaxTheme(): MinimaxThemeStyle {
  const appearance = useMinimaxAppearance();
  const panelThemeMode = useThemeMode();
  const panelWallpaperUrl = useWallpaperUrl();

  useEffect(() => {
    if (appearance.wallpaper) void refreshWallpapers();
  }, [appearance.wallpaper]);

  return useMemo(() => {
    const resolvedPanelDark = typeof document !== "undefined" && document.documentElement.dataset.theme === "dark";
    const isDark = appearance.mode === "system" ? resolvedPanelDark : appearance.mode === "dark";
    const tokens = buildMinimaxTokens(appearance, isDark, panelWallpaperUrl);
    const rootStyle: CSSProperties = {
      ...(tokens.vars as CSSProperties),
      ...(tokens.wallpaperActive && panelWallpaperUrl ? { backgroundImage: `url(${panelWallpaperUrl})` } : {}),
    } as CSSProperties;
    return {
      rootStyle,
      isDark: tokens.isDark,
      appearance,
      wallpaperActive: tokens.wallpaperActive,
      classes: ["mm-root", tokens.isDark ? "mm-dark" : "mm-light", tokens.wallpaperActive ? "mm-wallpaper-on" : ""].filter(Boolean).join(" "),
    };
  }, [appearance, panelThemeMode, panelWallpaperUrl]);
}
