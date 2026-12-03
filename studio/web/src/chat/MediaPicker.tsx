import { Badge, TreePicker, TreeSource } from "./ModelPicker";
import Icon from "../components/ui/Icon";

export interface MediaOption {
  provider: string;
  providerLabel: string;
  model: string;
  label: string;
  kind: "T2I" | "T2V";
  /** 内置演示：只在本地画占位图，不调用真实模型。 */
  demo?: boolean;
  /** 供应商是否已配置 key；未配置的排后面并标注。 */
  configured?: boolean;
  /** 模型 spec 声明支持中文提示词 / 中文写字。 */
  chinese?: boolean;
  writing?: boolean;
}

const KIND_FAMILY: Record<string, string> = {
  T2I: "图片",
  T2V: "视频",
  FLF2V: "首尾帧",
  TTS: "语音",
};

/** 生成模型选择器：供应商 → 类型（图片/视频/…）→ 模型，和语言模型共用一个树。 */
export default function MediaPicker({
  options,
  value,
  onPick,
  onManage,
}: {
  options: MediaOption[];
  value: string;
  onPick: (value: string) => void;
  onManage: () => void;
}) {
  const grouped = new Map<string, MediaOption[]>();
  for (const option of options) {
    const list = grouped.get(option.provider);
    if (list) list.push(option);
    else grouped.set(option.provider, [option]);
  }

  const sources: TreeSource[] = [...grouped.entries()].map(([provider, items]) => ({
    id: provider,
    label: `${items[0].providerLabel}${
      items[0].configured || items[0].demo ? "" : "（未配置）"
    }`,
    models: items.map((item) => {
      const badges: Badge[] = [];
      if (item.kind === "T2V") badges.push({ text: "视频", tone: "accent" });
      else badges.push({ text: "图片", tone: "warm" });
      if (item.demo) badges.push({ text: "占位", tone: "plain" });
      if (item.chinese) badges.push({ text: "中文", tone: "plain" });
      if (item.writing) badges.push({ text: "写字", tone: "plain" });
      return {
        id: `${item.provider}|${item.model}`,
        family: KIND_FAMILY[item.kind] ?? item.kind,
        badges,
      };
    }),
  }));

  const current = options.find((item) => `${item.provider}|${item.model}` === value);
  const label = current
    ? `${current.providerLabel} / ${current.model}`
    : "选择生成模型";

  return (
    <TreePicker
      sources={sources}
      source={current?.provider ?? ""}
      model={current ? `${current.provider}|${current.model}` : ""}
      label={label}
      hideKey="studio.mediaPicker"
      searchPlaceholder="搜索生成模型或供应商"
      onPick={(_, model) => onPick(model)}
      footer={
        <>
          <button type="button" className="model-picker-foot-btn" onClick={onManage}>
            <Icon name="sliders" />
            管理媒体供应商
          </button>
          <span className="dim text-xs">
            {options.length} 个模型
          </span>
        </>
      }
    />
  );
}
