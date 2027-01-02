import {
  Activity,
  Bell,
  CircleGauge,
  Monitor,
  Moon,
  Palette,
  Play,
  RefreshCw,
  Square,
  Sun,
  Timer,
  X,
} from "lucide-react";
import type { BrowserNotificationControls } from "../hooks/useTaskNotifications";
import type { ThemePreference } from "../hooks/useTheme";

export type ResourceUsage = {
  rss: number;
  heapUsed: number;
  heapTotal: number;
  heapLimit: number;
  external: number;
  codexRss: number | null;
  totalRss: number;
  uptime: number;
  clients?: number;
  childRss?: number | null;
  processCount?: number | null;
  eventBytes?: number;
  queued?: number;
};
export type ThreadUsage = {
  total: {
    totalTokens: number;
    inputTokens: number;
    cachedInputTokens: number;
    outputTokens: number;
    reasoningOutputTokens: number;
  };
  last: {
    totalTokens: number;
    inputTokens: number;
    cachedInputTokens: number;
    outputTokens: number;
    reasoningOutputTokens: number;
  };
  modelContextWindow: number | null;
};
export type CompactionStatus = { status: "running" | "completed"; at?: number } | null;

const bytes = (value?: number | null) =>
  value == null
    ? "Unavailable"
    : `${(value / 1024 / 1024).toFixed(value >= 100 * 1024 * 1024 ? 0 : 1)} MB`;
const number = (value?: number | null) =>
  value == null
    ? "Unavailable"
    : new Intl.NumberFormat(undefined, {
        notation: value > 999999 ? "compact" : "standard",
        maximumFractionDigits: 1,
      }).format(value);
const duration = (seconds?: number) => {
  const value = Math.max(0, Math.floor(seconds || 0));
  const hours = Math.floor(value / 3600);
  const minutes = Math.floor((value % 3600) / 60);
  return hours ? `${hours}h ${minutes}m` : `${minutes}m`;
};
const Meter = ({ value }: { value: number }) => (
  <span className="usage-meter">
    <i style={{ width: `${Math.max(0, Math.min(100, value))}%` }} />
  </span>
);

export function SettingsDrawer({
  close,
  meta,
  connected,
  resources,
  account,
  threadUsage,
  active,
  notifications,
  theme,
  changeTheme,
  runtimeAction,
}: {
  close: () => void;
  meta: any;
  connected: boolean;
  resources: ResourceUsage | null;
  account: any;
  threadUsage: ThreadUsage | null;
  active: boolean;
  notifications: BrowserNotificationControls;
  theme: ThemePreference;
  changeTheme: (theme: ThemePreference) => void;
  runtimeAction: (action: "start" | "stop" | "restart") => void;
}) {
  const summary = account?.usage?.summary;
  const limits = account?.rateLimits?.rateLimitsByLimitId?.codex || account?.rateLimits?.rateLimits;
  const rates = [
    { window: limits?.primary, label: "5 小时限额" },
    { window: limits?.secondary, label: "每周限额" },
  ].filter((item): item is { window: any; label: string } => Boolean(item.window));
  const contextPercent = threadUsage?.modelContextWindow
    ? (threadUsage.last.inputTokens / threadUsage.modelContextWindow) * 100
    : null;
  return (
    <div
      className="drawer-layer settings-layer"
      onMouseDown={(event) => event.target === event.currentTarget && close()}
    >
      <section className="settings">
        <header>
          <div>
            <span>Codex</span>
            <b>设置与用量</b>
          </div>
          <button className="icon-button" aria-label="关闭设置" onClick={close}>
            <X />
          </button>
        </header>
        <div className="settings-scroll">
          <section className="settings-section appearance-settings">
            <h3 id="appearance-heading">
              <Palette />
              外观</h3>
            <div className="theme-options" role="group" aria-labelledby="appearance-heading">
              {(
                [
                  { value: "light", label: "浅色", icon: Sun },
                  { value: "dark", label: "深色", icon: Moon },
                  { value: "system", label: "跟随系统", icon: Monitor },
                ] as const
              ).map(({ value, label, icon: Icon }) => (
                <button
                  key={value}
                  type="button"
                  aria-pressed={theme === value}
                  onClick={() => changeTheme(value)}
                >
                  <Icon aria-hidden="true" />
                  {label}
                </button>
              ))}
            </div>
            <p>界面外观跟随系统设置，你的选择会保存在当前浏览器中。</p>
          </section>
          <section className="settings-section notification-settings">
            <h3>
              <Bell />
              任务通知</h3>
            <p>
              {
                {
                  granted:
                    "已开启。本页面保持打开时，任务完成、提问和审批都会推送通知。",
                  default: "允许浏览器推送任务进度与请求通知。",
                  denied:
                    "已被拦截。请在浏览器站点设置中允许通知。",
                  insecure:
                    "通知需要 HTTPS 或 localhost，请通过 HTTPS 访问本站以开启。",
                  unsupported: "当前浏览器不支持桌面通知。",
                }[notifications.status]
              }
            </p>
            {notifications.error && <p role="status">{notifications.error}</p>}
            {notifications.status === "default" && (
              <button
                className="notification-enable"
                disabled={notifications.requesting}
                onClick={() => void notifications.requestPermission()}
              >
                {notifications.requesting ? "等待授权中…" : "开启通知"}
              </button>
            )}
            {notifications.status === "granted" && (
              <button className="notification-enable" onClick={notifications.sendTest}>
                发送测试通知</button>
            )}
          </section>
          <section className="settings-section runtime-controls">
            <h3>
              <Activity />
              Codex 运行时</h3>
            {meta.runtime?.queued > 0 && (
              <p>
                {meta.runtime.queued} 个任务排队中 · 并发上限 {meta.runtime.maxConcurrentTurns || 1}
              </p>
            )}
            <div className="runtime-card">
              <div>
                <span className={`badge ${meta.codexStatus}`}>
                  {meta.runtime?.busy ? "busy" : meta.codexStatus}
                </span>
                <small>
                  {meta.codexStatus === "stopped"
                    ? "Codex 已停止，文件仍可浏览。"
                    : meta.codexStatus === "error"
                      ? meta.runtime?.lastError || "服务进程意外退出。"
                      : `PID ${meta.runtime?.pid || "–"}${meta.runtime?.startedAt ? ` · 启动于 ${new Date(meta.runtime.startedAt).toLocaleTimeString()}` : ""}`}
                </small>
              </div>
              <div className="runtime-actions">
                {meta.codexStatus === "stopped" || meta.codexStatus === "error" ? (
                  <button className="primary" onClick={() => runtimeAction("start")}>
                    <Play />
                    启动</button>
                ) : (
                  <button onClick={() => runtimeAction("stop")}>
                    <Square />
                    停止</button>
                )}
                <button onClick={() => runtimeAction("restart")}>
                  <RefreshCw />
                  重启</button>
              </div>
            </div>
          </section>
          <section className="settings-section">
            <h3>
              <Activity />
              资源<small>实时</small>
            </h3>
            {resources ? (
              <div className="resource-card">
                <div className="resource-total">
                  <span>
                    <small>进程树常驻内存</small>
                    <b>{bytes(resources.totalRss)}</b>
                  </span>
                  <em>
                    {resources.processCount == null
                      ? "进程树信息不可用"
                      : `${resources.processCount} 个进程`}{" "}
                    · 已运行 {duration(resources.uptime)}
                  </em>
                </div>
                <div className="resource-grid">
                  <div>
                    <small>运行内存</small>
                    <b>{bytes(resources.rss)}</b>
                  </div>
                  <div>
                    <small>Codex 内存占用</small>
                    <b>{bytes(resources.codexRss)}</b>
                  </div>
                  <div>
                    <small>工具与子进程</small>
                    <b>{bytes(resources.childRss)}</b>
                  </div>
                  <div>
                    <small>事件缓冲</small>
                    <b>{bytes(resources.eventBytes)}</b>
                  </div>
                  <div>
                    <small>Node 堆内存</small>
                    <b>
                      {bytes(resources.heapUsed)} / {bytes(resources.heapLimit)}
                    </b>
                    <Meter value={(resources.heapUsed / resources.heapLimit) * 100} />
                  </div>
                  <div>
                    <small>外部缓冲</small>
                    <b>{bytes(resources.external)}</b>
                  </div>
                </div>
              </div>
            ) : (
              <div className="settings-empty">正在等待资源指标…</div>
            )}
          </section>
          <section className="settings-section">
            <h3>
              <CircleGauge />
              上下文窗口</h3>
            {active ? (
              threadUsage ? (
                <div className="context-card">
                  <div className="context-primary">
                    <span>
                      <small>上一轮上下文占用</small>
                      <b>
                        {number(threadUsage.last.inputTokens)}
                        {threadUsage.modelContextWindow
                          ? ` / ${number(threadUsage.modelContextWindow)}`
                          : " tokens"}
                      </b>
                    </span>
                    {contextPercent != null && <em>{contextPercent.toFixed(1)}%</em>}
                  </div>
                  {contextPercent != null && <Meter value={contextPercent} />}
                  <div className="context-details">
                    <span>
                      本对话累计 Token<b>{number(threadUsage.total.totalTokens)}</b>
                    </span>
                    <span>
                      最近输出<b>{number(threadUsage.last.outputTokens)}</b>
                    </span>
                    <span>
                      推理强度<b>{number(threadUsage.last.reasoningOutputTokens)}</b>
                    </span>
                  </div>
                </div>
              ) : (
                <div className="settings-empty">
                  Token 用量将在下一轮模型回复后显示。</div>
              )
            ) : (
              <div className="settings-empty">选择一个会话以查看其上下文占用。</div>
            )}
          </section>
          <section className="settings-section">
            <h3>
              <Timer />
              账户用量</h3>
            {account?.unavailable ? (
              <div className="settings-empty">当前认证方式下不可用。</div>
            ) : summary || rates.length ? (
              <div className="account-card">
                {rates.map(({ window, label }) => (
                  <div className="rate-usage" key={label}>
                    <span>
                      <small>{label}</small>
                      <b>已用 {window.usedPercent.toFixed(0)}%</b>
                    </span>
                    <Meter value={window.usedPercent} />
                    <em>
                      {window.resetsAt
                        ? `重置时间 ${new Date(window.resetsAt * 1000).toLocaleString()}`
                        : `统计周期 ${window.windowDurationMins || "–"} 分钟`}
                    </em>
                  </div>
                ))}
                <div className="account-grid">
                  <div>
                    <small>累计 Token 数</small>
                    <b>{number(summary?.lifetimeTokens)}</b>
                  </div>
                  <div>
                    <small>单日峰值</small>
                    <b>{number(summary?.peakDailyTokens)}</b>
                  </div>
                  <div>
                    <small>当前连续天数</small>
                    <b>
                      {summary?.currentStreakDays == null
                        ? "Unavailable"
                        : `${summary.currentStreakDays} days`}
                    </b>
                  </div>
                  <div>
                    <small>最长单轮耗时</small>
                    <b>
                      {summary?.longestRunningTurnSec == null
                        ? "Unavailable"
                        : duration(summary?.longestRunningTurnSec)}
                    </b>
                  </div>
                </div>
              </div>
            ) : (
              <div className="settings-empty">正在加载账户用量…</div>
            )}
          </section>
          <section className="settings-section system-details">
            <h3>跟随系统</h3>
            <dl>
              <div>
                <dt>工作区</dt>
                <dd>{meta.workspace || "未选择"}</dd>
              </div>
              <div>
                <dt>Codex 状态</dt>
                <dd>
                  <span className={`badge ${meta.codexStatus}`}>{meta.codexStatus}</span>
                </dd>
              </div>
              <div>
                <dt>版本</dt>
                <dd>{meta.codexVersion}</dd>
              </div>
              <div>
                <dt>连接</dt>
                <dd>{connected ? "SSE 已连接" : "未连接"}</dd>
              </div>
              <div>
                <dt>基础路径</dt>
                <dd>{meta.basePath}</dd>
              </div>
            </dl>
          </section>
        </div>
      </section>
    </div>
  );
}
