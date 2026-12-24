import { NextResponse } from "next/server";
import { statSync, type Stats } from "fs";
import { isAbsolute, resolve } from "path";
import { isHomeRelative } from "@/lib/directory-browser";
import { allowFileRoot } from "@/lib/file-access";
import { errorMessage } from "@/lib/errors";
import { cwdMissingBody } from "@/lib/missing-cwd";
import { projectIdentityKey } from "@/lib/project-identity";
import { resolveProject } from "@/lib/worktree";
import { isPanelAllowedPath, panelHomeRoot } from "@/lib/panel-headless";

function normalizeCwd(cwd: string): string {
  const home = panelHomeRoot();
  if (cwd === "~") return home;
  if (isHomeRelative(cwd)) return resolve(home, cwd.slice(2));
  return isAbsolute(cwd) ? cwd : resolve(home, cwd);
}

// POST /api/cwd/validate  body: { cwd: string }
// Validates a candidate workspace before the UI selects it. Headless panel
// mode: only directories inside the instance home (or its legacy workspace) are allowed.
export async function POST(req: Request) {
  try {
    const body = await req.json() as { cwd?: unknown };
    const cwd = typeof body.cwd === "string" ? body.cwd.trim() : "";

    if (!cwd) {
      return NextResponse.json({ error: "Path is required" }, { status: 400 });
    }

    const normalizedCwd = normalizeCwd(cwd);
    let stat: Stats;
    try {
      stat = statSync(normalizedCwd);
    } catch (error) {
      // Typed only when nothing is there: the page forgets such a folder
      // (#1879), and must not forget one it merely could not read.
      const code = (error as NodeJS.ErrnoException).code;
      if (code === "ENOENT" || code === "ENOTDIR") return NextResponse.json(cwdMissingBody(cwd), { status: 400 });
      return NextResponse.json({ error: errorMessage(error) }, { status: 400 });
    }

    if (!stat.isDirectory()) {
      return NextResponse.json({ error: `Path is not a directory: ${cwd}` }, { status: 400 });
    }
    if (!isPanelAllowedPath(normalizedCwd)) {
      return NextResponse.json(
        { error: "工作目录仅限当前实例的隔离目录内（home / workspace）" },
        { status: 403 },
      );
    }

    allowFileRoot(normalizedCwd);
    const project = await resolveProject(normalizedCwd);
    return NextResponse.json({
      success: true,
      cwd: normalizedCwd,
      projectRoot: project.projectRoot,
      projectKey: projectIdentityKey(project.projectRoot),
    });
  } catch (error) {
    return NextResponse.json({ error: String(error) }, { status: 500 });
  }
}
