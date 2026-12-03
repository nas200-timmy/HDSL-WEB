// Studio 主页面——面板 SPA 里的一个功能页。
// 左侧是一整块：顶部 Studio 标识，下面 64px 图标栏 + 240px 二级列表，
// 一条竖线把左区和主内容分开；二级列表按页面换内容（会话/筛选/档案/状态）。

import { useEffect, useState } from "react";
import { NavLink, Outlet, useLocation, useParams } from "react-router-dom";
import { StudioProvider, useStudio, useStudioMobile } from "./StudioContext";
import { ErrorBoundary } from "../components/ErrorBoundary";
import {
  ArchiveIcon, ArrowBackIcon, ArrowForwardIcon, EditIcon, MenuIcon, SettingsIcon,
  StyleIcon, TerminalIcon, TuneIcon,
} from "../components/icons";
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
  const { api, instanceName, setSecondaryHost } = useStudio();
  const location = useLocation();
  const isMobile = useStudioMobile();
  const [activeJobs, setActiveJobs] = useState(0);
  const [budget, setBudget] = useState<{ today: number; cap: number } | null>(null);
  /// 手机端：整个左区（标识 + 图标栏 + 二级列表）变成抽屉。
  const [drawerOpen, setDrawerOpen] = useState(false);
  /// 图标栏收窄到仅图标；hover 时用 tooltip 补文字。
  const [railCompact, setRailCompact] = useState(false);
  /// 二级列表收起成 48px；手机端抽屉里始终保持展开。
  const [secondaryCollapsed, setSecondaryCollapsed] = useState(false);

  useEffect(() => {
    setDrawerOpen(false);
  }, [location.pathname]);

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
  // 手机端抽屉里不折叠二级列表，避免打开抽屉还要再点一次展开。
  const secondaryExpanded = isMobile || !secondaryCollapsed;
  const railIsCompact = !isMobile && railCompact;
  const closeDrawer = () => setDrawerOpen(false);

  return (
    <div className="studio-shell">
      {drawerOpen && <div className="studio-scrim" onClick={closeDrawer} />}

      <div className={`studio-left${drawerOpen ? " is-open" : ""}`}>
        <div className="studio-brand" title={instanceName}>
          <StyleIcon size={20} />
          <span className="studio-brand-text">Studio</span>
        </div>

        <div className="studio-left-body">
          <nav
            className={`studio-rail${railIsCompact ? " is-compact" : ""}`}
            aria-label="Studio 导航"
          >
            {STUDIO_NAV.map((item) => (
              <NavLink
                key={item.to}
                to={item.to}
                end
                data-label={item.label}
                aria-label={item.label}
                onClick={closeDrawer}
                className={({ isActive }) => `studio-rail-item${isActive ? " is-active" : ""}`}
              >
                {item.icon}
                <span className="studio-rail-label">{item.label}</span>
                {item.to === "queue" && activeJobs > 0 && (
                  <span className="studio-rail-badge">{activeJobs}</span>
                )}
              </NavLink>
            ))}
            <span className="studio-rail-spacer" />
            <NavLink
              to="settings"
              data-label="设置"
              aria-label="设置"
              onClick={closeDrawer}
              className={({ isActive }) => `studio-rail-item${isActive ? " is-active" : ""}`}
            >
              <SettingsIcon size={20} />
              <span className="studio-rail-label">设置</span>
            </NavLink>
            <button
              type="button"
              className="studio-rail-toggle"
              aria-label={railCompact ? "展开图标栏" : "收窄图标栏"}
              title={railCompact ? "展开图标栏" : "收窄到仅图标"}
              onClick={() => setRailCompact((compact) => !compact)}
            >
              {railCompact ? <ArrowForwardIcon size={16} /> : <ArrowBackIcon size={16} />}
            </button>
          </nav>

          <aside className={`studio-secondary${secondaryExpanded ? "" : " is-collapsed"}`}>
            {secondaryExpanded ? (
              <>
                <div className="studio-secondary-head">
                  <span className="studio-secondary-title">{title}</span>
                  <button
                    type="button"
                    className="studio-secondary-collapse"
                    aria-label="收起二级列表"
                    title="收起二级列表"
                    onClick={() => setSecondaryCollapsed(true)}
                  >
                    <ArrowBackIcon size={16} />
                  </button>
                </div>
                <div
                  className="studio-secondary-body"
                  ref={setSecondaryHost}
                  onClick={(event) => {
                    // 手机抽屉里点二级列表项（会话/筛选/档案）后直接回主内容；
                    // 输入框和「更多」菜单不关，否则行内重命名/菜单会跟着抽屉消失。
                    if (!isMobile) return;
                    const target = event.target as HTMLElement;
                    if (target.closest("input, select, textarea, .chat-session-more")) return;
                    if (target.closest("button, [role='button']")) setDrawerOpen(false);
                  }}
                />
              </>
            ) : (
              <button
                type="button"
                className="studio-secondary-expand"
                aria-label="展开二级列表"
                title="展开二级列表"
                onClick={() => setSecondaryCollapsed(false)}
              >
                <ArrowForwardIcon size={16} />
              </button>
            )}
          </aside>
        </div>
      </div>

      <div className="studio-main">
        <header className="studio-topbar">
          <button
            type="button"
            className="studio-menu-btn icon-btn"
            aria-label="打开导航"
            aria-expanded={drawerOpen}
            title="打开导航"
            onClick={() => setDrawerOpen(true)}
          >
            <MenuIcon size={20} />
          </button>
          <span className="studio-topbar-title">{title}</span>
          <span className="studio-topbar-spacer" />
          {budget && (
            <span
              className={`studio-budget${budget.today > budget.cap * 0.8 ? " is-near-cap" : ""}`}
              title={`agent 当日花费 ${fmtCents(budget.today)} / 日预算上限 ${fmtCents(budget.cap)}`}
            >
              <span className="studio-budget-label">今日 </span>
              <span className="studio-price">{fmtCents(budget.today)}</span>
              <span className="studio-budget-cap"> / {fmtCents(budget.cap)}</span>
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
