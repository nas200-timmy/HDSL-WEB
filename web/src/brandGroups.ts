import type { BrandCategory, BrandId, ExternalInstance } from "./types";

/// 品牌可以被面板归到的分类。与后端 `Brand.Category` 的 id 一一对应，
/// 由 `GET /api/brands/capabilities` 的 `category` 字段下发。
///
/// 实例列表、新建实例页与品牌页签都从这里取分类，而不是各自再写一遍 id 白名单：
/// 把 Studio 与 ComfyUI 从「品牌实例」拆出来时，只改这一处分类定义。
export type BrandKey = "zcode" | BrandId;

/// 一个分类下的品牌；`brands` 的顺序就是页签与卡片顺序。
export interface BrandCategoryGroup {
  id: BrandCategory;
  /// 英文分类名（中文界面另有 i18n 文案；这里保留服务端同名英文标签）。
  en: string;
  brands: readonly BrandKey[];
}

/// 分类顺序即界面上的分组顺序（品牌实例 → TUI 实例 → 工作台实例 → 媒体 / 艺术实例）。
export const BRAND_CATEGORY_GROUPS: readonly BrandCategoryGroup[] = [
  {
    id: "brand",
    en: "Brand",
    brands: ["zcode", "kimi", "opencode", "claude-web", "octop", "hermes"],
  },
  {
    id: "tui",
    en: "TUI",
    brands: ["qwen", "mimo", "grok"],
  },
  {
    id: "workbench",
    en: "Workbench",
    brands: ["codex", "minimax", "pi-web"],
  },
  {
    // 媒体 / 艺术实例：组内顺序 HDSL Studio → ComfyUI → Infinite Canvas → MoeKoe Music。
    id: "media-art",
    en: "Media / Art",
    brands: ["studio", "comfy", "infinite-canvas", "moekoe"],
  },
];

/// 英文分类名，供双语标签与 `title` 使用。
export const BRAND_CATEGORY_EN: Record<BrandCategory, string> = Object.fromEntries(
  BRAND_CATEGORY_GROUPS.map((group) => [group.id, group.en]),
) as Record<BrandCategory, string>;

/// 常规「品牌实例」栏：上游自带网页的品牌（含 ZCode），不含工作台与媒体品牌。
export const BRAND_KEYS: BrandKey[] = [...BRAND_CATEGORY_GROUPS[0].brands];

/// 「TUI 实例」栏：纯终端品牌，独立导航项、独立视图。
export const TUI_BRAND_KEYS: BrandId[] = [...BRAND_CATEGORY_GROUPS[1].brands] as BrandId[];

/// 「工作台实例」栏：由面板或社区提供网页工作台的编码品牌（含双形态品牌）。
export const WORKBENCH_BRAND_KEYS: BrandId[] = [...BRAND_CATEGORY_GROUPS[2].brands] as BrandId[];

/// 「媒体 / 艺术实例」栏：HDSL Studio 与 ComfyUI，独立导航项、独立视图。
export const MEDIA_ART_BRAND_KEYS: BrandId[] = [...BRAND_CATEGORY_GROUPS[3].brands] as BrandId[];

export function brandsOfCategory(category: BrandCategory): readonly BrandKey[] {
  return BRAND_CATEGORY_GROUPS.find((group) => group.id === category)?.brands ?? [];
}

/// 一个品牌属于哪个分类。`zcode` 是实验品类（后端不是 `Brand` 枚举），归在品牌实例。
export function categoryOfBrand(brand: BrandKey): BrandCategory {
  for (const group of BRAND_CATEGORY_GROUPS) {
    if (group.brands.includes(brand)) return group.id;
  }
  return "brand";
}

/// Studio / ComfyUI 是媒体 / 艺术实例，不是普通品牌实例。
export function isMediaArtBrand(brand: string | null | undefined): brand is BrandId {
  return MEDIA_ART_BRAND_KEYS.includes(brand as BrandId);
}

export function isMediaBrandKey(value: string | null | undefined): value is BrandId {
  return isMediaArtBrand(value);
}

/// 缺省/非法深链的落地媒体品牌：第一个有实例的，都没有才是 Studio。
export function fallbackMediaBrand(external: ExternalInstance[]): BrandId {
  return MEDIA_ART_BRAND_KEYS.find((k) => external.some((e) => e.brand === k)) ?? "studio";
}

/// 品牌页/实例管理入口的查询串视图名：品牌实例 / TUI / 工作台实例 / 媒体艺术各自一栏。
export function brandViewOf(brand: BrandKey): "brands" | "tui" | "workbench" | "media" {
  switch (categoryOfBrand(brand)) {
    case "tui":
      return "tui";
    case "workbench":
      return "workbench";
    case "media-art":
      return "media";
    default:
      return "brands";
  }
}

/// 实例列表侧栏的分组顺序（需求把它钉死，测试也直接断言这一份）：
/// DSH 实例 → 第三方品牌（分区标题）→ 品牌实例 → TUI 实例 → 工作台实例
/// → 媒体 / 艺术实例 → MC 原版服务器实例 → MC 第三方服务器实例。
export type InstanceNavGroupId = "dsh" | "brand" | "tui" | "workbench" | "media" | "mc" | "mc-third";

export interface InstanceNavGroup {
  id: InstanceNavGroupId;
  /// 这一组前面的分区标题：`dsh` / `third-party`（「第三方品牌」）。
  heading?: "dsh" | "third-party";
}

export const INSTANCE_NAV_ORDER: readonly InstanceNavGroup[] = [
  { id: "dsh", heading: "dsh" },
  { id: "brand", heading: "third-party" },
  { id: "tui" },
  { id: "workbench" },
  { id: "media" },
  { id: "mc" },
  { id: "mc-third" },
];
