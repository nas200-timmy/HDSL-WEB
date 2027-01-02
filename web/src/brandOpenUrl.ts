import { withBase } from "./base.ts";

/**
 * 品牌实例浏览器打开地址统一解析（返回已带挂载点前缀的可直接导航地址）。
 *
 * MiniMax 的工作台是面板原生页 `/minimax/<id>`（`mcode app-server --stdio` 没有 loopback HTTP 端口），
 * 绝不能回退到 `/i/<id>/` 外部反代挂载——否则 InstanceProxyServlet 只会回 `502 {"error":"instance not running"}`。
 */
export function brandOpenTargetUrl(
  brand: string,
  inst: { id: string; url?: string; nativeUrl?: string },
  preferNative = false,
): string {
  if (preferNative && inst.nativeUrl) return inst.nativeUrl;
  if (brand === "minimax") {
    return inst.nativeUrl ?? withBase(`/minimax/${encodeURIComponent(inst.id)}`);
  }
  if (inst.nativeUrl) return inst.nativeUrl;
  return inst.url ?? withBase(`/i/${encodeURIComponent(inst.id)}/`);
}
