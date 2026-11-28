import { useEffect, useState, type ReactNode } from "react";
import { Link, NavLink, useLocation, useNavigate } from "react-router-dom";
import { accountsApi } from "../api";
import { Icon } from "./Icon";
import { Button, Modal } from "./ui";
import { useDeveloper } from "../state/developer";
import { useSession } from "../state/session";
import { useTheme, type ThemeMode } from "../state/theme";
import { useEvents } from "../state/events";
import { useCurrentInstance } from "../state/current";
import { useAsync } from "../lib/hooks";

const gameItems = [
  { to: "/instances", label: "实例列表", icon: "server" },
  { to: "/brands", label: "品牌实例", icon: "hexagon" },
  { to: "/downloads", label: "下载", icon: "download" },
];

const generalItems = [
  { to: "/chat", label: "聊天", icon: "chat" },
  { to: "/tasks", label: "任务", icon: "clock" },
  { to: "/system", label: "系统监控", icon: "activity" },
  { to: "/settings", label: "设置", icon: "settings" },
  { to: "/doctor", label: "环境体检", icon: "heart" },
];

const titles: Record<string, string> = {
  "/": "主页",
  "/instances": "实例列表",
  "/downloads": "下载",
  "/brands": "品牌实例",
  "/chat": "聊天",
  "/accounts": "账户",
  "/system": "系统监控",
  "/tasks": "任务",
  "/settings": "设置",
  "/doctor": "环境体检",
};

function usePageTitle(): string {
  const location = useLocation();
  const path = location.pathname;
  if (path.startsWith("/instances/")) return "实例管理";
  if (path.startsWith("/brands")) return "品牌实例";
  if (path.startsWith("/chat")) return "聊天";
  if (path.startsWith("/settings")) return "设置";
  return titles[path] ?? "HDSL-web";
}

export function Layout({ children }: { children: ReactNode }) {
  const [drawerOpen, setDrawerOpen] = useState(false);
  const location = useLocation();
  const navigate = useNavigate();
  const title = usePageTitle();
  const { username, logout, healthVersion } = useSession();
  const { connected, on } = useEvents();
  const current = useCurrentInstance();
  const dev = useDeveloper();
  const [theme, setTheme] = useTheme();
  const [password, setPassword] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const accounts = useAsync(() => accountsApi.list().then((r) => r.accounts), []);
  useEffect(
    () => on((event) => event.type === "accounts-changed" && void accounts.refresh()),
    [on, accounts.refresh],
  );
  const account = accounts.data?.[0];

  const nextTheme: Record<ThemeMode, ThemeMode> = { dark: "light", light: "system", system: "dark" };
  const themeIcon = theme === "dark" ? "moon" : theme === "light" ? "sun" : "monitor";
  const isHome = location.pathname === "/";

  const goBack = () => {
    if (isHome) return;
    if (window.history.length > 1) navigate(-1);
    else navigate("/");
  };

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
        <Link className="brand" to="/" onClick={() => setDrawerOpen(false)}>
          <span className="brand-mark">H</span>
          <div className="brand-copy">
            <strong>HDSL-web</strong>
            <span>v{healthVersion ?? "…"}</span>
          </div>
        </Link>

        <div className="side-scroll" onClick={() => setDrawerOpen(false)}>
          <div className="side-section">账户</div>
          <Link to="/accounts" className="side-account">
            <span className="side-avatar">{(account?.label || username || "?").slice(0, 1).toUpperCase()}</span>
            <span className="side-account-copy">
              <strong>{account?.label || account?.name || username || "未登录"}</strong>
              <span>{account ? account.vendor || "供应商账户" : "添加一个账户"}</span>
            </span>
            <Icon name="chevronRight" size={14} />
          </Link>

          <div className="side-section">游戏</div>
          {current.current ? (
            <div className="side-current">
              <Link className="side-current-main" to={`/instances/${encodeURIComponent(current.current.id)}`}>
                <span className={`side-instance-icon state-${current.current.state.toLowerCase()}`}>
                  <Icon name="server" size={17} />
                </span>
                <span className="side-current-copy">
                  <strong>{current.current.name}</strong>
                  <span>v{current.current.version}</span>
                </span>
                <span
                  className={`state-dot state-${current.current.state.toLowerCase()}`}
                  title={current.current.state}
                />
              </Link>
              {current.instances.length > 1 && (
                <select
                  className="side-current-select"
                  aria-label="切换当前实例"
                  value={current.current.id}
                  onChange={(event) => current.select(event.target.value)}
                >
                  {current.instances.map((instance) => (
                    <option key={instance.id} value={instance.id}>
                      {instance.name} · v{instance.version}
                    </option>
                  ))}
                </select>
              )}
            </div>
          ) : (
            <Link to="/instances?create=1" className="side-current side-current-empty">
              <span className="side-instance-icon"><Icon name="plus" size={17} /></span>
              <span className="side-current-copy">
                <strong>尚无实例</strong>
                <span>安装一个新实例</span>
              </span>
            </Link>
          )}

          <nav className="nav">
            {gameItems.map((item) => (
              <NavLink
                key={item.to}
                to={item.to}
                className={({ isActive }) => `nav-item ${isActive ? "active" : ""}`}
              >
                <Icon name={item.icon} size={18} />
                <span>{item.label}</span>
              </NavLink>
            ))}
          </nav>

          <div className="side-section">通用</div>
          <nav className="nav">
            {generalItems.map((item) => (
              <NavLink
                key={item.to}
                to={item.to}
                className={({ isActive }) => `nav-item ${isActive ? "active" : ""}`}
              >
                <Icon name={item.icon} size={18} />
                <span>{item.label}</span>
              </NavLink>
            ))}
          </nav>
        </div>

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
        <header className="titlebar">
          <button
            type="button"
            className="titlebar-btn menu-btn"
            onClick={() => setDrawerOpen(true)}
            aria-label="打开菜单"
          >
            <Icon name="menu" size={20} />
          </button>
          <button
            type="button"
            className="titlebar-btn"
            onClick={goBack}
            disabled={isHome}
            aria-label="返回"
            title="返回"
          >
            <Icon name="arrowLeft" size={19} />
          </button>
          <Link className="titlebar-btn" to="/" aria-label="主页" title="主页">
            <Icon name="home" size={19} />
          </Link>
          <strong className="titlebar-title">{title}</strong>
          <span className="titlebar-spacer" />
          <span className="titlebar-conn" title={connected ? "实时通道已连接" : "实时通道重连中"}>
            <span className={`pulse ${connected ? "on" : ""}`} />
            <span>{connected ? "实时" : "重连"}</span>
          </span>
          <button
            type="button"
            className="titlebar-btn"
            title={`主题：${theme}`}
            aria-label="切换主题"
            onClick={() => setTheme(nextTheme[theme])}
          >
            <Icon name={themeIcon} size={18} />
          </button>
          <span className="titlebar-user" title={username ?? ""}>
            <Icon name="user" size={15} />
            {username ?? "未登录"}
          </span>
          <button
            type="button"
            className="titlebar-btn"
            title="退出登录"
            aria-label="退出登录"
            onClick={() => void logout()}
          >
            <Icon name="logout" size={18} />
          </button>
        </header>
        <main
          className={`content ${isHome ? "home-content" : ""}`}
          key={location.pathname.split("/").slice(0, 3).join("/")}
        >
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
