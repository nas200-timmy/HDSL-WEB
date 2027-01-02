import { useEffect } from "react";
import { toast } from "../store";
import { refreshWallpapers } from "../wallpaper";
import {
  RESCUE_PALETTE_PRESETS,
  resetAppearance,
  updateAppearance,
  useRescueAppearance,
  type RescueModePref,
} from "./rescueAppearance";
import { useState } from "react";

/**
 * Rescue 设置弹窗里的「外观」页签：直接使用主面板原生 .section-caption + .card + .comp-row 结构，
 * 与面板「设置 → 通用」外观完全一致（无嵌套框、无自创色块）。
 */
export function RescueAppearancePanel({ panelModeLabel }: { panelModeLabel: string }) {
  const appearance = useRescueAppearance();

  useEffect(() => {
    void refreshWallpapers();
  }, []);

  return (
    <div className="rw-native-settings">
      <p className="chat-settings-hint">
        外观偏好只保存在当前浏览器，默认跟随面板主题与壁纸。所有配色预设本质均为种子色，由面板 Monet 引擎统一计算按钮、卡片与文字对比度。
      </p>

      <div className="section-caption">主题配色种子</div>
      <div className="card">
        <CustomSeedRow
          active={appearance.palette === "custom"}
          value={appearance.customSeed || "#0B57D0"}
          onChange={(hex) => updateAppearance({ palette: "custom", customSeed: hex })}
        />
        {RESCUE_PALETTE_PRESETS.map((p) => {
          const selected = appearance.palette === p.id;
          return (
            <div className="comp-row" key={p.id}>
              <span className="comp-label">
                <span className="rw-inline-seed" style={{ background: p.swatch[0] }} aria-hidden="true" />
                {p.name}
              </span>
              <div className="comp-value" style={{ justifyContent: "space-between" }}>
                <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>{p.desc}</span>
                <button
                  type="button"
                  className={`btn ${selected ? "btn-raised" : "btn-outline"}`}
                  style={{ height: 28, fontSize: 12, padding: "0 10px" }}
                  onClick={() => updateAppearance({ palette: p.id })}
                >
                  {selected ? "当前使用" : "使用"}
                </button>
              </div>
            </div>
          );
        })}
      </div>

      <div className="section-caption">明暗模式</div>
      <div className="card">
        <div className="comp-row">
          <span className="comp-label">外观明暗</span>
          <div className="comp-value">
            {([
              ["panel", "跟随面板"],
              ["light", "浅色"],
              ["dark", "深色"],
            ] as [RescueModePref, string][]).map(([value, label]) => (
              <button
                key={value}
                type="button"
                className={`btn ${appearance.mode === value ? "btn-raised" : "btn-outline"}`}
                style={{ height: 30, fontSize: 12, padding: "0 12px" }}
                onClick={() => updateAppearance({ mode: value })}
              >
                {label}
              </button>
            ))}
            <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", marginLeft: 4 }}>当前面板为{panelModeLabel}</span>
          </div>
        </div>
      </div>

      <div className="section-caption">背景与显示效果</div>
      <div className="card">
        <div className="comp-row">
          <span className="comp-label">在对话流背景显示壁纸</span>
          <div className="comp-value">
            <button
              type="button"
              className={`switch switch-lg${appearance.wallpaper ? " on" : ""}`}
              role="switch"
              aria-checked={appearance.wallpaper}
              aria-label="在对话流背景显示壁纸"
              style={{ border: 0, padding: 0 }}
              onClick={() => updateAppearance({ wallpaper: !appearance.wallpaper })}
            />
            <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>同步「面板设置 → 外观」的壁纸</span>
          </div>
        </div>
        {appearance.wallpaper && (
          <>
          <div className="comp-row">
            <span className="comp-label">壁纸浓度</span>
            <div className="comp-value">
              <input
                type="range"
                min={5}
                max={100}
                step={1}
                value={appearance.wallpaperOpacity}
                onChange={(e) => updateAppearance({ wallpaperOpacity: Number(e.target.value) })}
                style={{ flex: "0 1 220px" }}
              />
              <span className="rw-slider-value-badge">{appearance.wallpaperOpacity}%</span>
              <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>数值越大，壁纸越鲜艳明显</span>
            </div>
          </div>
          <div className="comp-row">
            <span className="comp-label">壁纸磨砂模糊</span>
            <div className="comp-value">
              <input
                type="range"
                min={0}
                max={20}
                step={1}
                value={appearance.wallpaperBlur ?? 0}
                aria-label="壁纸磨砂模糊"
                onChange={(e) => updateAppearance({ wallpaperBlur: Number(e.target.value) })}
                style={{ flex: "0 1 220px" }}
              />
              <span className="rw-slider-value-badge">{appearance.wallpaperBlur ?? 0}px</span>
              <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>数值为 0 时原图清晰，越大越柔和</span>
            </div>
          </div>
          </>
        )}
        <div className="comp-row">
          <span className="comp-label">聊天区域底色浓度</span>
          <div className="comp-value">
            <input
              type="range"
              min={0}
              max={100}
              step={1}
              value={appearance.chatBgOpacity ?? 100}
              aria-label="聊天区域底色浓度"
              onChange={(e) => updateAppearance({ chatBgOpacity: Number(e.target.value) })}
              style={{ flex: "0 1 220px" }}
            />
            <span className="rw-slider-value-badge">{appearance.chatBgOpacity ?? 100}%</span>
            <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>数值越大越实，0% 完全透明露壁纸，默认满格</span>
          </div>
        </div>
        <div className="comp-row">
          <span className="comp-label">半透明毛玻璃气泡</span>
          <div className="comp-value">
            <button
              type="button"
              className={`switch switch-lg${appearance.frost ? " on" : ""}`}
              role="switch"
              aria-checked={appearance.frost}
              aria-label="半透明毛玻璃气泡"
              style={{ border: 0, padding: 0 }}
              onClick={() => updateAppearance({ frost: !appearance.frost })}
            />
            <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>默认关闭，实色气泡更清晰</span>
          </div>
        </div>
        <div className="comp-row">
          <span className="comp-label">文字气泡衬底浓度</span>
          <div className="comp-value">
            <input
              type="range"
              min={50}
              max={100}
              step={1}
              value={appearance.bubbleOpacity ?? 92}
              aria-label="文字气泡衬底浓度"
              onChange={(e) => updateAppearance({ bubbleOpacity: Number(e.target.value) })}
              style={{ flex: "0 1 220px" }}
            />
            <span className="rw-slider-value-badge">{appearance.bubbleOpacity ?? 92}%</span>
            <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>只垫文字下方衬底，数值越高越清晰</span>
          </div>
        </div>
        <div className="comp-row">
          <span className="comp-label">一键平衡预设</span>
          <div className="comp-value" style={{ flexWrap: "wrap" }}>
            <button
              type="button"
              className="btn btn-raised"
              style={{ height: 30, fontSize: 12 }}
              title="壁纸清晰不糊，文字底下保持高衬底，气泡贴合内容留出壁纸空隙"
              onClick={() => updateAppearance({
                wallpaper: true, chatBgOpacity: 45, wallpaperBlur: 0, bubbleOpacity: 92, frost: false, wallpaperOpacity: 85,
              })}
            >
              清晰看壁纸（推荐）
            </button>
            <button
              type="button"
              className="btn btn-outline"
              style={{ height: 30, fontSize: 12 }}
              title="壁纸微糊做背景氛围，文字气泡衬底更浓，长时间阅读不累眼"
              onClick={() => updateAppearance({
                wallpaper: true, chatBgOpacity: 65, wallpaperBlur: 8, bubbleOpacity: 96, frost: true, wallpaperOpacity: 65,
              })}
            >
              柔和阅读优先
            </button>
          </div>
        </div>
        <div className="comp-row">
          <span className="comp-label">恢复默认外观</span>
          <div className="comp-value">
            <button
              type="button"
              className="btn btn-outline"
              style={{ height: 30, fontSize: 12 }}
              onClick={() => {
                resetAppearance();
                toast("success", "已恢复默认外观（跟随面板种子色、壁纸与明暗）");
              }}
            >
              恢复默认
            </button>
          </div>
        </div>
      </div>
    </div>
  );
}

function CustomSeedRow({ active, value, onChange }: { active: boolean; value: string; onChange: (hex: string) => void }) {
  const [hexText, setHexText] = useState(value);
  useEffect(() => { setHexText(value); }, [value]);
  return (
    <div className="comp-row">
      <span className="comp-label">自定义种子色</span>
      <div className="comp-value" style={{ justifyContent: "space-between" }}>
        <div style={{ display: "flex", alignItems: "center", gap: 8, flexWrap: "wrap" }}>
          <input
            type="color"
            className="seed-swatch"
            value={value.toLowerCase()}
            aria-label="自定义种子色"
            title="选取任意种子颜色（仅影响应急 Agent）"
            onChange={(e) => { const v = e.target.value.toUpperCase(); setHexText(v); onChange(v); }}
          />
          <input
            className="input seed-hex"
            value={hexText}
            spellCheck={false}
            aria-label="自定义种子色十六进制值"
            onChange={(e) => {
              const v = e.target.value.trim().toUpperCase();
              setHexText(v);
              if (/^#[0-9A-F]{6}$/.test(v)) onChange(v);
            }}
            onBlur={() => setHexText(value)}
          />
        </div>
        <button
          type="button"
          className={`btn ${active ? "btn-raised" : "btn-outline"}`}
          style={{ height: 28, fontSize: 12, padding: "0 10px" }}
          onClick={() => onChange(value)}
        >
          {active ? "当前使用" : "使用"}
        </button>
      </div>
    </div>
  );
}
