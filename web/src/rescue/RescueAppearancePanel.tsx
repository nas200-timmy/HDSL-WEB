import { useEffect } from "react";
import { toast } from "../store";
import { refreshWallpapers, useWallpaperUrl } from "../wallpaper";
import {
  RESCUE_PALETTE_PRESETS,
  resetAppearance,
  updateAppearance,
  useRescueAppearance,
  type RescueModePref,
} from "./rescueAppearance";

/**
 * Rescue 设置弹窗里的「外观」页签：采用主面板设置页的分行样式（左标题说明、右控件、1px 细分隔线），
 * 配色预设本质均为种子色，统一由主面板 Material You 引擎生成整套 --monet-* 变量。
 */
export function RescueAppearancePanel({ panelModeLabel }: { panelModeLabel: string }) {
  const appearance = useRescueAppearance();
  const wallpaperUrl = useWallpaperUrl();

  useEffect(() => {
    void refreshWallpapers();
  }, []);

  return (
    <div className="rw-appearance-panel rw-settings-grouped">
      <p className="chat-settings-hint">
        配色与明暗偏好仅保存在当前浏览器，不影响面板全局主题或会话内容。所有配色预设均基于面板同一套种子色引擎计算，文字与按钮对比度自动保证。
      </p>

      <div className="rw-set-group">
        <div className="rw-set-group-title">主题配色种子</div>
        {RESCUE_PALETTE_PRESETS.map((p) => {
          const selected = appearance.palette === p.id;
          return (
            <button
              key={p.id}
              type="button"
              className={`rw-set-row rw-set-row-btn${selected ? " selected" : ""}`}
              onClick={() => updateAppearance({ palette: p.id })}
            >
              <div className="rw-set-row-text">
                <strong>{p.name}</strong>
                <span>{p.desc}</span>
              </div>
              <div className="rw-set-row-right">
                <span className="rw-seed-swatch" style={{ background: p.swatch[0] }} aria-hidden="true" />
                <span className={`rw-set-radio${selected ? " on" : ""}`} aria-hidden="true">{selected ? "●" : "○"}</span>
              </div>
            </button>
          );
        })}
      </div>

      <div className="rw-set-group">
        <div className="rw-set-group-title">明暗模式</div>
        <div className="rw-set-row">
          <div className="rw-set-row-text">
            <strong>外观明暗</strong>
            <span>当前面板为{panelModeLabel}，默认跟随面板主题</span>
          </div>
          <div className="rw-set-btn-group">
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
        </div>
      </div>

      <div className="rw-set-group">
        <div className="rw-set-group-title">背景与显示效果</div>
        <div className="rw-set-row">
          <div className="rw-set-row-text">
            <strong>在对话流背景显示壁纸</strong>
            <span>同步面板当前壁纸；默认关闭，保持纯实色背景最清晰</span>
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
            <div className="rw-set-row rw-set-row-sub">
              <div className="rw-set-row-text" style={{ display: "flex", flexDirection: "row", alignItems: "center", gap: 12 }}>
                <span className="rw-wallpaper-thumb" style={{ backgroundImage: `url(${wallpaperUrl})`, width: 64, height: 40, flex: "none" }} />
                <span>同步「面板主页 → 设置 → 外观」里的壁纸，想换图请到面板设置中修改</span>
              </div>
            </div>
            <div className="rw-set-row">
              <div className="rw-set-row-text">
                <strong>壁纸浓度</strong>
                <span>数值越大图片越清晰、遮罩越薄</span>
              </div>
              <div className="rw-slider-inline">
                <input
                  type="range"
                  min={5}
                  max={60}
                  step={1}
                  value={appearance.wallpaperOpacity}
                  onChange={(e) => updateAppearance({ wallpaperOpacity: Number(e.target.value) })}
                />
                <span>{appearance.wallpaperOpacity}%</span>
              </div>
            </div>
          </>
        ) : null}
        <div className="rw-set-row">
          <div className="rw-set-row-text">
            <strong>半透明毛玻璃气泡</strong>
            <span>开启后气泡加 backdrop-filter 模糊（建议仅在开壁纸时开启）</span>
          </div>
          <button
            type="button"
            className={`switch switch-lg${appearance.frost ? " on" : ""}`}
            role="switch"
            aria-checked={appearance.frost}
            aria-label="半透明毛玻璃气泡"
            style={{ border: 0, padding: 0 }}
            onClick={() => updateAppearance({ frost: !appearance.frost })}
          />
        </div>
      </div>

      <div className="rw-set-group">
        <div className="rw-set-row">
          <div className="rw-set-row-text">
            <strong>恢复默认外观</strong>
            <span>跟随面板配色与明暗，关闭壁纸与磨砂效果</span>
          </div>
          <button
            type="button"
            className="btn btn-outline"
            onClick={() => {
              resetAppearance();
              toast("success", "已恢复默认外观（跟随面板配色与明暗、无壁纸、无磨砂）");
            }}
          >
            恢复默认
          </button>
        </div>
      </div>
    </div>
  );
}
