

// 登录页内置插画：黄昏天台上的少女剪影（矢量、无位图资源）。
// 客户自定义背景图存在时，它退到 <img> 后面当兜底。
export default function LoginArt() {
  return (
    <svg
      className="auth-art-svg"
      viewBox="0 0 800 1000"
      preserveAspectRatio="xMidYMid slice"
      aria-hidden="true"
    >
      <defs>
        <linearGradient id="sky" x1="0" y1="0" x2="0" y2="1">
          <stop offset="0%" stopColor="#120f17" />
          <stop offset="55%" stopColor="#2b1828" />
          <stop offset="82%" stopColor="#6b3a3f" />
          <stop offset="100%" stopColor="#8a4a44" />
        </linearGradient>
        <radialGradient id="moonGlow" cx="50%" cy="50%" r="50%">
          <stop offset="0%" stopColor="#ffd9b8" stopOpacity="0.5" />
          <stop offset="60%" stopColor="#ffd9b8" stopOpacity="0.12" />
          <stop offset="100%" stopColor="#ffd9b8" stopOpacity="0" />
        </radialGradient>
        <linearGradient id="floor" x1="0" y1="0" x2="0" y2="1">
          <stop offset="0%" stopColor="#17121a" />
          <stop offset="100%" stopColor="#0b090d" />
        </linearGradient>
        <linearGradient id="rim" x1="0" y1="0" x2="1" y2="1">
          <stop offset="0%" stopColor="#ffcf9e" stopOpacity="0.55" />
          <stop offset="100%" stopColor="#ffcf9e" stopOpacity="0" />
        </linearGradient>
      </defs>

      <rect width="800" height="1000" fill="url(#sky)" />

      {/* 月与光晕 */}
      <circle cx="600" cy="230" r="190" fill="url(#moonGlow)" />
      <circle cx="600" cy="230" r="74" fill="#f6e2c8" opacity="0.92" />
      <circle cx="600" cy="230" r="74" fill="none" stroke="#fff3df" strokeOpacity="0.25" />

      {/* 云带 */}
      <ellipse cx="330" cy="330" rx="260" ry="26" fill="#f0c9a8" opacity="0.08" />
      <ellipse cx="620" cy="470" rx="300" ry="22" fill="#f0c9a8" opacity="0.06" />
      <ellipse cx="240" cy="560" rx="220" ry="18" fill="#f0c9a8" opacity="0.05" />

      {/* 远景天际线 */}
      <g fill="#120d16" opacity="0.75">
        <rect x="0" y="640" width="70" height="150" />
        <rect x="80" y="600" width="46" height="190" />
        <rect x="140" y="660" width="90" height="130" />
        <rect x="250" y="620" width="40" height="170" />
        <rect x="300" y="680" width="70" height="110" />
        <rect x="640" y="620" width="50" height="170" />
        <rect x="700" y="660" width="100" height="130" />
      </g>
      <g fill="#0d0a12">
        <rect x="0" y="720" width="120" height="120" />
        <rect x="150" y="700" width="60" height="140" />
        <rect x="230" y="740" width="110" height="100" />
        <rect x="580" y="700" width="70" height="140" />
        <rect x="670" y="730" width="130" height="110" />
      </g>
      {/* 零星窗灯 */}
      <g fill="#ffb87a" opacity="0.5">
        <rect x="95" y="640" width="6" height="9" />
        <rect x="163" y="700" width="6" height="9" />
        <rect x="262" y="660" width="6" height="9" />
        <rect x="656" y="650" width="6" height="9" />
        <rect x="712" y="700" width="6" height="9" />
      </g>

      {/* 天台地面 */}
      <rect x="0" y="800" width="800" height="200" fill="url(#floor)" />
      <rect x="0" y="800" width="800" height="2" fill="#f0c9a8" opacity="0.12" />

      {/* 少女剪影（背影，长发被风吹向左侧） */}
      <g>
        {/* 长发 */}
        <path
          d="M470 330 C520 300 560 330 566 380 C572 430 548 470 556 510
             C520 520 470 500 448 460 C420 410 430 360 470 330 Z"
          fill="#0a0810"
        />
        <path
          d="M470 330 C430 320 380 360 360 430 C345 485 356 540 330 590
             C380 575 420 540 440 490 C455 450 450 380 470 330 Z"
          fill="#0a0810"
        />
        {/* 头与肩 */}
        <circle cx="490" cy="352" r="42" fill="#0a0810" />
        <path d="M452 392 C470 405 512 405 530 392 L560 470 L430 470 Z" fill="#0a0810" />
        {/* 裙摆 */}
        <path
          d="M440 470 L542 470 C570 560 600 660 590 720 L400 720 C390 650 415 560 440 470 Z"
          fill="#0a0810"
        />
        {/* 手臂 */}
        <path d="M446 420 C430 470 428 520 440 560 L462 552 C452 515 456 470 468 432 Z" fill="#0a0810" />
        <path d="M548 420 C566 468 566 520 552 556 L530 548 C542 512 538 466 528 432 Z" fill="#0a0810" />
        {/* 发丝细线（风的形状） */}
        <g stroke="#e8b08a" strokeOpacity="0.35" strokeWidth="1.4" fill="none">
          <path d="M366 380 C340 420 330 470 322 520" />
          <path d="M382 370 C352 410 344 462 338 512" />
          <path d="M400 360 C376 400 370 448 366 496" />
        </g>
        {/* 轮廓光 */}
        <g stroke="url(#rim)" strokeWidth="1.6" fill="none" strokeLinecap="round">
          <path d="M566 380 C572 430 548 470 556 510" />
          <path d="M530 392 L560 470 C570 500 582 540 586 570" />
          <path d="M542 470 C570 560 600 660 590 720" />
        </g>
      </g>

      {/* 漂浮微粒 */}
      <g fill="#ffd9b8">
        <circle cx="180" cy="420" r="2" opacity="0.5" />
        <circle cx="250" cy="520" r="1.6" opacity="0.35" />
        <circle cx="660" cy="560" r="1.8" opacity="0.4" />
        <circle cx="700" cy="380" r="1.4" opacity="0.3" />
        <circle cx="380" cy="640" r="1.5" opacity="0.25" />
      </g>
    </svg>
  );
}
