export interface LoginDescriptor {
  state: string;
  loginId: string;
  userCode: string;
  url: string;
  expiresAtMs: number;
}

function obj(v: unknown): Record<string, unknown> {
  return v && typeof v === "object" && !Array.isArray(v) ? (v as Record<string, unknown>) : {};
}

function text(v: unknown): string {
  return typeof v === "string" ? v.trim() : "";
}

function numVal(v: unknown): number {
  const n = typeof v === "number" ? v : Number(v);
  return Number.isFinite(n) && n > 0 ? n : 0;
}

/// 从 account/login/start 返回（平铺 descriptor）或 account/read 快照（pendingLogin / pending_login）中
/// 提取授权展示信息。官方 app-server 实际返回驼峰（verificationUriComplete / userCode / expiresAtMs），
/// 同时兼容下划线字段以防不同版本协议序列化差异。
export function extractLoginDescriptor(raw: unknown): LoginDescriptor | null {
  const root = obj(raw);
  if (Object.keys(root).length === 0) return null;
  const nestedRaw = root.pendingLogin ?? root.pending_login;
  const hasNested = nestedRaw && typeof nestedRaw === "object" && !Array.isArray(nestedRaw);
  const o = hasNested ? obj(nestedRaw) : root;
  const url = text(o.verificationUriComplete) || text(o.verification_uri_complete)
    || text(o.verificationUri) || text(o.verification_uri);
  const state = text(o.state) || text(root.state);
  const expiresAtMs = numVal(o.expiresAtMs) || numVal(o.expires_at_ms)
    || numVal(root.expiresAtMs) || numVal(root.expires_at_ms);
  return {
    state,
    loginId: text(o.loginId) || text(o.login_id),
    userCode: text(o.userCode) || text(o.user_code),
    url,
    expiresAtMs: expiresAtMs || Date.now() + 300_000,
  };
}
