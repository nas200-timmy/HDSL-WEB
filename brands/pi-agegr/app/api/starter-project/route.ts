import { NextResponse } from "next/server";
import { ensureStarterProject } from "@/lib/starter-project";
import { allowFileRoot } from "@/lib/file-access";
import { panelHomeRoot } from "@/lib/panel-headless";

// POST /api/starter-project
// Creates the optional starter project inside the instance home and returns its path.
export async function POST() {
  try {
    const dir = ensureStarterProject(panelHomeRoot());
    allowFileRoot(dir);
    return NextResponse.json({ cwd: dir });
  } catch (error) {
    return NextResponse.json({ error: String(error) }, { status: 500 });
  }
}
