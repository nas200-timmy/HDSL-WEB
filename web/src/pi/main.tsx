import { bindSystemThemeListener, initTheme } from "../theme";
import { withBase } from "../base";
import { instanceIdFromPath } from "./legacy/api";

initTheme();
bindSystemThemeListener();

interface PiPageInfo {
  frontend: "agegr" | "desktop" | "legacy";
  instance: { id: string; name: string; version: string };
  wsUrl: string;
}

function redirectToLogin(): void {
  const next = encodeURIComponent(window.location.pathname + window.location.search);
  window.location.href = withBase("/login") + "?next=" + next;
}

async function boot(): Promise<void> {
  const root = document.getElementById("root");
  if (!root) throw new Error("找不到 #root 挂载点");
  const instanceId = instanceIdFromPath();
  if (!instanceId) {
    root.textContent = "缺少 Pi 实例 ID";
    return;
  }

  const response = await fetch(withBase(`/api/pi-native/${encodeURIComponent(instanceId)}/info`), {
    credentials: "same-origin",
    cache: "no-store",
  });
  if (response.status === 401) {
    redirectToLogin();
    return;
  }
  if (!response.ok) {
    root.textContent = `无法加载 Pi 实例信息（HTTP ${response.status}）`;
    return;
  }
  const info = (await response.json()) as PiPageInfo;
  document.title = `${info.instance.name} · Pi`;

  if (info.frontend === "legacy") {
    const { mountLegacy } = await import("./legacy/mount");
    mountLegacy(root);
    return;
  }

  if (info.frontend === "agegr") {
    const { mountAgegr } = await import("./agegr/mount");
    mountAgegr(root, info.instance.id);
    return;
  }

  const { createWebPiBridge } = await import("./desktop/web/bridge");
  const wsUrl = new URL(withBase(info.wsUrl), window.location.href);
  wsUrl.protocol = wsUrl.protocol === "https:" ? "wss:" : "ws:";
  window.piBridge = createWebPiBridge({
    instanceId: info.instance.id,
    wsUrl: wsUrl.toString(),
    hostLogUrl: withBase(`/api/pi-native/${encodeURIComponent(info.instance.id)}/host-log`),
    appVersion: "0.8.0",
    onUnauthorized: () => {
      void fetch(withBase("/api/auth/status"), { credentials: "same-origin", cache: "no-store" }).then((res) => {
        if (res.status === 401) redirectToLogin();
      });
    },
  });
  const { mountDesktop } = await import("./desktop/web/mount");
  mountDesktop(root);
}

void boot().catch((error) => {
  const root = document.getElementById("root");
  if (root) root.textContent = error instanceof Error ? error.message : String(error);
});
