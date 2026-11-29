import { useEffect, useState } from "react";
import { getThemeMode, setThemeMode, type ThemeMode } from "../theme";
import type { PiAccountInfo, PiModel, PiState } from "./types";

export type SettingsTab = "general" | "models" | "tools" | "shortcuts" | "advanced";

export interface SettingsProps {
  open: boolean;
  initialTab?: SettingsTab;
  onClose: () => void;
  instanceName: string;
  workspace: string;
  sdkVersion: string;
  version: string;
  account: PiAccountInfo | null;
  models: PiModel[];
  levels: string[];
  state: PiState | null;
  defaultModel: { provider?: string; model?: string };
  legacyUrl: string;
  busy: boolean;
  onSetDefault: (provider: string, modelId: string) => void;
  onRestart: () => void;
  onStop: () => void;
  onOpenLegacy: () => void;
  onOpenPanel: () => void;
  onExport: () => void;
}

const TABS: { id: SettingsTab; label: string }[] = [
  { id: "general", label: "通用" },
  { id: "models", label: "模型与思考" },
  { id: "tools", label: "工具与权限" },
  { id: "shortcuts", label: "快捷键" },
  { id: "advanced", label: "高级" },
];

const SHORTCUTS: [string, string][] = [
  ["Ctrl/Cmd + K", "命令面板"],
  ["Ctrl/Cmd + ,", "打开设置"],
  ["Enter", "发送消息"],
  ["Shift + Enter", "换行"],
  ["Esc", "关闭弹窗 / 取消"],
  ["Ctrl/Cmd + L", "聚焦输入框"],
];

/// The one settings surface for the native page. Everything the page can
/// change lives here; "旧版网页" is an escape hatch, not the place to
/// configure anything.
export function SettingsDialog(props: SettingsProps) {
  const [tab, setTab] = useState<SettingsTab>(props.initialTab ?? "general");
  const [theme, setThemeState] = useState<ThemeMode>(getThemeMode());

  useEffect(() => {
    if (!props.open) return;
    setThemeState(getThemeMode());
    if (props.initialTab) setTab(props.initialTab);
  }, [props.open, props.initialTab]);

  useEffect(() => {
    if (!props.open) return;
    const onKey = (event: KeyboardEvent) => {
      if (event.key === "Escape") props.onClose();
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [props.open, props.onClose]);

  if (!props.open) return null;

  const current = props.state?.model;
  const defaultLabel = props.defaultModel.provider && props.defaultModel.model
    ? `${props.defaultModel.provider}/${props.defaultModel.model}`
    : "跟随 Pi 设置";

  return (
    <div className="pi-modal-backdrop" onMouseDown={(event) => {
      if (event.target === event.currentTarget) props.onClose();
    }}>
      <div className="pi-settings" role="dialog" aria-label="设置">
        <header className="pi-settings-head">
          <div>
            <h2>设置</h2>
            <p>{props.instanceName} · Pi {props.version}</p>
          </div>
          <button type="button" className="pi-icon-btn" onClick={props.onClose} aria-label="关闭">✕</button>
        </header>
        <div className="pi-settings-body">
          <nav className="pi-settings-tabs">
            {TABS.map((item) => (
              <button
                key={item.id}
                type="button"
                className={tab === item.id ? "active" : ""}
                onClick={() => setTab(item.id)}
              >
                {item.label}
              </button>
            ))}
          </nav>
          <div className="pi-settings-content">
            {tab === "general" && (
              <section>
                <h3>外观</h3>
                <label className="pi-field">
                  <span>主题</span>
                  <select
                    value={theme}
                    onChange={(event) => {
                      const mode = event.target.value as ThemeMode;
                      setThemeMode(mode);
                      setThemeState(mode);
                    }}
                  >
                    <option value="auto">跟随系统</option>
                    <option value="light">浅色</option>
                    <option value="dark">深色</option>
                  </select>
                </label>
                <p className="pi-hint">主题与面板一致，只影响这个浏览器。</p>

                <h3>会话</h3>
                <p className="pi-hint">
                  打开页面会恢复最近的会话；需要新的上下文时用左栏的「新建」。
                  Pi 会话由实例 home 维护，TUI 与这里共用同一批历史。
                </p>

                <h3>语言</h3>
                <div className="pi-readonly">简体中文（界面） · 模型回复保持原文</div>
              </section>
            )}

            {tab === "models" && (
              <section>
                <h3>账户注入</h3>
                {props.account ? (
                  <div className="pi-card">
                    <div className="pi-card-title">{props.account.label}</div>
                    <div className="pi-card-meta">
                      {props.account.vendor} · {props.account.protocol ?? "openai-completions"}
                      {props.account.model ? ` · 默认 ${props.account.model}` : " · 未设默认模型"}
                    </div>
                    <p className="pi-hint">
                      密钥只在 Pi 进程的环境里，不写进会话目录。要换账户请回面板的「账户」页，
                      回来点「重新注入」。
                    </p>
                  </div>
                ) : (
                  <div className="pi-empty-block">
                    这个实例没有绑定面板账户，Pi 会使用它自己的登录或 <code>auth.json</code>。
                  </div>
                )}

                <div className="pi-field-row">
                  <div>
                    <strong>默认模型</strong>
                    <div className="pi-hint">{defaultLabel}</div>
                  </div>
                  <span className="pi-pill">{current ? `${current.provider}/${current.id}` : "未选择"}</span>
                </div>

                <h3>可用模型</h3>
                {props.models.length === 0 ? (
                  <div className="pi-empty-block">还没有可用模型。先绑定账户并填写默认模型，再回来重新注入。</div>
                ) : (
                  <div className="pi-model-list">
                    {props.models.map((model) => {
                      const isCurrent = current?.provider === model.provider && current?.id === model.id;
                      const isDefault = props.defaultModel.provider === model.provider
                        && props.defaultModel.model === model.id;
                      return (
                        <div className="pi-model-row" key={`${model.provider}/${model.id}`}>
                          <div>
                            <div className="pi-model-name">
                              {model.name || model.id}
                              {isCurrent && <span className="pi-tag">当前</span>}
                              {isDefault && <span className="pi-tag default">默认</span>}
                            </div>
                            <div className="pi-model-meta">
                              {model.provider}/{model.id}
                              {model.contextWindow ? ` · ${formatTokens(model.contextWindow)} 上下文` : ""}
                              {model.reasoning ? " · 思考" : ""}
                            </div>
                          </div>
                          <button
                            type="button"
                            className="pi-btn subtle"
                            disabled={props.busy}
                            onClick={() => props.onSetDefault(model.provider, model.id)}
                          >
                            设为默认
                          </button>
                        </div>
                      );
                    })}
                  </div>
                )}

                <h3>思考档位</h3>
                <div className="pi-pill-row">
                  {props.levels.length === 0 ? <span className="pi-hint">当前模型没有思考档位</span> : null}
                  {props.levels.map((level) => (
                    <span key={level} className={`pi-pill${level === props.state?.thinkingLevel ? " active" : ""}`}>
                      {level}
                    </span>
                  ))}
                </div>
              </section>
            )}

            {tab === "tools" && (
              <section>
                <h3>执行边界</h3>
                <p className="pi-hint">
                  Pi 的工具在当前实例的工作区里执行，权限与 TUI 相同。面板不在这里另加沙箱，
                  也不会把工具输出写进面板日志。
                </p>
                <div className="pi-card">
                  <div className="pi-card-title">危险命令确认</div>
                  <p className="pi-hint">
                    由 Pi 扩展通过 <code>ctx.ui.confirm</code> 发起，原生页面会把它显示成确认弹窗
                    （RPC 的 <code>extension_ui_request</code>）。没有安装对应扩展时，Pi 按自己的策略执行。
                  </p>
                </div>
                <div className="pi-card">
                  <div className="pi-card-title">可写路径</div>
                  <p className="pi-hint">实例工作区与实例 home。Pi 的工具以 agent uid 运行，超出这两个目录的写入取决于宿主权限。</p>
                </div>
              </section>
            )}

            {tab === "shortcuts" && (
              <section>
                <h3>键盘</h3>
                <table className="pi-shortcuts">
                  <tbody>
                    {SHORTCUTS.map(([key, action]) => (
                      <tr key={key}>
                        <td><kbd>{key}</kbd></td>
                        <td>{action}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </section>
            )}

            {tab === "advanced" && (
              <section>
                <h3>运行</h3>
                <div className="pi-kv"><span>实例</span><code>{props.instanceName}</code></div>
                <div className="pi-kv"><span>工作区</span><code>{props.workspace}</code></div>
                <div className="pi-kv"><span>SDK</span><code>{props.sdkVersion || "未知"}</code></div>
                <div className="pi-kv"><span>后端</span><code>pi --mode rpc（面板原生）</code></div>
                <div className="pi-actions">
                  <button type="button" className="pi-btn" onClick={props.onRestart} disabled={props.busy}>
                    重新注入并重启 Pi
                  </button>
                  <button type="button" className="pi-btn subtle" onClick={props.onExport}>
                    导出当前会话 HTML
                  </button>
                  <button type="button" className="pi-btn danger" onClick={props.onStop} disabled={props.busy}>
                    停止 Pi 进程
                  </button>
                </div>

                <h3>旧版入口</h3>
                <p className="pi-hint">
                  旧版 pi-web 仅作为逃生口保留。它需要单独启动，设置也不会从这里迁移过去。
                </p>
                <div className="pi-actions">
                  <button type="button" className="pi-btn subtle" onClick={props.onOpenLegacy}>
                    打开旧版网页
                  </button>
                  <button type="button" className="pi-btn subtle" onClick={props.onOpenPanel}>
                    回到面板
                  </button>
                </div>
                <p className="pi-hint mono">{props.legacyUrl}</p>
              </section>
            )}
          </div>
        </div>
      </div>
    </div>
  );
}

function formatTokens(value: number): string {
  if (value >= 1_000_000) return `${(value / 1_000_000).toFixed(1)}M`;
  if (value >= 1000) return `${Math.round(value / 1000)}K`;
  return String(value);
}
