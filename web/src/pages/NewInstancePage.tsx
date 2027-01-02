import { useLocation, useNavigate, Navigate } from "react-router-dom";
import { BRAND_CATEGORY_EN, BRAND_CATEGORY_GROUPS, brandViewOf, brandsOfCategory } from "../brandGroups";
import { BrandIcon } from "../components/BrandIcon";
import { I18N } from "../i18n";
import type { BrandCategory, BrandId } from "../types";

/** 品牌卡片的静态说明：只讲“这会把网页/终端带到哪里”，不重复品牌页的长介绍。 */
const BRANDS: { id: BrandId | "zcode"; title: string; description: string }[] = [
  { id: "kimi", title: I18N["dsh.brand.kimi"], description: "Kimi Code 的网页界面；终端走它自己的 TUI。" },
  { id: "opencode", title: I18N["dsh.brand.opencode"], description: "OpenCode 的网页工作台；适合终端里那套 OpenCode 用法。" },
  { id: "claude-web", title: I18N["dsh.brand.claude-web"], description: "Claude Code 的社区网页工作台，可接官方账号或中转。" },
  { id: "octop", title: I18N["dsh.brand.octop"], description: "腾讯云 Octop：多用户 AI 助手面板，自带 Python 运行时。" },
  { id: "hermes", title: I18N["dsh.brand.hermes"], description: "Hermes Agent：带 OpenAI 兼容网关的网页仪表盘。" },
  { id: "pi-web", title: I18N["dsh.brand.pi-web"], description: "Pi Coding Agent 原生工作台：多会话、文件预览、MCP 与技能管理（pi-desktop 内核）。" },
  { id: "codex", title: I18N["dsh.brand.codex"], description: "OpenAI Codex：可选网页工作台（多会话、审批、文件预览）或纯终端 TUI，登录状态留在实例里。" },
  { id: "qwen", title: I18N["dsh.brand.qwen"], description: "Qwen Code 的终端 TUI；面板负责安装与实例隔离，没有网页。" },
  { id: "mimo", title: I18N["dsh.brand.mimo"], description: "MiMo Code 的终端 TUI；面板负责安装与实例隔离，没有网页。" },
  { id: "minimax", title: I18N["dsh.brand.minimax"], description: "MiniMax Code 的终端 TUI；面板负责安装与实例隔离，没有网页。" },
  { id: "grok", title: I18N["dsh.brand.grok"], description: "xAI 的 Grok Build 终端 TUI；面板装 npm 包并隔离实例，没有网页。" },
  { id: "zcode", title: I18N["dsh.brand.zcode"], description: "实验品类：先进 ZCode 标签构建发行包，再创建实例。" },
  { id: "studio", title: I18N["dsh.brand.studio.display"], description: "面板自带的美术生产台：生图、生视频与美术资产都留在实例里。" },
  { id: "comfy", title: I18N["dsh.brand.comfy.display"], description: "节点式图像生成工作流引擎；由面板安装、启动并反代。" },
  { id: "infinite-canvas", title: I18N["dsh.brand.infinite-canvas.display"], description: "无限画布：画布编排、AI 生图与提示词库的一体工作台；数据留在实例目录。" },
  { id: "moekoe", title: I18N["dsh.brand.moekoe.display"], description: "高颜值音乐台：酷狗第三方客户端，补丁加持下还能直接播放面板媒体根里的 NAS 音乐。" },
];

/// 新建实例页按 Brand.category 归组：品牌实例 → TUI 品牌实例 → 媒体 / 艺术实例。
/// 分类定义在 brandGroups.ts，和实例列表、品牌页签共用同一份。
const BRAND_CATEGORY_ORDER: BrandCategory[] = BRAND_CATEGORY_GROUPS.map((group) => group.id);

const CATEGORY_TITLE: Record<BrandCategory, string> = {
  brand: I18N["dsh.brand.page.title"],
  tui: I18N["dsh.brand.tui.section"],
  workbench: I18N["dsh.brand.workbench.section"],
  "media-art": I18N["dsh.brand.media.section"],
};

const CATEGORY_DESCRIPTION: Partial<Record<BrandCategory, string>> = {
  workbench: I18N["dsh.brand.workbench.description"],
  "media-art": I18N["dsh.brand.media.description"],
};

function categoryBrands(category: BrandCategory) {
  const ids = new Set<string>(brandsOfCategory(category));
  return BRANDS.filter((brand) => ids.has(brand.id));
}

/**
 * 新建实例的第一站：先选品牌，再进入该品牌自己的创建流程。
 *
 * 以前 `/instances/new` 直接是 dsh 的版本向导，第一次来的用户会以为面板只能跑 dsh。
 * 这里不重复每个品牌的版本/参数步骤——dsh 继续走原来的向导，品牌跳到品牌页并
 * 展开「安装新版本 / 创建实例」，进入各自的链路。卡片按分类分段，与实例列表、
 * 品牌页签的归组一致：Studio / ComfyUI 在「媒体 / 艺术实例」里，不混进品牌实例。
 */
export function NewInstancePage() {
  const nav = useNavigate();
  const location = useLocation();
  const params = new URLSearchParams(location.search);

  // 旧深链（`/instances/new?version=…`、`?step=2`）仍然直达 dsh 向导。
  if (params.get("version") || params.get("step")) {
    return <Navigate to={`/instances/new/dsh${location.search}`} replace />;
  }

  const cardStyle = { padding: 14, textAlign: "left", display: "grid", gap: 6 } as const;

  return (
    <div className="page-content scroll" style={{ gap: 10 }}>
      <div className="card" style={{ padding: "14px 16px" }}>
        <h2 style={{ margin: 0 }}>创建实例</h2>
        <p className="dim" style={{ margin: "6px 0 0", lineHeight: 1.7 }}>
          先选一个品牌。dsh 是面板自带的那套；其余品牌由各自上游提供，面板只负责安装、启动和反代。
        </p>
      </div>

      {/* DSH 实例排在最前，不属于任何品牌分类 */}
      <div
        style={{
          display: "grid",
          gridTemplateColumns: "repeat(auto-fill, minmax(240px, 1fr))",
          gap: 10,
        }}
      >
        <button
          className="card ripple-host"
          style={cardStyle}
          onClick={() => nav("/instances/new/dsh")}
        >
          <span style={{ display: "flex", alignItems: "center", gap: 10 }}>
            <BrandIcon brand="dsh" size={28} />
            <b>DeepSeek Harness</b>
          </span>
          <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", lineHeight: 1.6 }}>
            dsh 原版实例：选版本、创建、启动，账户与插件都跟着实例走。
          </span>
        </button>
      </div>

      {BRAND_CATEGORY_ORDER.map((category) => (
        <section key={category} style={{ display: "grid", gap: 8 }}>
          <div style={{ display: "flex", alignItems: "baseline", gap: 8, flexWrap: "wrap" }}>
            <h3 style={{ margin: 0, fontSize: 14 }}>{CATEGORY_TITLE[category]}</h3>
            <span style={{ fontSize: 11, color: "var(--monet-on-surface-variant)" }}>
              {BRAND_CATEGORY_EN[category]}
            </span>
            {CATEGORY_DESCRIPTION[category] && (
              <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                {CATEGORY_DESCRIPTION[category]}
              </span>
            )}
          </div>
          <div
            style={{
              display: "grid",
              gridTemplateColumns: "repeat(auto-fill, minmax(240px, 1fr))",
              gap: 10,
            }}
          >
            {categoryBrands(category).map((brand) => (
              <button
                key={brand.id}
                className="card ripple-host"
                style={cardStyle}
                onClick={() =>
                  nav(`/instances?view=${brandViewOf(brand.id)}&brand=${brand.id}&create=1`)
                }
              >
                <span style={{ display: "flex", alignItems: "center", gap: 10 }}>
                  <BrandIcon brand={brand.id} size={28} />
                  <b>{brand.title}</b>
                </span>
                <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", lineHeight: 1.6 }}>
                  {brand.description}
                </span>
              </button>
            ))}
          </div>
        </section>
      ))}

      <div style={{ display: "flex", gap: 8, alignItems: "center" }}>
        <button className="btn btn-text" onClick={() => nav("/instances")}>
          返回实例列表
        </button>
        <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
          Minecraft 服务器在「实例列表 → MC 服务器实例」里创建，不在品牌列表里。
        </span>
      </div>
    </div>
  );
}
