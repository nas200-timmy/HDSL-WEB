import type React from "react";

type IconComponent = React.ComponentType<{ size?: number | string; style?: React.CSSProperties }>;

const typesafeIconUrl = new URL("../../assets/providers/typesafe.png", import.meta.url).href;
const TypeSafeIcon: IconComponent = ({ size = 24, style }) => (
  <img
    src={typesafeIconUrl}
    alt="TypeSafe"
    width={size}
    height={size}
    draggable={false}
    style={{ display: "block", width: size, height: size, objectFit: "contain", flexShrink: 0, ...style }}
  />
);

const PANEL_MARKS: Record<string, string> = {
  deepseek: "brand-dsh.svg",
  moonshotai: "brand-kimi.svg",
  "moonshotai-cn": "brand-kimi.svg",
  moonshot: "brand-kimi.svg",
  "kimi-coding": "brand-kimi.svg",
  kimi: "brand-kimi.svg",
  opencode: "brand-opencode.svg",
  "opencode-go": "brand-opencode.svg",
  zai: "brand-zcode.svg",
  "zai-coding-cn": "brand-zcode.svg",
  zhipu: "brand-zcode.svg",
};

function panelMark(file: string): IconComponent {
  const Icon: IconComponent = ({ size = 24, style }) => (
    <span
      aria-hidden="true"
      style={{
        display: "block",
        flex: "none",
        width: size,
        height: size,
        background: "currentColor",
        maskImage: `url(assets-img/${file})`,
        maskSize: "contain",
        maskRepeat: "no-repeat",
        maskPosition: "center",
        WebkitMaskImage: `url(assets-img/${file})`,
        WebkitMaskSize: "contain",
        WebkitMaskRepeat: "no-repeat",
        WebkitMaskPosition: "center",
        ...style,
      }}
    />
  );
  return Icon;
}

const svgIcon = (path: string): IconComponent => {
  const Icon: IconComponent = ({ size = 24, style }) => (
    <svg
      aria-hidden="true"
      width={size}
      height={size}
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth={1.8}
      strokeLinecap="round"
      strokeLinejoin="round"
      style={{ display: "block", flexShrink: 0, ...style }}
    >
      <path d={path} />
    </svg>
  );
  return Icon;
};

const MONO_ICONS: Record<string, IconComponent> = {
  openai: svgIcon("M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18Zm0 4v10m-4.3-7.5 8.6 5m0-5-8.6 5"),
  "openai-codex": svgIcon("M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18Zm0 4v10m-4.3-7.5 8.6 5m0-5-8.6 5"),
  anthropic: svgIcon("M5 19 12 4l7 15M8.5 13.5h7"),
  google: svgIcon("M12 3v18M3 12h18M5.6 5.6l12.8 12.8M18.4 5.6 5.6 18.4"),
  "google-vertex": svgIcon("M12 3v18M3 12h18M5.6 5.6l12.8 12.8M18.4 5.6 5.6 18.4"),
  xai: svgIcon("M4 4l16 16M20 4L4 20M12 12l6-8"),
  grok: svgIcon("M4 4l16 16M20 4L4 20M12 12l6-8"),
  openrouter: svgIcon("M4 7h11a5 5 0 0 1 0 10H4m4-14L4 7l4 4m8 2 4 4-4 4"),
  mistral: svgIcon("M4 19V5h4v14m4 0V5h4v14m4 0V5h1v14"),
  qwen: svgIcon("M12 3l8 4.5v9L12 21l-8-4.5v-9L12 3Zm0 5v8m-3-4h6"),
  minimax: svgIcon("M4 19V5l8 9 8-9v14"),
  "minimax-cn": svgIcon("M4 19V5l8 9 8-9v14"),
  cloudflare: svgIcon("M6 18h11a4 4 0 0 0 .6-7.95A6 6 0 0 0 6.2 8.6 4.7 4.7 0 0 0 6 18Z"),
  "cloudflare-ai-gateway": svgIcon("M6 18h11a4 4 0 0 0 .6-7.95A6 6 0 0 0 6.2 8.6 4.7 4.7 0 0 0 6 18Z"),
  "cloudflare-workers-ai": svgIcon("M6 18h11a4 4 0 0 0 .6-7.95A6 6 0 0 0 6.2 8.6 4.7 4.7 0 0 0 6 18Z"),
  "github-copilot": svgIcon("M4 13a8 8 0 0 1 16 0v5l-4-2H8l-4 2v-5Zm4-1h.01M16 12h.01"),
  "amazon-bedrock": svgIcon("M4 7l8-4 8 4-8 4-8-4Zm0 5 8 4 8-4m-16 5 8 4 8-4"),
  azure: svgIcon("M4 18 10 4h5l-3 7h6L8 20l2-2H4Z"),
  "azure-openai-responses": svgIcon("M4 18 10 4h5l-3 7h6L8 20l2-2H4Z"),
  nvidia: svgIcon("M3 12c3-5 15-5 18 0-3 5-15 5-18 0Zm6 0a3 3 0 1 0 6 0 3 3 0 0 0-6 0Z"),
  huggingface: svgIcon("M6 11V8a2 2 0 0 1 4 0v3m4 0V8a2 2 0 0 1 4 0v5a6 6 0 0 1-12 0v-2"),
  cohere: svgIcon("M5 7h9a5 5 0 0 1 0 10H5V7Zm5 10v4"),
  perplexity: svgIcon("M12 3v18M5 7l7 5 7-5M5 17l7-5 7 5"),
  fireworks: svgIcon("M12 3v6m0 6v6M3 12h6m6 0h6M5.6 5.6l4.2 4.2m4.4 4.4 4.2 4.2m0-12.8-4.2 4.2m-4.4 4.4-4.2 4.2"),
  cerebras: svgIcon("M7 7h10v10H7zM4 10h3m10 0h3M4 14h3m10 0h3M10 4v3m4-3v3M10 17v3m4-3v3"),
  groq: svgIcon("M12 3a9 9 0 1 0 9 9h-9V3Z"),
  "vercel-ai-gateway": svgIcon("M12 4 22 20H2L12 4Z"),
  xiaomi: svgIcon("M4 18V6h9a5 5 0 0 1 0 10H8m8-10v12"),
  "xiaomi-token-plan-ams": svgIcon("M4 18V6h9a5 5 0 0 1 0 10H8m8-10v12"),
  "xiaomi-token-plan-cn": svgIcon("M4 18V6h9a5 5 0 0 1 0 10H8m8-10v12"),
  "xiaomi-token-plan-sgp": svgIcon("M4 18V6h9a5 5 0 0 1 0 10H8m8-10v12"),
  "ant-ling": svgIcon("M12 3a9 9 0 1 0 9 9M8 12h8m-4-4v8"),
  together: svgIcon("M8 12a4 4 0 1 0 0 .01M16 12a4 4 0 1 0 0 .01M12 8v8"),
};

for (const [id, file] of Object.entries(PANEL_MARKS)) {
  MONO_ICONS[id] = panelMark(file);
}

const COLOR_ICONS: Record<string, IconComponent> = {
  typesafe: TypeSafeIcon,
};

export function ProviderIcon({ id, size }: { id: string; size: number }) {
  const colorIcon = COLOR_ICONS[id];
  if (colorIcon) {
    const Icon = colorIcon;
    return <Icon size={size} />;
  }
  const Icon = MONO_ICONS[id];
  if (Icon) {
    return <Icon size={size} style={{ color: "var(--text-muted)" }} />;
  }
  const label =
    id
      .split(/[-_]/)
      .filter(Boolean)
      .slice(0, 2)
      .map((part) => part[0])
      .join("")
      .toUpperCase() || "?";
  return (
    <span
      aria-hidden="true"
      style={{
        width: size,
        height: size,
        border: "1px solid var(--border)",
        borderRadius: 4,
        color: "var(--text-dim)",
        display: "inline-flex",
        alignItems: "center",
        justifyContent: "center",
        flexShrink: 0,
        fontSize: Math.max(8, Math.floor(size * 0.42)),
        fontWeight: 700,
        lineHeight: 1,
      }}
    >
      {label}
    </span>
  );
}
