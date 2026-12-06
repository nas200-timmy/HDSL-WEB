import { useCallback, useEffect, useState } from "react";
import { api } from "../api";
import { seedTasks, toast } from "../store";
import type { Instance } from "../types";
import { errMsg } from "../utils";

/// 实例「自动安装」页的界面插件区段：第一方皮肤 + 精选网页 UI。
///
/// 与 TUI 终端插件不同，这些装进实例**自己的 web profile**（`instance.profile()`），
/// 因为它们就是网页客户端插件；第一方皮肤从面板 jar 里出（`/plugins/first-party`），
/// 其余走 npm registry 或 GitHub codeload tarball。安装完成后需要重启实例才会加载。
const RECOMMENDED: {
  key: string;
  name: string;
  description: string;
  spec: string;
  pkg: string;
  firstParty?: boolean;
}[] = [
  {
    key: "skin",
    name: "HDSL 皮肤（第一方）",
    description:
      "跟随面板的种子色与壁纸，把 dsh 网页换成面板观感：鲸鱼顶栏、玻璃卡片、面板字体。0.2.x 正式支持，0.1.7+ 实验性。",
    spec: "@nas200-timmy/dsh-hdsl-skin",
    pkg: "@nas200-timmy/dsh-hdsl-skin",
    firstParty: true,
  },
  {
    key: "beautify",
    name: "大肥鱼美化 UI",
    description: "玻璃材质、独立明暗主题、图片/视频/HTML 背景与粒子，设置页可导入导出。",
    spec: "https://codeload.github.com/AumiSatori/dsh-ui-beautify/tar.gz/refs/heads/main",
    pkg: "dsh-ui-beautify",
  },
  {
    key: "islands",
    name: "Islands UI",
    description: "浮岛式工作台皮肤：圆角面板、发丝线间隙、完整深色模式。",
    spec: "dsh-islands-ui@1.3.0",
    pkg: "dsh-islands-ui",
  },
  {
    key: "glass",
    name: "液态玻璃",
    description: "液态玻璃质感的输入框与对话区，可与壁纸联动（当前适配深色）。",
    spec: "dsh-plugin-liquid-glass@0.1.81",
    pkg: "dsh-plugin-liquid-glass",
  },
  {
    key: "beauticode",
    name: "beautiCode 背景",
    description: "本地图片 / MP4 背景、命名主题、/bg 命令与侧栏背景面板。",
    spec: "beauticode-dsh@1.0.32",
    pkg: "beauticode-dsh",
  },
];

export function RecommendedUiSection({ instance }: { instance: Instance }) {
  const id = instance.id;
  const [installed, setInstalled] = useState<Set<string>>(new Set());
  const [busy, setBusy] = useState<string | null>(null);

  const load = useCallback(async () => {
    try {
      const r = await api.instancePlugins(id);
      setInstalled(new Set(r.plugins.map((p) => p.name)));
    } catch {
      // 读不到就按「未安装」显示，安装按钮仍可用。
    }
  }, [id]);

  useEffect(() => {
    void load();
  }, [load]);

  const install = async (item: (typeof RECOMMENDED)[number]) => {
    if (busy) return;
    setBusy(item.key);
    try {
      const r = item.firstParty
        ? await api.installFirstPartyPlugin(id, item.spec)
        : await api.installPlugins(id, [item.spec]);
      void seedTasks();
      toast("success", `已提交「${item.name}」的安装任务（${r.taskId}），装好后重启实例生效`);
      window.setTimeout(() => void load(), 3000);
    } catch (e) {
      toast("error", `安装失败：${errMsg(e)}`);
    } finally {
      setBusy(null);
    }
  };

  /// 卸载按包名走同一条 remove 接口；DshPluginInstaller 会在同一趟里把
  /// `dsh.profile.bundles` 里对应的那一行也摘掉，所以不需要另开接口。
  const uninstall = async (item: (typeof RECOMMENDED)[number]) => {
    if (busy) return;
    setBusy(item.key);
    try {
      const r = await api.removePlugins(id, [item.pkg]);
      void seedTasks();
      toast("success", `已提交「${item.name}」的卸载任务（${r.taskId}），重启实例后生效`);
      window.setTimeout(() => void load(), 3000);
    } catch (e) {
      toast("error", `卸载失败：${errMsg(e)}`);
    } finally {
      setBusy(null);
    }
  };

  return (
    <div className="card" style={{ display: "flex", flexDirection: "column", gap: 10 }}>
      <div style={{ display: "flex", alignItems: "baseline", gap: 8, flexWrap: "wrap" }}>
        <span style={{ fontSize: 14, fontWeight: 600 }}>界面插件（网页 UI）</span>
        <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
          装进本实例的 web profile；第一方皮肤不需要 registry，装完重启实例生效
        </span>
      </div>
      <div
        style={{
          display: "grid",
          gridTemplateColumns: "repeat(auto-fill, minmax(260px, 1fr))",
          gap: 8,
        }}
      >
        {RECOMMENDED.map((item) => {
          const has = installed.has(item.pkg);
          const experimental = item.key === "skin" && instance.version.startsWith("0.1.");
          return (
            <div
              key={item.key}
              style={{
                border: "1px solid var(--monet-outline-variant)",
                borderRadius: 6,
                padding: 10,
                display: "flex",
                flexDirection: "column",
                gap: 6,
                background: "var(--monet-surface-container-low-transparent-80)",
              }}
            >
              <div style={{ display: "flex", alignItems: "center", gap: 6 }}>
                <strong style={{ fontSize: 13 }}>{item.name}</strong>
                {has && <span className="tag plain">已安装</span>}
                {item.firstParty && <span className="tag">面板自带</span>}
                {experimental && <span className="tag plain">0.1.x 实验</span>}
              </div>
              <span
                style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", lineHeight: 1.5 }}
              >
                {item.description}
              </span>
              <div style={{ marginTop: "auto", display: "flex", gap: 6 }}>
                <button
                  className="btn btn-raised ripple-host"
                  disabled={busy !== null || has}
                  onClick={() => void install(item)}
                >
                  {busy === item.key ? "正在提交…" : has ? "已安装" : "安装"}
                </button>
                {has && (
                  <button
                    className="btn btn-outline ripple-host"
                    disabled={busy !== null}
                    onClick={() => void uninstall(item)}
                  >
                    卸载
                  </button>
                )}
              </div>
            </div>
          );
        })}
      </div>
    </div>
  );
}
