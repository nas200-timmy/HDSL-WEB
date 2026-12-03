import { useEffect, useState } from "react";
import { NavLink, Outlet, useLocation, useNavigate } from "react-router-dom";
import { api, fmtCents, Job } from "./api";
import Icon, { IconName } from "./components/ui/Icon";

// 布局壳（docs/studio.md §9.3）：左栏 240 固定不折叠；顶栏只有两样——
// 当前位置与预算用量（等宽）。检查器是各页面自己的右栏（素材页 320）。
const NAV: { to: string; label: string; icon: IconName }[] = [
  { to: "/", label: "创作", icon: "pen" },
  { to: "/assets", label: "素材", icon: "image" },
  { to: "/styles", label: "风格", icon: "tag" },
  { to: "/queue", label: "队列", icon: "layers" },
];

export default function App() {
  const navigate = useNavigate();
  const location = useLocation();
  const [ready, setReady] = useState(false);
  const [activeJobs, setActiveJobs] = useState(0);
  const [wallpaper, setWallpaper] = useState<string | null>(null);
  const [budget, setBudget] = useState<{ today: number; cap: number } | null>(null);

  useEffect(() => {
    api
      .get<{ authenticated: boolean; setupRequired: boolean }>("auth/me")
      .then((me) => {
        if (me.setupRequired) navigate("/setup", { replace: true });
        else if (!me.authenticated) navigate("/login", { replace: true });
        setReady(true);
      })
      .catch(() => {
        navigate("/login", { replace: true });
        setReady(true);
      });
  }, [navigate]);

  // 工作台背景：与登录页共用「外观」里的图（面板式装饰感）。
  useEffect(() => {
    const load = () => {
      fetch("api/appearance/background", { credentials: "same-origin" })
        .then((r) => {
          if (r.ok) {
            setWallpaper(`api/appearance/background?t=${Date.now()}`);
            document.body.classList.add("app-has-wallpaper");
          } else {
            setWallpaper(null);
            document.body.classList.remove("app-has-wallpaper");
          }
        })
        .catch(() => {});
    };
    load();
    window.addEventListener("studio:appearance-changed", load);
    return () => {
      window.removeEventListener("studio:appearance-changed", load);
      document.body.classList.remove("app-has-wallpaper");
    };
  }, []);

  // 队列角标：活动任务数（排队/运行/待审批）。SSE 推送时重取。
  useEffect(() => {
    if (!ready) return;
    const count = () =>
      api
        .get<Job[]>("jobs?limit=100")
        .then((js) =>
          setActiveJobs(
            js.filter((j) => ["QUEUED", "RUNNING", "AWAITING_APPROVAL"].includes(j.state)).length
          )
        )
        .catch(() => {});
    count();
    const es = new EventSource("api/job-events/anything?topic=jobs");
    es.onmessage = () => count();
    return () => es.close();
  }, [ready]);

  // 预算用量（顶栏右侧，§9.3）：今日花费 / agent 日上限。
  useEffect(() => {
    if (!ready) return;
    Promise.all([
      api
        .get<{ todayCents?: number; totalCents: number }>("usage")
        .then((u) => u.todayCents ?? u.totalCents)
        .catch(() => null),
      api
        .get<{ agentDailyCapCents?: number }>("manifest")
        .then((m) => m.agentDailyCapCents ?? null)
        .catch(() => null),
    ]).then(([today, cap]) => {
      if (today != null && cap != null) setBudget({ today, cap });
    });
  }, [ready]);

  const title =
    location.pathname === "/"
      ? "创作"
      : location.pathname.startsWith("/settings")
        ? "设置"
        : (NAV.find((n) => n.to !== "/" && location.pathname.startsWith(n.to))?.label ?? "创作");

  if (!ready) return <div className="loading-block fill" />;

  return (
    <div className={`shell${location.pathname === "/" ? " is-chat" : ""}`}>
      {wallpaper && (
        <div className="app-wallpaper" style={{ backgroundImage: `url(${wallpaper})` }} aria-hidden="true" />
      )}
      <nav className="shell-nav">
        <div className="nav-brand">
          <span className="brand-mark">HDSL Studio</span>
          <span className="brand-tag">暗房</span>
        </div>
        {NAV.map((n) => (
          <NavItem key={n.to} to={n.to} icon={n.icon} badge={n.to === "/queue" ? activeJobs : 0}>
            {n.label}
          </NavItem>
        ))}
        <div className="nav-spacer" />
        <NavItem to="/settings" icon="sliders">
          设置
        </NavItem>
      </nav>
      <div className="shell-main">
        <header className="topbar">
          <span className="topbar-title">{title}</span>
          <span className="topbar-spacer" />
          {budget && (
            <span
              className={`budget${budget.today > budget.cap * 0.8 ? " is-near-cap" : ""}`}
              title="agent 当日花费 / 日预算上限"
            >
              今日 <span className="price">{fmtCents(budget.today)}</span> / {fmtCents(budget.cap)}
            </span>
          )}
        </header>
        <main className="page-content">
          <Outlet />
        </main>
      </div>
    </div>
  );
}

function NavItem({
  to,
  icon,
  badge,
  children,
}: {
  to: string;
  icon: IconName;
  badge?: number;
  children: React.ReactNode;
}) {
  return (
    <NavLink to={to} end={to === "/"} className={({ isActive }) => `nav-item${isActive ? " is-active" : ""}`}>
      <Icon name={icon} />
      <span>{children}</span>
      {badge != null && badge > 0 && <span className="nav-badge">{badge}</span>}
    </NavLink>
  );
}
