// The shell around every signed-in page: sidebar navigation (a drawer on
// narrow screens), a header with the panel's identity, elevation state and
// the user menu.

import React, { useEffect, useState } from "react";
import { NavLink, useNavigate } from "react-router-dom";
import { authApi } from "../api";
import { useSession } from "../state/session";
import { useDeveloper } from "../state/developer";

interface NavItem {
  to: string;
  label: string;
  group: string;
}

const NAV: NavItem[] = [
  { to: "/", label: "总览", group: "面板" },
  { to: "/instances", label: "dsh 实例", group: "Agent" },
  { to: "/brands", label: "品牌实例", group: "Agent" },
  { to: "/chat", label: "聊天", group: "Agent" },
  { to: "/tasks", label: "任务", group: "Agent" },
  { to: "/downloads", label: "下载", group: "运行时" },
  { to: "/node", label: "Node.js", group: "运行时" },
  { to: "/runtime", label: "运行环境", group: "运行时" },
  { to: "/accounts", label: "账户", group: "资源" },
  { to: "/packs", label: "整合包", group: "资源" },
  { to: "/exports", label: "导出", group: "资源" },
  { to: "/transcode", label: "转码", group: "第三方" },
  { to: "/doctor", label: "体检", group: "系统" },
  { to: "/settings", label: "设置", group: "系统" },
];

export function Layout({ children }: { children: React.ReactNode }) {
  const { username, logout } = useSession();
  const { status } = useDeveloper();
  const [drawer, setDrawer] = useState(false);
  const [menu, setMenu] = useState(false);
  const navigate = useNavigate();

  useEffect(() => {
    const close = () => setMenu(false);
    window.addEventListener("click", close);
    return () => window.removeEventListener("click", close);
  }, []);

  const groups: string[] = [];
  NAV.forEach((item) => {
    if (!groups.includes(item.group)) groups.push(item.group);
  });

  const nav = (
    <nav className="nav" onClick={() => setDrawer(false)}>
      <div className="nav-brand">
        <span className="nav-logo" aria-hidden="true">◈</span>
        <span>HDSL-web</span>
      </div>
      {groups.map((group) => (
        <div key={group} className="nav-group">
          <div className="nav-group-title">{group}</div>
          {NAV.filter((item) => item.group === group).map((item) => (
            <NavLink
              key={item.to}
              to={item.to}
              end={item.to === "/"}
              className={({ isActive }) => `nav-link${isActive ? " nav-active" : ""}`}
            >
              {item.label}
            </NavLink>
          ))}
        </div>
      ))}
      <div className="nav-footer">
        <a className="nav-link" href="plain" target="_blank" rel="noopener">纯文本版</a>
      </div>
    </nav>
  );

  return (
    <div className="shell">
      <aside className={`sidebar${drawer ? " sidebar-open" : ""}`}>{nav}</aside>
      {drawer && <div className="sidebar-scrim" onClick={() => setDrawer(false)} />}
      <div className="main">
        <header className="topbar">
          <button className="icon-btn menu-btn" onClick={() => setDrawer(true)} aria-label="菜单">
            ☰
          </button>
          <div className="topbar-title">面板</div>
          <span className="spacer" />
          {status?.elevated && (
            <span className="badge badge-ok" title="开发者提权有效">已提权</span>
          )}
          {!status?.elevated && status?.devPasswordSet && (
            <span className="badge badge-idle" title="需要开发者密码的操作会先提示">未提权</span>
          )}
          <div className="user-menu" onClick={(event) => event.stopPropagation()}>
            <button className="btn btn-sm" onClick={() => setMenu((open) => !open)}>
              {username ?? "…"} ▾
            </button>
            {menu && (
              <div className="user-dropdown">
                <button
                  onClick={async () => {
                    setMenu(false);
                    navigate("/settings/account");
                  }}
                >
                  账户设置
                </button>
                <button
                  onClick={async () => {
                    await logout();
                    navigate("/login");
                  }}
                >
                  退出登录
                </button>
              </div>
            )}
          </div>
        </header>
        <main className="content">{children}</main>
      </div>
    </div>
  );
}

/// Kept next to the shell: the About card data comes from /api/health.
export function useHealth() {
  const [health, setHealth] = useState<{ version: string; java: string; uptimeSec: number } | null>(null);
  useEffect(() => {
    let cancelled = false;
    authApi.health()
      .then((value) => { if (!cancelled) setHealth(value); })
      .catch(() => undefined);
    return () => { cancelled = true; };
  }, []);
  return health;
}
