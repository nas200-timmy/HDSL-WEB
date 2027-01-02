import { MINIMAX_ACCENT_PRESETS, resetMinimaxAppearance, updateMinimaxAppearance, useMinimaxAppearance } from "./appearance";
import { MmSettingsRow, MmSettingsSection } from "./MinimaxUi";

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
    <div className="mm-appr-panel mm-settings-sections">
      <MmSettingsSection
        title="外观模式"
        hint="偏好只保存在当前浏览器"
        actions={
          <button type="button" className="mm-btn mm-btn-ghost mm-small-btn" onClick={() => resetMinimaxAppearance()}>
            恢复默认浅色外观
          </button>
        }
      >
        <MmSettingsRow
          title="配色模式"
          description={`当前实际生效：${isDark ? "深色" : "浅色"}（产品色板）`}
        >
          <Segmented
            value={a.mode}
            options={[
              { value: "system", label: "跟随系统" },
              { value: "light", label: "浅色" },
              { value: "dark", label: "深色" },
            ]}
            onChange={(mode) => updateMinimaxAppearance({ mode })}
          />
        </MmSettingsRow>
        <MmSettingsRow
          title="主题强调色"
          description="用于链接、焦点与徽标，不改变近黑主按钮"
          body={
            <div className="mm-accent-row">
              {MINIMAX_ACCENT_PRESETS.map((p) => {
                const selected = a.accent.toUpperCase() === p.value;
                return (
                  <button
                    type="button"
                    key={p.id}
                    className={`mm-accent-swatch-btn${selected ? " active" : ""}`}
                    aria-pressed={selected}
                    onClick={() => updateMinimaxAppearance({ accent: p.value })}
                  >
                    <span className="mm-accent-swatch-dot" style={{ backgroundColor: p.value }} />
                    <span className="mm-accent-swatch-name">{p.label}</span>
                  </button>
                );
              })}
              <label className={`mm-accent-custom${a.accent && !MINIMAX_ACCENT_PRESETS.some((p) => p.value === a.accent.toUpperCase()) ? " active" : ""}`} title="自定义强调色">
                <input type="color" value={a.accent} onChange={(e) => updateMinimaxAppearance({ accent: e.target.value })} />
                <span>自定义</span>
              </label>
            </div>
          }
        />
      </MmSettingsSection>

      <MmSettingsSection title="背景与质感" hint="可选特色，与 Rescue 和面板主主题互不影响">
        <MmSettingsRow
          title="背景显示壁纸"
          description="开启后使用面板当前壁纸作为工作台背景，侧栏与输入框透出磨砂效果"
        >
          <button
            type="button"
            role="switch"
            aria-checked={a.wallpaper}
            aria-label="背景显示壁纸"
            className={`mm-switch${a.wallpaper ? " on" : ""}`}
            onClick={() => updateMinimaxAppearance({ wallpaper: !a.wallpaper })}
          >
            <span className="mm-switch-thumb" />
          </button>
        </MmSettingsRow>
        {a.wallpaper && (
          <div className="mm-settings-row">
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
          </div>
        )}
      </MmSettingsSection>
    </div>
  );
}
