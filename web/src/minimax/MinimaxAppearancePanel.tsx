import { MINIMAX_ACCENT_PRESETS, resetMinimaxAppearance, updateMinimaxAppearance, useMinimaxAppearance } from "./appearance";

function Segmented<T extends string>({
  value,
  options,
  onChange,
}: {
  value: T;
  options: { value: T; label: string }[];
  onChange: (v: T) => void;
}) {
  return (
    <div className="mm-segmented">
      {options.map((o) => (
        <button
          type="button"
          key={o.value}
          className={`mm-seg-btn${value === o.value ? " active" : ""}`}
          onClick={() => onChange(o.value)}
        >
          {o.label}
        </button>
      ))}
    </div>
  );
}

export function MinimaxAppearancePanel({ isDark }: { isDark: boolean }) {
  const a = useMinimaxAppearance();
  return (
    <div className="mm-appr-panel">
      <p className="mm-panel-hint">
        外观偏好只保存在当前浏览器，与 Rescue 和面板主主题互不影响。默认是 MiniMax Code 官方中性配色；壁纸与磨砂是可选特色。
      </p>

      <div className="mm-appr-section">
        <div className="mm-appr-label">外观模式</div>
        <Segmented
          value={a.mode}
          options={[
            { value: "system", label: "跟随系统" },
            { value: "light", label: "浅色" },
            { value: "dark", label: "深色" },
          ]}
          onChange={(mode) => updateMinimaxAppearance({ mode })}
        />
        <div className="mm-muted-text" style={{ marginTop: 6 }}>当前实际生效：{isDark ? "深色" : "浅色"}（官方明暗色板）</div>
      </div>

      <div className="mm-appr-section">
        <div className="mm-appr-label">主题强调色（用于链接、焦点与徽标，不改变近黑主按钮）</div>
        <div className="mm-accent-row">
          {MINIMAX_ACCENT_PRESETS.map((p) => {
            const selected = a.accent.toUpperCase() === p.value;
            return (
              <button
                type="button"
                key={p.id}
                className={`mm-accent-swatch-btn${selected ? " active" : ""}`}
                onClick={() => updateMinimaxAppearance({ accent: p.value })}
              >
                <span className="mm-accent-swatch" style={{ backgroundColor: p.value }} />
                <span>{p.label}</span>
              </button>
            );
          })}
          <label className="mm-accent-custom" title="自定义强调色">
            <input type="color" value={a.accent} onChange={(e) => updateMinimaxAppearance({ accent: e.target.value })} />
            <span>自定义</span>
          </label>
        </div>
      </div>

      <div className="mm-appr-section">
        <div className="mm-appr-row">
          <div>
            <div className="mm-appr-label">背景显示壁纸</div>
            <div className="mm-muted-text">开启后使用面板当前壁纸作为工作台背景，侧栏与输入框透出磨砂效果</div>
          </div>
          <button
            type="button"
            role="switch"
            aria-checked={a.wallpaper}
            className={`mm-switch${a.wallpaper ? " on" : ""}`}
            onClick={() => updateMinimaxAppearance({ wallpaper: !a.wallpaper })}
          >
            <span className="mm-switch-thumb" />
          </button>
        </div>

        {a.wallpaper && (
          <div className="mm-sliders">
            <label className="mm-slider-row">
              <span className="mm-slider-label">壁纸可见度</span>
              <input
                type="range"
                min={5}
                max={80}
                value={a.wallpaperOpacity}
                onChange={(e) => updateMinimaxAppearance({ wallpaperOpacity: Number(e.target.value) })}
              />
              <span className="mm-slider-val">{a.wallpaperOpacity}%</span>
            </label>
            <label className="mm-slider-row">
              <span className="mm-slider-label">表面不透明度</span>
              <input
                type="range"
                min={55}
                max={100}
                value={a.surfaceOpacity}
                onChange={(e) => updateMinimaxAppearance({ surfaceOpacity: Number(e.target.value) })}
              />
              <span className="mm-slider-val">{a.surfaceOpacity}%</span>
            </label>
            <label className="mm-slider-row">
              <span className="mm-slider-label">磨砂模糊度</span>
              <input
                type="range"
                min={0}
                max={24}
                value={a.wallpaperBlur}
                onChange={(e) => updateMinimaxAppearance({ wallpaperBlur: Number(e.target.value) })}
              />
              <span className="mm-slider-val">{a.wallpaperBlur}px</span>
            </label>
          </div>
        )}
      </div>

      <div className="mm-appr-footer">
        <button type="button" className="mm-btn mm-btn-ghost" onClick={() => resetMinimaxAppearance()}>
          恢复官方默认外观
        </button>
      </div>
    </div>
  );
}
