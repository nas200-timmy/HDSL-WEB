import { NextResponse } from "next/server";
import { fileManagerPlatform } from "@/lib/open-in-file-manager";

// The panel runs Pi headless on a server: there is no desktop file manager to
// raise for a browser client, so the UI must not offer "open in file manager".
const HEADLESS = { supported: false, reason: "headless" } as const;

export async function GET() {
  return NextResponse.json({ ...HEADLESS, platform: fileManagerPlatform() });
}

export async function POST() {
  return NextResponse.json({ error: "headless" }, { status: 403 });
}
