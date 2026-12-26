import { useEffect } from "react";
import { toast } from "../store";
import {
  refreshWallpapers,
  useWallpaperUrl,
} from "../wallpaper";
import {
  RESCUE_PALETTE_PRESETS,
  resetAppearance,
  updateAppearance,
  useRescueAppearance,
  type RescueModePref,
} from "./rescueAppearance";

/**
 * Rescue 设置弹窗里的「外观」页签。
 * 壁纸只提供「关闭 / 跟随面板当前壁纸」两种，不开 Rescue 独立壁纸库；
 * 底部始终保留「恢复默认外观」一键回到原版靛蓝 + 无壁纸 + 无磨砂。
 */
export function RescueAppearancePanel({ panelModeLabel }: { panelModeLabel: string }) {
  const appearance = useRescueAppearance();
  const wallpaperUrl = useWallpaperUrl();

  useEffect(() => {
    void refreshWallpapers();
  }, []);

  return (
    <div className="rw-appearance-panel">
      <p className="chat-settings-hint">
        外观偏好只保存在当前浏览器（localStorage），不影响会话内容或模型上下文。默认设置与原版外观完全一致。
      </p>

      <div className="rw-appearance-section-head">
        <h4>主题配色</h4>
        <span>基于面板 Monet 调色板生成，按钮/卡片/文字对比度统一计算</span>
      </div>
      <div className="rw-palette-grid">
        {RESCUE_PALETTE_PRESETS.map((p) => {
          const selected = appearance.palette === p.id;
          return (
            <button
              key={p.id}
              type="button"
              className={`rw-palette-card${selected ? " selected" : ""}`}
              onClick={() => updateAppearance({ palette: p.id })}
            >
              <div className="rw-palette-swatch-preview" style={{ background: p.swatch[0] === "#000000" ? "#101014" : p.swatch[1] }}>
                <div className="rw-palette-mini-dot" style={{ background: p.swatch[0] }} />
                <div className="rw-palette-mini-lines">
                  <span style={{ background: p.swatch[2] }} />
                  <span style={{ background: p.swatch[0], opacity: 0.65 }} />
                </div>
              </div>
              <div className="rw-palette-card-foot">
                <span>{p.name}</span>
                {selected ? <span className="rw-palette-check">✓</span> : null}
              </div>
              <div className="rw-palette-card-desc">{p.desc}</div>
            </button>
          );
        })}
      </div>

      <div className="rw-appearance-section-head">
        <h4>明暗模式</h4>
        <span>当前面板为{panelModeLabel}</span>
      </div>
      <div className="rw-appearance-btn-row">
        {([
          ["panel", "跟随面板"],
          ["light", "浅色"],
          ["dark", "深色"],
        ] as [RescueModePref, string][]).map(([value, label]) => (
          <button
            key={value}
            type="button"
            className={`btn ${appearance.mode === value ? "btn-raised" : "btn-outline"}`}
            onClick={() => updateAppearance({ mode: value })}
          >
            {label}
          </button>
        ))}
      </div>

      <div className="rw-appearance-section-head">
        <h4>对话区壁纸</h4>
        <span>同步「面板设置 → 外观 → 壁纸」，Rescue 不设独立壁纸库</span>
      </div>
      <div className="rw-appearance-card">
        <div className="rw-appearance-row">
          <div>
            <strong>在对话流背景显示壁纸</strong>
            <div className="rw-appearance-desc">壁纸铺在对话区底层，上面盖半透明主题色蒙版，正文气泡保持清晰。</div>
          </div>
          <button
            type="button"
            className={`switch switch-lg${appearance.wallpaper ? " on" : ""}`}
            role="switch"
            aria-checked={appearance.wallpaper}
            aria-label="在对话流背景显示壁纸"
            style={{ border: 0, padding: 0 }}
            onClick={() => updateAppearance({ wallpaper: !appearance.wallpaper })}
          />
        </div>
        {appearance.wallpaper ? (
          <>
            <div className="rw-wallpaper-preview-row">
              <div className="rw-wallpaper-thumb" style={{ backgroundImage: `url(${wallpaperUrl})` }} />
              <div className="rw-appearance-desc">
                当前同步面板的壁纸缩略图。想换图片请到「面板主页 → 设置 → 外观」里更换或上传，切换后这里自动跟随。
              </div>
            </div>
            <div className="rw-appearance-slider-row">
              <label htmlFor="rw-wp-opacity">壁纸浓度（数值越大越清晰、蒙版越薄）</label>
              <input
                id="rw-wp-opacity"
                type="range"
                min={5}
                max={60}
                step={1}
                value={appearance.wallpaperOpacity}
                onChange={(e) => updateAppearance({ wallpaperOpacity: Number(e.target.value) })}
              />
              <span className="rw-appearance-slider-val">{appearance.wallpaperOpacity}%</span>
            </div>
          </>
        ) : null}
      </div>

      <div className="rw-appearance-section-head">
        <h4>聊天气泡磨砂效果</h4>
        <span>默认关闭以保证文字锐利和老机器滚动流畅</span>
      </div>
      <div className="rw-appearance-card">
        <div className="rw-appearance-row">
          <div>
            <strong>半透明气泡 + 毛玻璃模糊</strong>
            <div className="rw-appearance-desc">开启后气泡背景变半透明并加 backdrop-filter 模糊（建议搭配壁纸开启）。</div>
          </div>
          <button
            type="button"
            className={`switch switch-lg${appearance.frost ? " on" : ""}`}
            role="switch"
            aria-checked={appearance.frost}
            aria-label="半透明气泡与毛玻璃模糊"
            style={{ border: 0, padding: 0 }}
            onClick={() => updateAppearance({ frost: !appearance.frost })}
          />
        </div>
      </div>

      <div className="rw-appearance-footer">
        <button
          type="button"
          className="btn btn-outline"
          onClick={() => {
            resetAppearance();
            toast("success", "已恢复默认外观（默认靛蓝、跟随面板明暗、无壁纸、无磨砂）");
          }}
        >
          恢复默认外观
        </button>
      </div>
    </div>
  );
}
