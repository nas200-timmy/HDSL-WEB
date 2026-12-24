import { NextRequest, NextResponse } from "next/server";
import { stat } from "fs/promises";
import path from "path";
import { hasJsonContentType, isApiRequestAllowed } from "@/lib/request-security";
import {
  createDirectory,
  isHomeRelative,
  listDirectories,
  resolveDirectory,
} from "@/lib/directory-browser";
import { allowFileRoot } from "@/lib/file-access";
import {
  isHiddenPanelEntry,
  isPanelHomePath,
  panelHomeRoot,
} from "@/lib/panel-headless";

// GET /api/cwd/browse?path=...: lists browsable subdirectories inside the
// instance's isolated home. Headless panel mode: paths outside home are
// rejected and internal state directories are hidden at the home root.
export async function GET(request: NextRequest) {
  try {
    const requested = request.nextUrl.searchParams.get("path")?.trim();

    const root = panelHomeRoot();
    let candidate: string;
    if (!requested) {
      candidate = root;
    } else if (requested === "~") {
      candidate = root;
    } else if (isHomeRelative(requested)) {
      candidate = path.resolve(root, requested.slice(2));
    } else {
      candidate = path.resolve(requested);
    }

    let resolved: string;
    try {
      resolved = await resolveDirectory(candidate);
    } catch {
      return NextResponse.json({ error: "Directory does not exist" }, { status: 404 });
    }

    if (!isPanelHomePath(resolved)) {
      return NextResponse.json(
        { error: "目录浏览仅限当前实例的 home 目录内" },
        { status: 403 },
      );
    }

    const directoryStat = await stat(resolved);
    if (!directoryStat.isDirectory()) {
      return NextResponse.json({ error: "Path is not a directory" }, { status: 400 });
    }

    const atRoot = resolved === (await resolveDirectory(root).catch(() => root));
    const directories = (await listDirectories(resolved))
      .filter((entry) => !(atRoot && isHiddenPanelEntry(entry.name)))
      .filter((entry) => isPanelHomePath(entry.path));

    const parent = path.dirname(resolved);
    const parentPath = parent !== resolved && isPanelHomePath(parent) ? parent : null;

    return NextResponse.json({
      path: resolved,
      parentPath,
      directories,
    });
  } catch (error) {
    return NextResponse.json({ error: String(error) }, { status: 500 });
  }
}

// POST /api/cwd/browse  body: { path: string, name: string }
// Creates one direct child of the currently browsed directory (inside home only).
export async function POST(request: Request) {
  if (!isApiRequestAllowed(request)) {
    return NextResponse.json({ error: "Untrusted API request" }, { status: 403 });
  }
  if (!hasJsonContentType(request)) {
    return NextResponse.json({ error: "Content-Type must be application/json" }, { status: 415 });
  }

  try {
    const body = await request.json() as { path?: unknown; name?: unknown };
    const parentPath = typeof body.path === "string" ? body.path.trim() : "";
    const name = typeof body.name === "string" ? body.name.trim() : "";

    if (!parentPath) {
      return NextResponse.json({ error: "Parent path is required" }, { status: 400 });
    }
    if (!name) {
      return NextResponse.json({ error: "Directory name is required" }, { status: 400 });
    }
    if (!isPanelHomePath(parentPath)) {
      return NextResponse.json({ error: "目录仅限当前实例的 home 目录内" }, { status: 403 });
    }

    const createdPath = await createDirectory(parentPath, name);
    allowFileRoot(createdPath);
    return NextResponse.json({ success: true, path: createdPath });
  } catch (error) {
    const code = error && typeof error === "object" && "code" in error
      ? String(error.code)
      : "";
    if (code === "EEXIST") {
      return NextResponse.json({ error: "A folder with that name already exists" }, { status: 409 });
    }
    return NextResponse.json({ error: String(error) }, { status: 500 });
  }
}
