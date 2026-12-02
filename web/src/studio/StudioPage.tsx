// Studio 主页面——面板 SPA 里的一个功能页。
// 导航收成 56px 图标按钮栏：创作/素材/风格/队列 不是每页都需要独立地位，
// 把横向空间让给会话栏与内容。

import { useEffect, useState } from "react";
import { NavLink, Outlet, useLocation, useParams } from "react-router-dom";
import { StudioProvider, useStudio } from "./StudioContext";
import { ErrorBoundary } from "../components/ErrorBoundary";
import { ArchiveIcon, EditIcon, SettingsIcon, StyleIcon, TerminalIcon, TuneIcon } from "../components/icons";
import { fmtCents, type Job } from "./studioApi";

const STUDIO_NAV: { to: string; label: string; icon: React.ReactNode }[] = [
  { to: "", label: "创作", icon: <EditIcon size={20} /> },
  { to: "assets", label: "素材", icon: <ArchiveIcon size={20} /> },
  { to: "styles", label: "风格", icon: <StyleIcon size={20} /> },
  { to: "queue", label: "队列", icon: <TuneIcon size={20} /> },
  { to: "logs", label: "日志", icon: <TerminalIcon size={20} /> },
];

/** Studio 入口——从面板路由 /studio/:instanceId 进来 */
export function StudioPage() {
  const { instanceId } = useParams<{ instanceId: string }>();
  if (!instanceId) return <div className="page-content">缺少实例 ID</div>;

  return (
    <StudioProvider instanceId={instanceId} instanceName="HDSL Studio">
      <StudioShell />
    </StudioProvider>
  );
}

function StudioShell() {
  const { api, instanceName } = useStudio();
  const location = useLocation();
  const [activeJobs, setActiveJobs] = useState(0);
  const [budget, setBudget] = useState<{ today: number; cap: number } | null>(null);

  // 队列角标：活动任务数。SSE 推送时重取。
  useEffect(() => {
    const count = () =>
      api
        .get<Job[]>("jobs?limit=100")
        .then((js) =>
          setActiveJobs(
            (Array.isArray(js) ? js : []).filter((j) =>
              ["QUEUED", "RUNNING", "AWAITING_APPROVAL"].includes(j.state)
            ).length
          )
        )
        .catch(() => {});
    count();
    let source: EventSource | null = null;
    try {
      source = new EventSource(api.assetUrl("api/job-events/anything?topic=jobs"));
      source.onmessage = () => count();
    } catch {
      /* 实例没起时页面自身会显示错误 */
    }
    return () => source?.close();
  }, [api]);

  // 预算用量
  useEffect(() => {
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
  }, [api]);

  const rest = location.pathname.replace(/^.*\/studio\/[^/]+\/?/, "");
  const page = rest.split("/")[0] ?? "";
  const title = STUDIO_NAV.find((n) => n.to === page)?.label ?? (page === "settings" ? "设置" : "创作");

  return (
    <div className="studio-shell">
      <nav className="studio-rail" aria-label="Studio 导航">
        <div className="studio-rail-brand" title={instanceName}>
          <StyleIcon size={18} />
          <span>Studio</span>
        </div>
        {STUDIO_NAV.map((item) => (
          <NavLink
            key={item.to}
            to={item.to}
            end
            aria-label={item.label}
            className={({ isActive }) => `studio-rail-item${isActive ? " is-active" : ""}`}
          >
            {item.icon}
            <span className="studio-rail-label">{item.label}</span>
            {item.to === "queue" && activeJobs > 0 && <span className="studio-rail-badge">{activeJobs}</span>}
          </NavLink>
        ))}
        <span className="studio-rail-spacer" />
        <NavLink
          to="settings"
          aria-label="设置"
          className={({ isActive }) => `studio-rail-item${isActive ? " is-active" : ""}`}
        >
          <SettingsIcon size={20} />
          <span className="studio-rail-label">设置</span>
        </NavLink>
      </nav>

      <div className="studio-main">
        <header className="studio-topbar">
          <span className="studio-topbar-title">{title}</span>
          <span className="studio-topbar-spacer" />
          {budget && (
            <span
              className={`studio-budget${budget.today > budget.cap * 0.8 ? " is-near-cap" : ""}`}
              title="agent 当日花费 / 日预算上限"
            >
              今日 <span className="studio-price">{fmtCents(budget.today)}</span> / {fmtCents(budget.cap)}
            </span>
          )}
        </header>

        <main className="studio-body">
          <ErrorBoundary>
            <Outlet />
          </ErrorBoundary>
        </main>
      </div>
    </div>
  );
}
