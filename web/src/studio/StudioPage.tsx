// Studio 主页面——整合进面板的 SPA，不再有自己的登录/主题/布局壳。
// 复用面板的 Decorator、认证、壁纸等基础设施，只保留 Studio 自己的导航和内容区。

import { useEffect, useState } from "react";
import { NavLink, Outlet, useLocation, useNavigate, useParams } from "react-router-dom";
import { StudioProvider, useStudio } from "./StudioContext";
import { ErrorBoundary } from "../components/ErrorBoundary";
import { fmtCents, type Job } from "./studioApi";

// Studio 内部导航（用 emoji 代替图标，避免依赖 Studio 原版的 Icon 组件）
const STUDIO_NAV: { to: string; label: string; icon: string }[] = [
  { to: "", label: "创作", icon: "✏️" },
  { to: "assets", label: "素材", icon: "🖼️" },
  { to: "styles", label: "风格", icon: "🏷️" },
  { to: "queue", label: "队列", icon: "📋" },
];

/** Studio 入口——从面板路由 /studio/:instanceId 进来 */
export function StudioPage() {
  const { instanceId } = useParams<{ instanceId: string }>();
  if (!instanceId) return <div>缺少实例 ID</div>;

  return (
    <StudioProvider instanceId={instanceId} instanceName="HDSL Studio">
      <StudioShell />
    </StudioProvider>
  );
}

/** Studio 布局壳——左侧导航 + 右侧内容区 */
function StudioShell() {
  const { api, instanceName } = useStudio();
  const navigate = useNavigate();
  const location = useLocation();
  const [activeJobs, setActiveJobs] = useState(0);
  const [budget, setBudget] = useState<{ today: number; cap: number } | null>(null);

  // 队列角标
  useEffect(() => {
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
    const es = new EventSource(api.assetUrl("api/job-events/anything?topic=jobs"));
    es.onmessage = () => count();
    return () => es.close();
  }, [api]);

  // 预算用量
  useEffect(() => {
    Promise.all([
      api.get<{ todayCents?: number; totalCents: number }>("usage").then((u) => u.todayCents ?? u.totalCents).catch(() => null),
      api.get<{ agentDailyCapCents?: number }>("manifest").then((m) => m.agentDailyCapCents ?? null).catch(() => null),
    ]).then(([today, cap]) => {
      if (today != null && cap != null) setBudget({ today, cap });
    });
  }, [api]);

  // 当前页面标题
  const currentPath = location.pathname.split("/").slice(-1)[0] || "";
  const title = STUDIO_NAV.find((n) => n.to === currentPath)?.label ?? "创作";

  return (
    <div className="studio-shell" style={{ display: "flex", flex: 1, minHeight: 0 }}>
      {/* 左侧导航 */}
      <nav className="studio-nav" style={{
        width: 200,
        flexShrink: 0,
        display: "flex",
        flexDirection: "column",
        borderRight: "1px solid var(--monet-outline-variant, #ccc)",
        background: "var(--monet-surface-container, #f5f5f5)",
      }}>
        <div style={{ padding: "16px 12px 8px", fontWeight: 600, fontSize: 14 }}>
          {instanceName}
        </div>
        {STUDIO_NAV.map((n) => (
          <StudioNavItem key={n.to} to={n.to} icon={n.icon} badge={n.to === "queue" ? activeJobs : 0}>
            {n.label}
          </StudioNavItem>
        ))}
        <div style={{ flex: 1 }} />
        <StudioNavItem to="settings" icon="⚙️">设置</StudioNavItem>
      </nav>

      {/* 右侧内容区 */}
      <div style={{ flex: 1, display: "flex", flexDirection: "column", minHeight: 0 }}>
        {/* 顶栏 */}
        <header style={{
          height: 48,
          flexShrink: 0,
          display: "flex",
          alignItems: "center",
          padding: "0 16px",
          borderBottom: "1px solid var(--monet-outline-variant, #ccc)",
        }}>
          <span style={{ fontWeight: 500 }}>{title}</span>
          <span style={{ flex: 1 }} />
          {budget && (
            <span style={{ fontSize: 13, color: budget.today > budget.cap * 0.8 ? "var(--monet-error)" : undefined }}>
              今日 <span style={{ fontFamily: "monospace" }}>{fmtCents(budget.today)}</span> / {fmtCents(budget.cap)}
            </span>
          )}
        </header>

        {/* 内容 */}
        <main style={{ flex: 1, minHeight: 0, overflow: "auto" }}>
          <ErrorBoundary>
            <Outlet />
          </ErrorBoundary>
        </main>
      </div>
    </div>
  );
}

function StudioNavItem({
  to,
  icon,
  badge,
  children,
}: {
  to: string;
  icon: string;
  badge?: number;
  children: React.ReactNode;
}) {
  return (
    <NavLink
      to={to}
      end
      className={({ isActive }) =>
        `studio-nav-item${isActive ? " is-active" : ""}`
      }
      style={({ isActive }) => ({
        display: "flex",
        alignItems: "center",
        gap: 8,
        padding: "8px 12px",
        textDecoration: "none",
        color: isActive ? "var(--monet-primary)" : "var(--monet-on-surface)",
        background: isActive ? "var(--monet-primary-container, rgba(0,0,0,0.05))" : "transparent",
        borderLeft: isActive ? "3px solid var(--monet-primary)" : "3px solid transparent",
        fontSize: 14,
      })}
    >
      <span>{icon}</span>
      <span>{children}</span>
      {badge != null && badge > 0 && (
        <span style={{
          marginLeft: "auto",
          background: "var(--monet-error)",
          color: "#fff",
          borderRadius: 10,
          padding: "0 6px",
          fontSize: 11,
          minWidth: 18,
          textAlign: "center",
        }}>
          {badge}
        </span>
      )}
    </NavLink>
  );
}
