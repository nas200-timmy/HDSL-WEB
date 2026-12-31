/** 只接受站内单斜杠开头的路由路径，挡住 `//host`、反斜杠与控制字符造成的开放重定向。 */
export function safeLoginNext(raw: string | null | undefined): string | null {
  if (!raw || !raw.startsWith("/") || raw.startsWith("//") || raw.includes("\\")) return null;
  // eslint-disable-next-line no-control-regex
  if (/[\u0000-\u001f\u007f]/.test(raw)) return null;
  return raw;
}

/** 登录后的落点：优先 URL 上合法的 `?next=`（agegr 401 回跳使用），其次 router state.from，最后首页。 */
export function loginRedirectTarget(search: string, from?: string | null): string {
  const next = safeLoginNext(new URLSearchParams(search || "").get("next"));
  return next ?? safeLoginNext(from) ?? "/";
}
