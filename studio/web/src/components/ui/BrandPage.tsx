import React, { useState } from "react";
import LoginArt from "../LoginArt";

// 认证页骨架（登录/初始化/首次向导共用）：左边是「这是什么产品」，
// 右边是表单。背景优先用「设置 → 外观」上传的图，没有就用内置插画。
export default function BrandPage({ children }: { children: React.ReactNode }) {
  const [hasPhoto, setHasPhoto] = useState(true);

  return (
    <div className="auth-split">
      <aside className="auth-art">
        <LoginArt />
        {hasPhoto && (
          <img
            className="auth-art-photo"
            src="api/appearance/background"
            alt=""
            onError={() => setHasPhoto(false)}
          />
        )}
        <div className="auth-art-scrim" />
        <div className="auth-art-copy">
          <div className="brand">
            <span className="brand-mark">HDSL Studio</span>
            <span className="brand-tag">暗房 · 美术生产台</span>
          </div>
          <p className="auth-tagline">Agent 驱动的中文美术生产台</p>
          <ul className="auth-points">
            <li>一句话拆解需求，自动装配提示词、出图、归档</li>
            <li>接入万相 / 硅基流动 / fal / ComfyUI，产物带完整配方</li>
            <li>自托管：密钥不出本机，素材都在你的数据目录</li>
          </ul>
        </div>
      </aside>

      <section className="auth-side">
        <div className="auth-card">{children}</div>
        <footer className="auth-footer">GPL-3.0-or-later · 自托管 · 数据都在本实例</footer>
      </section>
    </div>
  );
}
