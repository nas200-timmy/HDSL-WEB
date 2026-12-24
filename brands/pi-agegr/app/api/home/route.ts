import { NextResponse } from "next/server";
import { panelHomeRoot } from "@/lib/panel-headless";

export async function GET() {
  return NextResponse.json({ home: panelHomeRoot() });
}
