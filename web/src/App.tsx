// ---------------------------------------------------------------------------
// App shell: the 40px title bar, the 200px main navigation, wallpaper, and
// page routing. The title bar mirrors the desktop decorator minus the window
// controls, which do not exist on the web (docs/ui-spec.md §1).
// ---------------------------------------------------------------------------

import { useEffect, useState } from "react";
import {
  Link,
  Route,
  Routes,
  useLocation,
  useNavigate,
} from "react-router-dom";
import { Icon } from "./icons";
import { running, useStore, type InstanceRef } from "./store";
import AccountsPage from "./pages/AccountsPage";
import ChatPage from "./pages/ChatPage";
import DownloadPage from "./pages/DownloadPage";
import HomePage from "./pages/HomePage";
import InstanceDetailPage from "./pages/InstanceDetailPage";
import InstancesPage from "./pages/InstancesPage";
import LoginPage from "./pages/LoginPage";
import SettingsPage from "./pages/SettingsPage";
import { useToast } from "./ui";

function titleOf(pathname: string): string | null {
  if (pathname.startsWith("/instances/") && pathname.length > "/instances/".length) return "实例管理";
  if (pathname.startsWith("/instances")) return "实例列表";
  if (pathname.startsWith("/download")) return "下载";
  if (pathname.startsWith("/accounts")) return "账户";
  if (pathname.startsWith("/settings")) return "设置";
  if (pathname.startsWith("/chat")) return "聊天";
  return null;
}

export default function App() {
  const store = useStore();
  const location = useLocation();
  const navigate = useNavigate();
  const toast = useToast();
  const [sidebarOpen, setSidebarOpen] = useState(false);

  useEffect(() => {
    void store.refreshAuth();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  useEffect(() => setSidebarOpen(false), [location.pathname]);

  if (!store.authReady) {
    return <div className="login-page" />;
  }
  if (store.setupRequired || !store.username) {
    return <LoginPage />;
  }

  const subtitle = titleOf(location.pathname);
  const isHome = location.pathname === "/" || subtitle == null;
  const current = store.current;
  const currentState = current?.state ?? "";
  const currentRunning = running(currentState);

  return (
    <div className="app-shell">
      <div className="titlebar">
        {!isHome && (
          <button className="icon-btn big" title="返回" onClick={() => navigate(-1)}>
            <Icon name="ARROW_BACK" size={20} />
          </button>
        )}
        {isHome && (
          <button className="icon-btn big mobile-only" title="菜单" onClick={() => setSidebarOpen((open) => !open)} style={{ display: "none" }}>
            <Icon name="MENU" size={20} />
          </button>
        )}
        <img src="/assets/icon-title.png" width={24} height={24} alt="" />
        <div className="titlebar-title">{subtitle ?? "HDSL-web"}</div>
        {store.devStatus?.elevated && <span className="dev-badge">已提权</span>}
        <div className="spacer" />
        <button
          className="icon-btn big"
          title="退出登录"
          onClick={() => {
            void store.logout().then(() => store.refreshAuth());
            toast("已退出登录");
          }}
        >
          <Icon name="OUTPUT" size={20} />
        </button>
      </div>
      <div className="app-body">
        <div className="app-wallpaper" />
        <div className="app-content">
          <nav className={`sidebar${sidebarOpen ? " open" : ""}`}>
            <div className="side-category">游戏</div>
            <CurrentInstanceItem current={current} running={currentRunning} />
            <NavItem to="/instances" icon="FORMAT_LIST_BULLETED" title="实例列表" subtitle="管理 dsh 与品牌实例" />
            <NavItem to="/download" icon="DOWNLOAD" title="下载" subtitle="安装新实例" />
            <NavItem to="/chat" icon="CHAT" title="聊天" subtitle="多助手 · 流式" />
            <div className="side-category">通用</div>
            <NavItem to="/accounts" icon="PERSON" title="账户" subtitle="供应商与密钥" />
            <NavItem to="/settings" icon="SETTINGS" title="设置" subtitle="面板选项" />
          </nav>
          <div className="main-area">
            <Routes>
              <Route path="/" element={<HomePage />} />
              <Route path="/instances" element={<InstancesPage />} />
              <Route path="/instances/:id" element={<InstanceDetailPage />} />
              <Route path="/download" element={<DownloadPage />} />
              <Route path="/accounts" element={<AccountsPage />} />
              <Route path="/settings/*" element={<SettingsPage />} />
              <Route path="/chat/*" element={<ChatPage />} />
              <Route path="*" element={<HomePage />} />
            </Routes>
          </div>
        </div>
      </div>
    </div>
  );
}

function NavItem({ to, icon, title, subtitle }: { to: string; icon: string; title: string; subtitle?: string }) {
  const location = useLocation();
  const selected = to === "/instances" ? location.pathname.startsWith("/instances") : location.pathname.startsWith(to);
  return (
    <Link to={to} className={`side-item${selected ? " selected" : ""}`}>
      <span className="side-icon">
        <Icon name={icon} size={20} />
      </span>
      <span className="side-text">
        <div className="side-title">{title}</div>
        {subtitle && <div className="side-subtitle">{subtitle}</div>}
      </span>
    </Link>
  );
}

function CurrentInstanceItem({ current, running: isRunning }: { current: InstanceRef | null; running: boolean }) {
  const navigate = useNavigate();
  return (
    <button
      className="side-item"
      onClick={() => navigate(current?.family === "dsh" && current ? `/instances/${current.id}` : "/instances")}
    >
      <span className="side-icon">
        <Icon name={isRunning ? "ROCKET_LAUNCH" : "STADIA_CONTROLLER"} size={20} />
      </span>
      <span className="side-text">
        <div className="side-title">{current ? current.name : "尚无实例"}</div>
        <div className="side-subtitle">
          {current ? `${current.version} · ${current.state.toLowerCase()}` : "安装一个新实例"}
        </div>
      </span>
    </button>
  );
}
