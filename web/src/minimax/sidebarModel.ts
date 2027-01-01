import type { SessionItem } from "./types";

export interface SidebarProjectGroup {
  workspace: string;
  label: string;
  items: SessionItem[];
}

export interface SidebarSections {
  pinned: SessionItem[];
  recent: SessionItem[];
  projects: SidebarProjectGroup[];
  archived: SessionItem[];
}

export function sessionActivityTime(s: SessionItem): number {
  return s.lastActiveAt || s.updatedAt || s.createdAt || 0;
}

export function sortSessionsByActivity(list: SessionItem[]): SessionItem[] {
  return [...list].sort((a, b) => {
    const diff = sessionActivityTime(b) - sessionActivityTime(a);
    return diff !== 0 ? diff : a.sessionId.localeCompare(b.sessionId);
  });
}

export function workspaceShortName(workspace: string): string {
  const cleaned = workspace.replace(/\\/g, "/").replace(/\/+$/, "");
  if (!cleaned) return "未指定目录";
  const parts = cleaned.split("/").filter(Boolean);
  return parts[parts.length - 1] || cleaned;
}

export function formatSidebarTime(ts: number, now: number = Date.now()): string {
  if (!ts || !Number.isFinite(ts)) return "";
  const d = new Date(ts);
  const n = new Date(now);
  const pad = (x: number) => String(x).padStart(2, "0");
  const sameDay = d.getFullYear() === n.getFullYear() && d.getMonth() === n.getMonth() && d.getDate() === n.getDate();
  if (sameDay) return `${pad(d.getHours())}:${pad(d.getMinutes())}`;
  const yesterday = new Date(n.getFullYear(), n.getMonth(), n.getDate() - 1);
  if (d.getFullYear() === yesterday.getFullYear() && d.getMonth() === yesterday.getMonth() && d.getDate() === yesterday.getDate()) {
    return "昨天";
  }
  return `${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
}

export function buildSidebarSections(sessions: SessionItem[], rawQuery: string): SidebarSections {
  const q = rawQuery.trim().toLowerCase();
  const matches = (s: SessionItem) => {
    if (!q) return true;
    return (
      (s.title || "").toLowerCase().includes(q)
      || (s.workspaceDir || "").toLowerCase().includes(q)
      || s.sessionId.toLowerCase().includes(q)
    );
  };

  const filtered = sessions.filter(matches);
  const active = filtered.filter((s) => !s.archived);
  const archived = sortSessionsByActivity(filtered.filter((s) => s.archived));
  const pinned = sortSessionsByActivity(active.filter((s) => s.pinned));
  const rest = active.filter((s) => !s.pinned);

  const projectMap = new Map<string, SessionItem[]>();
  for (const s of rest) {
    const key = (s.workspaceDir || "").trim() || "__no_workspace__";
    const arr = projectMap.get(key);
    if (arr) arr.push(s);
    else projectMap.set(key, [s]);
  }
  const projects: SidebarProjectGroup[] = [...projectMap.entries()]
    .map(([workspace, items]) => {
      const sorted = sortSessionsByActivity(items);
      return {
        workspace: workspace === "__no_workspace__" ? "" : workspace,
        label: workspace === "__no_workspace__" ? "未指定目录" : workspaceShortName(workspace),
        items: sorted,
      };
    })
    .sort((a, b) => {
      const ta = sessionActivityTime(a.items[0]);
      const tb = sessionActivityTime(b.items[0]);
      return tb - ta || a.label.localeCompare(b.label, "zh-CN");
    });

  const labelCounts = new Map<string, number>();
  for (const p of projects) labelCounts.set(p.label, (labelCounts.get(p.label) || 0) + 1);
  for (const p of projects) {
    if (p.label && (labelCounts.get(p.label) || 0) > 1 && p.workspace) {
      const parts = p.workspace.replace(/\\/g, "/").split("/").filter(Boolean);
      if (parts.length >= 2) p.label = `${parts[parts.length - 2]}/${parts[parts.length - 1]}`;
    }
  }

  return { pinned, recent: sortSessionsByActivity(rest), projects, archived };
}
