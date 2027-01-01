import type { ReactNode, SVGProps } from "react";

export interface MmIconProps {
  size?: number;
  className?: string;
  strokeWidth?: number;
}

function Svg({ size = 16, className, strokeWidth = 1.5, children, ...rest }: MmIconProps & { children: ReactNode } & Omit<SVGProps<SVGSVGElement>, "children">) {
  return (
    <svg
      width={size}
      height={size}
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth={strokeWidth}
      strokeLinecap="round"
      strokeLinejoin="round"
      className={className}
      aria-hidden="true"
      {...rest}
    >
      {children}
    </svg>
  );
}

/** MiniMax 声波品牌标记（细线几何柱）。 */
export function MmLogoIcon({ size = 20, className }: MmIconProps) {
  return (
    <svg width={size} height={size} viewBox="0 0 24 24" fill="none" className={className} aria-hidden="true">
      <rect x="3.2" y="9" width="2.5" height="6" rx="1.25" fill="currentColor" />
      <rect x="7.5" y="5" width="2.5" height="14" rx="1.25" fill="currentColor" />
      <rect x="11.8" y="8" width="2.5" height="8" rx="1.25" fill="currentColor" />
      <rect x="16.1" y="4" width="2.5" height="16" rx="1.25" fill="currentColor" />
      <rect x="20.4" y="10" width="1.6" height="4" rx="0.8" fill="currentColor" opacity="0.55" />
    </svg>
  );
}

export const IconPlus = (p: MmIconProps) => <Svg {...p}><path d="M12 5v14M5 12h14" /></Svg>;
export const IconSearch = (p: MmIconProps) => <Svg {...p}><circle cx="11" cy="11" r="6.8" /><path d="m16 16 4 4" /></Svg>;
export const IconClose = (p: MmIconProps) => <Svg {...p}><path d="m6 6 12 12M18 6 6 18" /></Svg>;
export const IconChevronRight = (p: MmIconProps) => <Svg {...p}><path d="m9 5 7 7-7 7" /></Svg>;
export const IconChevronDown = (p: MmIconProps) => <Svg {...p}><path d="m6 9 6 6 6-6" /></Svg>;
export const IconArrowLeft = (p: MmIconProps) => <Svg {...p}><path d="M19 12H5m6-7-7 7 7 7" /></Svg>;
export const IconArrowUp = (p: MmIconProps) => <Svg {...p}><path d="M12 19V5m-6 6 6-6 6 6" /></Svg>;
export const IconUndo = (p: MmIconProps) => <Svg {...p}><path d="M4 9h11a5 5 0 0 1 0 10H9" /><path d="m8 5-4 4 4 4" /></Svg>;
export const IconDownload = (p: MmIconProps) => <Svg {...p}><path d="M12 4v11m-4.5-4.5L12 15l4.5-4.5M4.5 19.5h15" /></Svg>;

export const IconPanelLeft = (p: MmIconProps) => (
  <Svg {...p}><rect x="3.5" y="4.5" width="17" height="15" rx="2.5" /><path d="M9 4.5v15" /></Svg>
);
export const IconPanelRight = (p: MmIconProps) => (
  <Svg {...p}><rect x="3.5" y="4.5" width="17" height="15" rx="2.5" /><path d="M15 4.5v15" /></Svg>
);
export const IconMore = (p: MmIconProps) => (
  <Svg {...p}><circle cx="5" cy="12" r="0.6" fill="currentColor" /><circle cx="12" cy="12" r="0.6" fill="currentColor" /><circle cx="19" cy="12" r="0.6" fill="currentColor" /></Svg>
);
export const IconPin = (p: MmIconProps) => (
  <Svg {...p}><path d="M9 4h6l-1 5 3 3v1H7v-1l3-3-1-5Z" /><path d="M12 13v7" /></Svg>
);
export const IconArchive = (p: MmIconProps) => (
  <Svg {...p}><rect x="4" y="4" width="16" height="4.5" rx="1.2" /><path d="M5.5 8.5V19a1 1 0 0 0 1 1h11a1 1 0 0 0 1-1V8.5M10 12.5h4" /></Svg>
);
export const IconFork = (p: MmIconProps) => (
  <Svg {...p}><circle cx="7" cy="6" r="2" /><circle cx="17" cy="6" r="2" /><circle cx="7" cy="18" r="2" /><path d="M7 8v8m10-8c0 5-10 3-10 8" /></Svg>
);
export const IconSliders = (p: MmIconProps) => (
  <Svg {...p}><path d="M4 7h9m4 0h3M4 17h3m4 0h9" /><circle cx="15" cy="7" r="2" /><circle cx="9" cy="17" r="2" /></Svg>
);
// 真正的齿轮：八齿外轮廓 + 中心孔。原先的「圆 + 八条放射短线」与 IconSun 几乎一模一样，
// 和主题按钮并排时会被看成两个太阳。
export const IconSettings = (p: MmIconProps) => (
  <Svg {...p}>
    <path d="M10.62 5.24 L10.87 2.77 A9.30 9.30 0 0 1 13.13 2.77 L13.38 5.24 A6.90 6.90 0 0 1 15.81 6.25 L17.73 4.67 A9.30 9.30 0 0 1 19.33 6.27 L17.75 8.19 A6.90 6.90 0 0 1 18.76 10.62 L21.23 10.87 A9.30 9.30 0 0 1 21.23 13.13 L18.76 13.38 A6.90 6.90 0 0 1 17.75 15.81 L19.33 17.73 A9.30 9.30 0 0 1 17.73 19.33 L15.81 17.75 A6.90 6.90 0 0 1 13.38 18.76 L13.13 21.23 A9.30 9.30 0 0 1 10.87 21.23 L10.62 18.76 A6.90 6.90 0 0 1 8.19 17.75 L6.27 19.33 A9.30 9.30 0 0 1 4.67 17.73 L6.25 15.81 A6.90 6.90 0 0 1 5.24 13.38 L2.77 13.13 A9.30 9.30 0 0 1 2.77 10.87 L5.24 10.62 A6.90 6.90 0 0 1 6.25 8.19 L4.67 6.27 A9.30 9.30 0 0 1 6.27 4.67 L8.19 6.25 A6.90 6.90 0 0 1 10.62 5.24 Z" />
    <circle cx="12" cy="12" r="3.1" />
  </Svg>
);
export const IconFolder = (p: MmIconProps) => (
  <Svg {...p}><path d="M3.5 7.5a2 2 0 0 1 2-2h4l2 2h7a2 2 0 0 1 2 2V17a2 2 0 0 1-2 2h-13a2 2 0 0 1-2-2V7.5Z" /></Svg>
);
export const IconList = (p: MmIconProps) => (
  <Svg {...p}><path d="M8.5 6.5H20M8.5 12H20M8.5 17.5H20" /><circle cx="4.5" cy="6.5" r="0.7" fill="currentColor" /><circle cx="4.5" cy="12" r="0.7" fill="currentColor" /><circle cx="4.5" cy="17.5" r="0.7" fill="currentColor" /></Svg>
);
export const IconSparkle = (p: MmIconProps) => (
  <Svg {...p}><path d="M12 3.5c.6 4.6 3.9 7.9 8.5 8.5-4.6.6-7.9 3.9-8.5 8.5-.6-4.6-3.9-7.9-8.5-8.5 4.6-.6 7.9-3.9 8.5-8.5Z" /></Svg>
);
export const IconCopy = (p: MmIconProps) => (
  <Svg {...p}><rect x="9" y="9" width="11" height="11" rx="2" /><path d="M6 15H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h8a2 2 0 0 1 2 2v1" /></Svg>
);
export const IconCheck = (p: MmIconProps) => <Svg {...p}><path d="m5 12.5 4.5 4.5L19 7.5" /></Svg>;
export const IconTerminal = (p: MmIconProps) => (
  <Svg {...p}><rect x="3" y="4.5" width="18" height="15" rx="2.5" /><path d="m7 9.5 3 2.5-3 2.5m5.5 0H17" /></Svg>
);
export const IconStopSquare = ({ size = 14, className }: MmIconProps) => (
  <svg width={size} height={size} viewBox="0 0 24 24" fill="currentColor" className={className} aria-hidden="true">
    <rect x="6" y="6" width="12" height="12" rx="2" />
  </svg>
);
export const IconImage = (p: MmIconProps) => (
  <Svg {...p}><rect x="3.5" y="4.5" width="17" height="15" rx="2.5" /><circle cx="9" cy="9.5" r="1.5" /><path d="m4 17 5-4.5 3.5 3 3-2.5 4.5 4" /></Svg>
);
export const IconGlobe = (p: MmIconProps) => (
  <Svg {...p}><circle cx="12" cy="12" r="8.5" /><path d="M3.5 12h17M12 3.5c2.3 2.3 3.4 5.2 3.4 8.5s-1.1 6.2-3.4 8.5c-2.3-2.3-3.4-5.2-3.4-8.5S9.7 5.8 12 3.5Z" /></Svg>
);
export const IconFile = (p: MmIconProps) => (
  <Svg {...p}><path d="M13.5 3.5H7a2 2 0 0 0-2 2v13a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2V9l-5.5-5.5Z" /><path d="M13.5 3.5V9H19" /></Svg>
);
export const IconEdit = (p: MmIconProps) => (
  <Svg {...p}><path d="M16.5 4a2.1 2.1 0 0 1 3 3L8 18.5l-4.2 1.2L5 15.5 16.5 4Z" /></Svg>
);
export const IconWrench = (p: MmIconProps) => (
  <Svg {...p}><path d="M14.5 6.5a4.5 4.5 0 0 0-6 5.7L4 16.7 7.3 20l4.5-4.5a4.5 4.5 0 0 0 5.7-6L14.8 12l-2.8-2.8 2.5-2.7Z" /></Svg>
);
export const IconCode = (p: MmIconProps) => <Svg {...p}><path d="m8.5 7-5 5 5 5M15.5 7l5 5-5 5" /></Svg>;
export const IconLaptop = (p: MmIconProps) => (
  <Svg {...p}><rect x="4.5" y="5.5" width="15" height="10.5" rx="1.8" /><path d="M2.5 19h19" /></Svg>
);
export const IconRefresh = (p: MmIconProps) => (
  <Svg {...p}><path d="M20 11a8 8 0 0 0-14-4.5L4 9m0-5v5h5m-5 4a8 8 0 0 0 14 4.5L20 15m0 5v-5h-5" /></Svg>
);
export const IconPerson = (p: MmIconProps) => (
  <Svg {...p}><circle cx="12" cy="8" r="3.5" /><path d="M5 20c.8-3.4 3.5-5 7-5s6.2 1.6 7 5" /></Svg>
);
export const IconLogout = (p: MmIconProps) => (
  <Svg {...p}><path d="M14 4.5H6.5a1.5 1.5 0 0 0-1.5 1.5v12a1.5 1.5 0 0 0 1.5 1.5H14M10 12h10m-3-3 3 3-3 3" /></Svg>
);
export const IconSun = (p: MmIconProps) => (
  <Svg {...p}><circle cx="12" cy="12" r="4" /><path d="M12 2.5V5m0 14v2.5M2.5 12H5m14 0h2.5M5.3 5.3 7 7m10 10 1.7 1.7m0-13.4L17 7M7 17l-1.7 1.7" /></Svg>
);
export const IconMoon = (p: MmIconProps) => (
  <Svg {...p}><path d="M20 14.5A8 8 0 0 1 9.5 4 8 8 0 1 0 20 14.5Z" /></Svg>
);
export const IconClock = (p: MmIconProps) => (
  <Svg {...p}><circle cx="12" cy="12" r="8.5" /><path d="M12 7v5l3.5 2" /></Svg>
);
export const IconKeyboard = (p: MmIconProps) => (
  <Svg {...p}><rect x="3" y="6" width="18" height="12" rx="2" /><path d="M7 10h.01M11 10h.01M15 10h.01M17 14H7" /></Svg>
);
