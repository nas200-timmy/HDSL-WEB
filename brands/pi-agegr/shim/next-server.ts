/**
 * Minimal `next/server` compatibility shim for the HDSL panel host.
 *
 * Only the APIs actually imported by agegr/pi-web's route handlers and `lib/`
 * are implemented. Authentication is handled entirely by the panel's Jetty
 * session filter in front of this host, so no cookie auth logic lives here.
 */
export class NextResponse<T = unknown> extends Response {
  static json<T>(body: T, init?: ResponseInit): NextResponse<T> {
    const headers = new Headers(init?.headers);
    if (!headers.has("content-type")) headers.set("content-type", "application/json");
    return new NextResponse<T>(JSON.stringify(body), { ...init, headers });
  }
}

export class NextRequest extends Request {
  get nextUrl(): URL {
    return new URL(this.url);
  }

  get cookies(): { get(name: string): { name: string; value: string } | undefined } {
    const raw = this.headers.get("cookie") || "";
    return {
      get(name: string) {
        for (const part of raw.split(";")) {
          const idx = part.indexOf("=");
          if (idx < 0) continue;
          if (part.slice(0, idx).trim() === name) {
            try {
              return { name, value: decodeURIComponent(part.slice(idx + 1).trim()) };
            } catch {
              return { name, value: part.slice(idx + 1).trim() };
            }
          }
        }
        return undefined;
      },
    };
  }
}
