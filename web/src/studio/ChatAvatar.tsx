// 聊天头像：设了自定义图就画图片，没设就画调用方给的默认内容（图标 / 「你」）。
//
// 图存在 Studio 实例里（AppearanceServlet 的 /api/appearance/avatar/{who}），
// `version` 变了 URL 才变，所以浏览器可以放心缓存。

import { useCallback, useEffect, useState } from "react";
import {
  appearanceState,
  avatarImageUrl,
  type AppearanceState,
  type AvatarWho,
  type StudioApi,
} from "./studioApi";

/** 读一次「设没设 + 版本号」；设置页换完头像调 refresh 让气泡立刻跟上。 */
export function useChatAvatars(api: StudioApi) {
  const [state, setState] = useState<AppearanceState | null>(null);
  const refresh = useCallback(async () => {
    try {
      setState(await appearanceState(api));
    } catch {
      // 读不到就当没设：画默认头像，不影响聊天。
      setState(null);
    }
  }, [api]);
  useEffect(() => {
    void refresh();
  }, [refresh]);
  return { avatarState: state, refreshAvatars: refresh };
}

export function ChatAvatar({
  api, who, state, fallback,
}: {
  api: StudioApi;
  who: AvatarWho;
  state: AppearanceState | null;
  fallback: React.ReactNode;
}) {
  const entry = state?.avatars?.[who];
  const version = entry?.version ?? 0;
  const [failed, setFailed] = useState(false);
  // 换了头像就再试一次：上一次失败可能只是文件还没落盘。
  useEffect(() => {
    setFailed(false);
  }, [version]);
  if (!entry?.set || failed) return <>{fallback}</>;
  return (
    <img
      className="studio-avatar-img"
      src={avatarImageUrl(api, who, version)}
      alt=""
      onError={() => setFailed(true)}
    />
  );
}
