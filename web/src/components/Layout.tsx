import { useState, type ReactNode } from "react";
import { NavLink, useLocation } from "react-router-dom";
import { Icon } from "./Icon";
import { Button, Modal } from "./ui";
import { useDeveloper } from "../state/developer";
import { useSession } from "../state/session";
import { useTheme, type ThemeMode } from "../state/theme";
import { useEvents } from "../state/events";

const navItems = [
  { to: "/", label: "总览", icon: "dashboard", end: true },
  { to: "/instances", label: "实例", icon: "server" },
  { to: "/brands", label: "品牌", icon: "hexagon" },
  { to: "/chat", label: "聊天", icon: "chat" },
  { to: "/accounts", label: "账户", icon: "key" },
  { to: "/system", label: "系统", icon: "activity" },
  { to: "/tasks", label: "任务", icon: "clock" },
  { to: "/settings", label: "设置", icon: "settings" },
  { to: "/doctor", label: "体检", icon: "heart" },
];

const titles: Record<string, string> = {
  "/": "总览",
  "/instances": "dsh 实例",
  "/brands": "品牌实例",
  "/chat": "面板聊天",
  "/accounts": "账户与密钥",
  "/system": "系统监控",
  "/tasks": "任务",
  "/settings": "设置",
  "/doctor": "运行环境体检",
};

function usePageTitle(): string {
  const location = useLocation();
  const path = location.pathname;
  if (path.startsWith("/instances/")) return "实例详情";
  if (path.startsWith("/brands")) return "品牌实例";
  if (path.startsWith("/chat")) return "面板聊天";
  if (path.startsWith("/settings")) return "设置";
  return titles[path] ?? "HDSL Console";
}

export function Layout({ children }: { children: ReactNode }) {
  const [drawerOpen, setDrawerOpen] = useState(false);
  const location = useLocation();
  const title = usePageTitle();
  const { username, logout, healthVersion } = useSession();
  const { connected } = useEvents();
  const dev = useDeveloper();
  const [theme, setTheme] = useTheme();
  const [password, setPassword] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const nextTheme: Record<ThemeMode, ThemeMode> = { dark: "light", light: "system", system: "dark" };
  const themeIcon = theme === "dark" ? "moon" : theme === "light" ? "sun" : "monitor";

  const submitElevation = async () => {
    if (!password) return;
    setBusy(true);
    setError(null);
    try {
      await dev.elevate(password);
      setPassword("");
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="shell">
      <div
        className={`scrim ${drawerOpen ? "show" : ""}`}
        onClick={() => setDrawerOpen(false)}
        aria-hidden="true"
      />
      <aside className={`sidebar ${drawerOpen ? "open" : ""}`}>
        <div className="brand">
          <span className="brand-mark">H</span>
          <div className="brand-copy">
            <strong>HDSL Console</strong>
            <span>v{healthVersion ?? "…"}</span>
          </div>
        </div>
        <nav className="nav" onClick={() => setDrawerOpen(false)}>
          {navItems.map((item) => (
            <NavLink
              key={item.to}
              to={item.to}
              end={item.end}
              className={({ isActive }) => `nav-item ${isActive ? "active" : ""}`}
            >
              <Icon name={item.icon} size={19} />
              <span>{item.label}</span>
            </NavLink>
          ))}
        </nav>
        <div className="sidebar-foot">
          <div className={`link-state ${connected ? "on" : ""}`}>
            <span className="pulse" />
            {connected ? "实时通道已连接" : "实时通道重连中"}
          </div>
          <button
            type="button"
            className={`dev-chip ${dev.status?.elevated ? "elevated" : ""}`}
            onClick={() => (dev.status?.elevated ? dev.revoke() : dev.askElevation())}
            title={dev.status?.elevated ? "点击退出开发者模式" : "输入开发者密码"}
          >
            <Icon name={dev.status?.elevated ? "shield" : "lock"} size={16} />
            <span>{dev.status?.elevated ? "开发者模式" : "标准权限"}</span>
          </button>
        </div>
      </aside>

      <div className="main">
        <header className="topbar">
          <button type="button" className="icon-btn menu-btn" onClick={() => setDrawerOpen(true)} aria-label="打开菜单">
            <Icon name="menu" size={20} />
          </button>
          <div className="topbar-title">
            <span className="topbar-section">面板</span>
            <Icon name="chevronRight" size={14} />
            <strong>{title}</strong>
          </div>
          <div className="topbar-actions">
            <button
              type="button"
              className="icon-btn"
              title={`主题：${theme}`}
              aria-label="切换主题"
              onClick={() => setTheme(nextTheme[theme])}
            >
              <Icon name={themeIcon} size={18} />
            </button>
            <span className="user-pill" title={username ?? ""}>
              <Icon name="user" size={15} />
              {username ?? "未登录"}
            </span>
            <button type="button" className="icon-btn" title="退出登录" aria-label="退出登录" onClick={() => void logout()}>
              <Icon name="logout" size={18} />
            </button>
          </div>
        </header>
        <main className="content" key={location.pathname.split("/").slice(0, 3).join("/")}>
          {children}
        </main>
      </div>

      <Modal
        open={dev.elevationPrompt != null}
        title="进入开发者模式"
        subtitle={dev.elevationPrompt ?? undefined}
        onClose={dev.closePrompt}
        footer={
          <>
            <Button variant="ghost" onClick={dev.closePrompt}>取消</Button>
            <Button variant="primary" loading={busy} onClick={() => void submitElevation()} disabled={!password}>
              验证
            </Button>
          </>
        }
      >
        {!dev.status?.devPasswordSet ? (
          <div className="note note-warning">
            <Icon name="warning" size={16} />
            <span>还没有设置开发者密码。请先到「设置 → 安全」里设置，再回来提权。</span>
          </div>
        ) : !dev.status?.https ? (
          <div className="note note-warning">
            <Icon name="warning" size={16} />
            <span>当前不是 HTTPS。开发者模式只作为第二因子，终端等能力仍不可用。</span>
          </div>
        ) : null}
        <label className="field">
          <span className="field-label">开发者密码</span>
          <input
            className="input"
            type="password"
            autoFocus
            value={password}
            onChange={(event) => setPassword(event.target.value)}
            onKeyDown={(event) => event.key === "Enter" && void submitElevation()}
            placeholder="输入开发者密码"
          />
        </label>
        {error && <div className="field-error">{error}</div>}
      </Modal>
    </div>
  );
}
