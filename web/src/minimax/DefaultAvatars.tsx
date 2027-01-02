/**
 * 工作台自绘默认头像图片（原创几何插画，不使用官方吉祥物位图或用户头像原图）。
 * 内联 SVG 不依赖静态资源 URL，子路径部署（HDSL_BASE_PATH）下同样正常显示。
 */

export function HeroAvatarImage({ size = 56 }: { size?: number }) {
  return (
    <svg width={size} height={size} viewBox="0 0 64 64" fill="none" role="img" aria-label="默认头像">
      <defs>
        <linearGradient id="mm-hero-av-bg" x1="6" y1="4" x2="58" y2="60" gradientUnits="userSpaceOnUse">
          <stop offset="0" stopColor="#F0F5FF" />
          <stop offset="1" stopColor="#D7E8FF" />
        </linearGradient>
        <linearGradient id="mm-hero-av-face" x1="32" y1="22" x2="32" y2="50" gradientUnits="userSpaceOnUse">
          <stop offset="0" stopColor="#5AA4FF" />
          <stop offset="1" stopColor="#2F7CF6" />
        </linearGradient>
      </defs>
      <rect x="2" y="2" width="60" height="60" rx="16" fill="url(#mm-hero-av-bg)" stroke="rgba(10,10,10,0.06)" />
      <path d="M32 13v7" stroke="#7FB4FA" strokeWidth="2.6" strokeLinecap="round" />
      <circle cx="32" cy="11.5" r="3.2" fill="#3D8BFF" />
      <rect x="11" y="29" width="5" height="11" rx="2.5" fill="#9CC7FF" />
      <rect x="48" y="29" width="5" height="11" rx="2.5" fill="#9CC7FF" />
      <rect x="14.5" y="21" width="35" height="29" rx="11" fill="url(#mm-hero-av-face)" />
      <rect x="18.5" y="25.5" width="27" height="20" rx="7.5" fill="#F6FAFF" />
      <rect x="23" y="30.5" width="3.8" height="7" rx="1.9" fill="#2B5D9E" />
      <rect x="37.2" y="30.5" width="3.8" height="7" rx="1.9" fill="#2B5D9E" />
      <path d="M28.5 41h7" stroke="#7AA7E0" strokeWidth="2" strokeLinecap="round" />
    </svg>
  );
}

export function UserAvatarImage({ size = 28 }: { size?: number }) {
  return (
    <svg width={size} height={size} viewBox="0 0 64 64" fill="none" role="img" aria-label="用户默认头像">
      <defs>
        <linearGradient id="mm-user-av-bg" x1="8" y1="4" x2="56" y2="60" gradientUnits="userSpaceOnUse">
          <stop offset="0" stopColor="#FFE0D6" />
          <stop offset="1" stopColor="#FFA8B8" />
        </linearGradient>
      </defs>
      <circle cx="32" cy="32" r="32" fill="url(#mm-user-av-bg)" />
      <path d="M17 28 15.5 14.5 28 21.5Z" fill="#FFF6EF" />
      <path d="M47 28 48.5 14.5 36 21.5Z" fill="#FFF6EF" />
      <path d="M19.5 25 18.8 18 25 21.6Z" fill="#F7A8B5" />
      <path d="M44.5 25 45.2 18 39 21.6Z" fill="#F7A8B5" />
      <ellipse cx="32" cy="35" rx="17" ry="14.5" fill="#FFF6EF" />
      <circle cx="25.5" cy="33.5" r="2.3" fill="#5C3D42" />
      <circle cx="38.5" cy="33.5" r="2.3" fill="#5C3D42" />
      <path d="M30.2 38.2h3.6L32 40.4l-1.8-2.2Z" fill="#EE8B9B" />
      <path d="M29 42.2c.9 1 1.9 1.3 3 1.3s2.1-.3 3-1.3" stroke="#B87D85" strokeWidth="1.5" strokeLinecap="round" />
      <circle cx="21" cy="39" r="2.6" fill="#FFC9CF" opacity="0.7" />
      <circle cx="43" cy="39" r="2.6" fill="#FFC9CF" opacity="0.7" />
    </svg>
  );
}
