import { NextResponse } from "next/server";
import { mkdirSync } from "fs";
import { allowFileRoot } from "@/lib/file-access";
import { panelDefaultCwd } from "@/lib/panel-headless";

// POST /api/default-cwd
// Headless panel mode: the default directory is the instance's isolated home
// (`HDSL_PI_DEFAULT_CWD` / `HDSL_PI_HOME_DIR`), never a desktop-style
// `~/pi-cwd/<date>` folder outside it.
export async function POST() {
  try {
    const dir = panelDefaultCwd();
    mkdirSync(dir, { recursive: true });
    allowFileRoot(dir);
    return NextResponse.json({ cwd: dir });
  } catch (error) {
    return NextResponse.json({ error: String(error) }, { status: 500 });
  }
}
