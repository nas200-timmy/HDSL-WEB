import { useCallback, useEffect, useState } from "react";
import { api } from "../api";
import { seedTasks, toast } from "../store";
import type { Instance } from "../types";
import { errMsg } from "../utils";
import { Package2Icon } from "./icons";

/// 实例「自动安装」页的界面插件区段：插件市场 + 第一方皮肤 + 市面上**真的有人在用**的网页 UI 插件。
///
/// 与 TUI 终端插件不同，这些装进实例**自己的 web profile**（`instance.profile()`），
/// 因为它们就是网页客户端插件；第一方皮肤从面板 jar 里出（`/plugins/first-party`），
/// 其余走 npm registry。安装完成后需要重启实例才会加载。
///
/// 清单不是拍脑袋定的：条目、下载量、star、能力声明都来自 `dsh-plugin-catalog`
/// （npm 上每日更新的社区目录，14000+ 条），快照日期见 [CATALOG_SNAPSHOT]。
/// 上一版列的 5 个里最高的才 4599 下载、最低 2016，而壁纸引擎有 10 万——「推荐」
/// 却没有使用量依据，等于没有推荐。换清单时请先查目录，别凭印象。
const CATALOG_SNAPSHOT = "2026-12-06";

/// 会碰系统的能力：目录里的 `capabilityRedLines` 是硬的（有就直接拒绝收录），
/// 这些「软」能力不违规，但装之前该让人看见——它们能读文件、跑命令、发网络请求。
const RISKY_CAPS: Record<string, string> = {
  shell: "执行 shell 命令",
  "dynamic-code": "运行时代码（eval/远程脚本）",
  credentials: "读取凭据",
  "fs-write": "写文件",
  network: "网络请求",
  env: "读取环境变量",
};

interface RecommendedUi {
  key: string;
  name: string;
  description: string;
  /** 装进 web profile 的 spec：npm 包名 + 精确版本（可复现，也才能在界面上显示版本）。 */
  spec: string;
  pkg: string;
  /** 皮肤 / 壁纸 / 主题 / 合集 / 市场……多个「皮肤」同时装会互相盖掉，见下面的提示。 */
  kind: "皮肤" | "壁纸" | "主题" | "合集" | "启动动画" | "市场";
  firstParty?: boolean;
  /** 目录里的月下载量与 star，仅作「有多少人用」的参考。 */
  downloads?: number;
  stars?: number;
  /** 上游声明的前置要求，装之前就得看见。 */
  requiresDsh?: string;
  /** 目录声明的能力，用于提示风险。 */
  caps?: string[];
  repository?: string;
}

const RECOMMENDED: RecommendedUi[] = [
  // 市场排第一：它是其余插件的入口（装完在里面就能逛完这一页列的全部东西），
  // 也是这份清单里唯一按「装机量」排在第一位的条目——月下载 171 万（2026-12-12 查目录），
  // 比第二名高一个量级。
  // 面板不自带它，只负责按版本装进 web profile：它的 peer 声明的 dsh 线比面板宽，
  // 装进去之后热切换、载入顺序、诊断、恢复都由它自己在实例进程内做，面板不重复实现。
  {
    key: "market",
    name: "插件市场 dsh-market",
    description:
      "逛 1.2 万+ 社区插件的地方：搜索、装前扫一遍它的能力、一键安装与更新、主题热切换、"
      + "载入顺序与诊断、起不来时的恢复页与备份。装完重启实例，入口在 Plugins → Plugin Market"
      + "（dsh 0.2.1+；0.2.0 及更旧在设置里的 Plugin Market）。",
    spec: "dshmarket@1.88.1",
    pkg: "dshmarket",
    kind: "市场",
    downloads: 1710165,
    stars: 14490,
    requiresDsh: "0.1.0-rc.7+（更旧的宿主上它会自行停用）",
    caps: ["shell", "dynamic-code", "fs-write", "fs-read", "network", "env"],
    repository: "https://github.com/dsh-market/dsh-market",
  },
  {
    key: "skin",
    name: "HDSL 皮肤（第一方）",
    description:
      "跟随面板的种子色与壁纸，把 dsh 网页换成面板观感：全宽顶栏、玻璃卡片、面板字体与圆角。"
      + "0.2.x / 0.3.x / 0.4.x 正式支持，0.1.7+ 实验性。",
    spec: "@nas200-timmy/dsh-hdsl-skin",
    pkg: "@nas200-timmy/dsh-hdsl-skin",
    kind: "皮肤",
    firstParty: true,
    requiresDsh: ">=0.1.7-rc.2 <0.5.0-0",
  },
  {
    key: "wallpaper-engine",
    name: "壁纸引擎",
    description:
      "把本机 Wallpaper Engine 的 Video/Web 壁纸实时播到聊天界面后方（Scene 类壁纸需转换）。"
      + "社区里装机量最大的外观插件。",
    spec: "dsh-plugin-wallpaper-engine@1.5.2",
    pkg: "dsh-plugin-wallpaper-engine",
    kind: "壁纸",
    downloads: 101182,
    stars: 8933,
    requiresDsh: "0.1.5-rc.1+，且需要 dsh-better-sidebar ≥ 0.19.0",
    caps: ["shell", "fs-write", "fs-read", "network", "env", "host-runtime"],
    repository: "https://github.com/elysia395/dsh-wallpaper-engine",
  },
  {
    key: "web-all",
    name: "DSH Web 合集",
    description:
      "插件与皮肤合集：任务看板、git 图、右侧面板、移动端 UI、桌宠、实时 token 统计与皮肤中心。"
      + "一次装齐，但会带上你不需要的部分。",
    spec: "@linxin666/dsh-web-all@0.4.22",
    pkg: "@linxin666/dsh-web-all",
    kind: "合集",
    downloads: 57321,
    stars: 10746,
    caps: ["dynamic-code", "network", "credentials"],
    repository: "https://github.com/zhu1090093659/dsh-web",
  },
  {
    key: "boot-suite",
    name: "开机动画 + 聊天壁纸",
    description:
      "两幕冷启动动画（可导入自定义动画与三段转场），聊天背景支持静态底图与静音循环视频，"
      + "能识别壁纸引擎的项目文件夹。",
    spec: "dsh-boot-suite@2.16.18",
    pkg: "dsh-boot-suite",
    kind: "启动动画",
    downloads: 40988,
    stars: 208,
    caps: ["shell", "fs-write", "fs-read", "network", "env"],
    repository: "https://github.com/LeeRolling/dsh-boot-suite",
  },
  {
    key: "dream-skin",
    name: "Dream Skin",
    description:
      "一键换肤：8 套原创主题、背景壁纸（透明度/模糊）、强调色、主题包导入导出与分享链接。"
      + "纯原生 token 接入，不注入自己的样式层。",
    spec: "dsh-dream-skin@11.3.0",
    pkg: "dsh-dream-skin",
    kind: "皮肤",
    downloads: 24534,
    stars: 301,
    caps: ["fs-write", "fs-read", "network", "env"],
    repository: "https://github.com/RevolutionLA/dsh-dream-skin",
  },
  {
    key: "video-skin",
    name: "视频背景皮肤",
    description:
      "循环短片铺成聊天背景（可调透明度），启动时播一段有声片头。首次在浅色主题下会切一次深色"
      + "（带撤销提示）。",
    spec: "dsh-video-skin@0.1.6",
    pkg: "dsh-video-skin",
    kind: "皮肤",
    downloads: 20357,
    stars: 146,
    caps: ["shell", "dynamic-code", "fs-write", "fs-read", "network", "env"],
    repository: "https://github.com/Something11235/dsh-video-skin",
  },
  {
    key: "bloom-theme",
    name: "Bloom 莫兰迪主题",
    description:
      "十五款莫兰迪变体（黛蓝、朱砂、桃夭、天青、竹青……），OKLCH 构建，明暗两套都站得住。"
      + "只读文件、不跑命令，是这份清单里最克制的一个。",
    spec: "dsh-bloom-theme@0.31.0",
    pkg: "dsh-bloom-theme",
    kind: "主题",
    downloads: 11873,
    stars: 345,
    caps: ["fs-read", "network"],
    repository: "https://github.com/webkubor/dsh-bloom-theme",
  },
  {
    key: "beauticode",
    name: "beautiCode 背景",
    description: "本地图片 / MP4 背景、命名主题、/bg 命令与侧栏背景面板。",
    spec: "beauticode-dsh@1.0.32",
    pkg: "beauticode-dsh",
    kind: "壁纸",
    downloads: 4599,
    stars: 116,
    repository: "https://github.com/beauticode/beauticode-dsh",
  },
];

/** 大下载量写成「10.1 万」这种一眼能比的形状。 */
function formatDownloads(n: number): string {
  if (n >= 10000) return `${(n / 10000).toFixed(1)} 万`;
  return String(n);
}

/** 从 spec 里取出钉住的版本；仓库 / 本地 tarball / 无版本的 spec 返回 null。 */
function pinnedVersion(spec: string): string | null {
  if (spec.includes("://") || spec.startsWith("file:") || spec.startsWith("github:")) return null;
  const at = spec.indexOf("@", 1);
  return at > 0 ? spec.slice(at + 1) : null;
}

export function RecommendedUiSection({ instance }: { instance: Instance }) {
  const id = instance.id;
  // 包名 → 磁盘上真实的版本号。`instancePlugins` 的 `version` 是对 profile 的声明
  // （`file:` 装法时是整条路径），判断「装的是不是清单里这个」要用 `installedVersion`。
  const [installed, setInstalled] = useState<Map<string, string | null>>(new Map());
  const [busy, setBusy] = useState<string | null>(null);

  const load = useCallback(async () => {
    try {
      const r = await api.instancePlugins(id);
      setInstalled(new Map(r.plugins.map((p) => [p.name, p.installedVersion ?? null])));
    } catch {
      // 读不到就按「未安装」显示，安装按钮仍可用。
    }
  }, [id]);

  useEffect(() => {
    void load();
  }, [load]);

  const install = async (item: RecommendedUi) => {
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
  const uninstall = async (item: RecommendedUi) => {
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

  // 同时装两个「皮肤」时后加载的会盖住前面的，看起来像没生效——这是「装了没变化」
  // 最常见的原因，所以直接把话说在界面上，而不是让人去猜。
  const skinsInstalled = RECOMMENDED.filter((i) => i.kind === "皮肤" && installed.has(i.pkg));

  return (
    <div className="card" style={{ display: "flex", flexDirection: "column", gap: 8 }}>
      <div style={{ display: "flex", alignItems: "baseline", gap: 8, flexWrap: "wrap" }}>
        <span style={{ fontSize: 14, fontWeight: 600 }}>界面插件（网页 UI）</span>
        <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
          装进本实例的 web profile；第一方皮肤不需要 registry，装完重启实例生效
        </span>
      </div>

      {skinsInstalled.length > 1 && (
        <div className="hint warning" style={{ fontSize: 12, lineHeight: 1.6 }}>
          现在同时装了 {skinsInstalled.length} 个皮肤
          （{skinsInstalled.map((i) => i.name).join("、")}）：后加载的会盖住前面的，
          看起来就像「装了没变化」。建议只留一个。
        </div>
      )}

      <div style={{ display: "flex", flexDirection: "column", gap: 2 }}>
        {RECOMMENDED.map((item) => {
          const has = installed.has(item.pkg);
          const current = installed.get(item.pkg) ?? null;
          const pinned = pinnedVersion(item.spec);
          // 装着、但装的是清单钉的另一个版本：这不是「已安装」，是「该更新」。
          // 0.3.0 那次升级里，装着旧版 dshmarket 的实例会被 dsh 直接跳过，
          // 而界面只显示「已安装」，正是这条判断缺位造成的。
          const outdated = has && !item.firstParty && pinned !== null && current !== null
            && current !== pinned;
          const experimental = item.key === "skin" && instance.version.startsWith("0.1.");
          const risky = (item.caps ?? []).filter((c) => c in RISKY_CAPS && c !== "network" && c !== "env");
          return (
            <div key={item.key} className="tlli" style={{ cursor: "default", alignItems: "flex-start" }}>
              <span className="tlli-graphic">
                <Package2Icon size={32} />
              </span>
              <span className="tlli-text">
                <span className="tlli-title">
                  {item.name}
                  <span className={`tag ${has ? "running" : "plain"}`}>
                    {outdated ? `已装 ${current}` : has ? "已安装" : "未安装"}
                  </span>
                  <span className="tag plain">{item.kind}</span>
                  {item.firstParty && <span className="tag">面板自带</span>}
                  {outdated && <span className="tag warn">可更新</span>}
                  {experimental && <span className="tag plain">0.1.x 实验</span>}
                  {risky.length > 0 && (
                    <span className="tag warn" title={risky.map((c) => RISKY_CAPS[c]).join("、")}>
                      会{risky.map((c) => RISKY_CAPS[c]).join("、")}
                    </span>
                  )}
                </span>
                <span className="tlli-subtitle" style={{ lineHeight: 1.6 }}>
                  {item.description}
                </span>
                <span className="tlli-subtitle" style={{ lineHeight: 1.8 }}>
                  <span className="mono">{item.pkg}</span>
                  {" · "}
                  版本 {item.spec.includes("@", 1) ? item.spec.slice(item.spec.indexOf("@", 1) + 1) : "随面板"}
                  {item.downloads !== undefined && (
                    <>
                      {" · "}
                      月下载 {formatDownloads(item.downloads)}
                      {item.stars !== undefined && ` · ★${item.stars}`}
                    </>
                  )}
                  {item.repository && (
                    <>
                      {" · "}
                      <a href={item.repository} target="_blank" rel="noreferrer">来源仓库</a>
                    </>
                  )}
                </span>
                {item.requiresDsh && (
                  <span className="tlli-subtitle" style={{ lineHeight: 1.6 }}>
                    要求 dsh {item.requiresDsh}
                  </span>
                )}
              </span>
              <span className="row-actions">
                <button
                  className="btn btn-raised ripple-host"
                  disabled={busy !== null || (has && !outdated)}
                  onClick={() => void install(item)}
                >
                  {busy === item.key
                    ? "正在提交…"
                    : outdated
                      ? `更新到 ${pinned}`
                      : has
                        ? "已安装"
                        : "安装"}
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
              </span>
            </div>
          );
        })}
      </div>

      <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", lineHeight: 1.6 }}>
        下载量与 star 取自社区目录 <span className="mono">dsh-plugin-catalog</span>
        （快照 {CATALOG_SNAPSHOT}），仅作「有多少人在用」的参考；带「会…」标签的是插件自己声明的能力，
        装之前请自行判断。面板只做安装搬运，不改这些插件的任何源码。
      </span>
    </div>
  );
}
