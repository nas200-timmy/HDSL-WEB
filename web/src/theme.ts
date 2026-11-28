// ---------------------------------------------------------------------------
// Material You theme. The light palette is the authoritative copy of the
// desktop launcher's blue.css (docs/ui-spec.md §7); the dark palette is
// generated at runtime from the same #5C6BC0 seed (ColorStyle FIDELITY).
// ---------------------------------------------------------------------------

import {
  DynamicScheme,
  Hct,
  MaterialDynamicColors,
  TonalPalette,
} from "@material/material-color-utilities";

const SEED = 0x5c6bc0;

export type ThemeMode = "auto" | "light" | "dark";
const STORAGE_KEY = "hdsl.theme";

function hex(value: number): string {
  // material-color-utilities returns ARGB (alpha in the top byte); CSS expects
  // #RRGGBB, so strip the alpha — otherwise FF ends up read as the red channel.
  return "#" + (value & 0xffffff).toString(16).padStart(6, "0").toUpperCase();
}

const VARS: Record<string, (colors: typeof MaterialDynamicColors) => { getArgb(scheme: DynamicScheme): number }> = {
  primary: (c) => c.primary,
  "on-primary": (c) => c.onPrimary,
  "primary-container": (c) => c.primaryContainer,
  "on-primary-container": (c) => c.onPrimaryContainer,
  secondary: (c) => c.secondary,
  "on-secondary": (c) => c.onSecondary,
  "secondary-container": (c) => c.secondaryContainer,
  "on-secondary-container": (c) => c.onSecondaryContainer,
  tertiary: (c) => c.tertiary,
  "on-tertiary": (c) => c.onTertiary,
  "tertiary-container": (c) => c.tertiaryContainer,
  "on-tertiary-container": (c) => c.onTertiaryContainer,
  error: (c) => c.error,
  "on-error": (c) => c.onError,
  "error-container": (c) => c.errorContainer,
  "on-error-container": (c) => c.onErrorContainer,
  surface: (c) => c.surface,
  "on-surface": (c) => c.onSurface,
  "surface-variant": (c) => c.surfaceVariant,
  "on-surface-variant": (c) => c.onSurfaceVariant,
  "surface-container-lowest": (c) => c.surfaceContainerLowest,
  "surface-container-low": (c) => c.surfaceContainerLow,
  "surface-container": (c) => c.surfaceContainer,
  "surface-container-high": (c) => c.surfaceContainerHigh,
  "surface-container-highest": (c) => c.surfaceContainerHighest,
  outline: (c) => c.outline,
  "outline-variant": (c) => c.outlineVariant,
  "inverse-surface": (c) => c.inverseSurface,
  "inverse-on-surface": (c) => c.inverseOnSurface,
};

// The desktop launcher pins primary-container to the seed color rather than
// the tonal default, so the title bar keeps the HDSL identity color.
function overrides(scheme: DynamicScheme): Record<string, number> {
  const container = TonalPalette.fromHct(Hct.fromInt(SEED));
  return {
    "primary-container": scheme.isDark ? container.getHct(30).toInt() : SEED,
    "on-primary-container": scheme.isDark
      ? container.getHct(90).toInt()
      : 0xf8f6ff,
  };
}

export function applyTheme(mode: ThemeMode): void {
  const dark =
    mode === "dark" ||
    (mode === "auto" && window.matchMedia("(prefers-color-scheme: dark)").matches);
  document.documentElement.dataset.theme = dark ? "dark" : "light";
  if (!dark) {
    document.documentElement.style.removeProperty("color-scheme");
    document.documentElement.style.colorScheme = "light";
    return; // the light palette is static CSS
  }
  const scheme = new DynamicScheme({
    sourceColorHct: Hct.fromInt(SEED),
    variant: 5, // FIDELITY
    isDark: true,
    contrastLevel: 0,
    specVersion: "2025",
    platform: "web",
  } as unknown as ConstructorParameters<typeof DynamicScheme>[0]);
  const root = document.documentElement.style;
  const fixed = overrides(scheme);
  for (const [name, pick] of Object.entries(VARS)) {
    const argb = name in fixed ? fixed[name] : pick(MaterialDynamicColors).getArgb(scheme);
    root.setProperty(`--monet-${name}`, hex(argb));
  }
  root.colorScheme = "dark";
}

export function currentMode(): ThemeMode {
  const saved = localStorage.getItem(STORAGE_KEY);
  return saved === "light" || saved === "dark" || saved === "auto" ? saved : "auto";
}

export function setMode(mode: ThemeMode): void {
  localStorage.setItem(STORAGE_KEY, mode);
  applyTheme(mode);
}

export function initTheme(): void {
  applyTheme(currentMode());
  window
    .matchMedia("(prefers-color-scheme: dark)")
    .addEventListener("change", () => {
      if (currentMode() === "auto") applyTheme("auto");
    });
}
