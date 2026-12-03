// Studio 上下文——提供绑定到实例的 API 客户端和实例信息
// Studio 现在是面板的一部分，不再有自己的登录/设置/主题切换。

import { createContext, useContext, useMemo, useState, useSyncExternalStore } from "react";
import { createPortal } from "react-dom";
import { createStudioApi, type StudioApi } from "./studioApi";

interface StudioContextValue {
  instanceId: string;
  api: StudioApi;
  /** Studio 实例的名称（显示在标题栏） */
  instanceName: string;
  /** 左侧二级列表的挂载点；由 StudioShell 提供，页面用 <StudioSecondary> 往里放内容。 */
  secondaryHost: HTMLElement | null;
  setSecondaryHost: (el: HTMLElement | null) => void;
}

const StudioContext = createContext<StudioContextValue | null>(null);

export function useStudio(): StudioContextValue {
  const ctx = useContext(StudioContext);
  if (!ctx) throw new Error("useStudio 必须在 StudioProvider 内使用");
  return ctx;
}

/** Studio 页面容器——提供 API 客户端，包裹 Studio 的子路由 */
export function StudioProvider({
  instanceId,
  instanceName,
  children,
}: {
  instanceId: string;
  instanceName: string;
  children: React.ReactNode;
}) {
  const api = useMemo(() => createStudioApi(instanceId), [instanceId]);
  const [secondaryHost, setSecondaryHost] = useState<HTMLElement | null>(null);
  const value = useMemo(
    () => ({ instanceId, api, instanceName, secondaryHost, setSecondaryHost }),
    [instanceId, api, instanceName, secondaryHost]
  );

  return <StudioContext.Provider value={value}>{children}</StudioContext.Provider>;
}

/**
 * 左侧「二级列表」的内容入口：按页面不同的列表（会话、素材筛选、档案、状态）
 * 直接渲染到 StudioShell 的固定列里，位置/宽度/收起逻辑由外壳统一管理。
 */
export function StudioSecondary({ children }: { children: React.ReactNode }) {
  const { secondaryHost } = useStudio();
  if (!secondaryHost) return null;
  return createPortal(children, secondaryHost);
}

const STUDIO_MOBILE_QUERY = "(max-width: 768px)";

function subscribeStudioMobile(listener: () => void): () => void {
  const query = window.matchMedia(STUDIO_MOBILE_QUERY);
  query.addEventListener("change", listener);
  return () => query.removeEventListener("change", listener);
}

/** Studio 自己的断点（≤768px）：与 studio.css 里的媒体查询保持一致。 */
export function useStudioMobile(): boolean {
  return useSyncExternalStore(
    subscribeStudioMobile,
    () => window.matchMedia(STUDIO_MOBILE_QUERY).matches
  );
}
