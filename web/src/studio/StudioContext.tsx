// Studio 上下文——提供绑定到实例的 API 客户端和实例信息
// Studio 现在是面板的一部分，不再有自己的登录/设置/主题切换。

import { createContext, useContext, useMemo } from "react";
import { createStudioApi, type StudioApi } from "./studioApi";

interface StudioContextValue {
  instanceId: string;
  api: StudioApi;
  /** Studio 实例的名称（显示在标题栏） */
  instanceName: string;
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
  const value = useMemo(
    () => ({ instanceId, api, instanceName }),
    [instanceId, api, instanceName]
  );

  return <StudioContext.Provider value={value}>{children}</StudioContext.Provider>;
}
