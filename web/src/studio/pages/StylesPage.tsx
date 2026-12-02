// Studio 风格页——面板样式的占位页（风格档案与角色卡待接后端）。

export default function StudioStylesPage() {
  return (
    <div className="page-content" style={{ padding: 16 }}>
      <div className="card" style={{ padding: 24, maxWidth: 640 }}>
        <h3 style={{ marginTop: 0 }}>风格档案</h3>
        <p style={{ color: "var(--monet-on-surface-variant)", fontSize: 13 }}>
          可复用的风格片段与角色卡会在这里管理：agent 点名即用，参考图按 subject / style
          角色进入生成配方。
        </p>
        <p style={{ color: "var(--monet-on-surface-variant)", fontSize: 13 }}>
          当前版本先保留入口，后端接口接通后再补列表与编辑。
        </p>
      </div>
    </div>
  );
}
