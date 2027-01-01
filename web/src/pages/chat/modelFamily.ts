/**
 * 模型品牌（family）推断：只看模型 id，不依赖任何目录服务。
 * 面板聊天页的模型选择器、工作台模型选择器与救援子代理策略共用同一份规则。
 */

export const FAMILY_ORDER = [
  "Qwen", "DeepSeek", "Kimi", "GLM", "MiniMax", "混元", "豆包", "MiMo",
  "StepFun", "LongCat", "Claude", "Gemini", "OpenAI", "Grok", "Llama",
  "Mistral", "Cohere", "文心", "Yi", "Baichuan", "InternLM", "Pangu",
  "SenseNova", "Spark", "其他",
];

/** 品牌在 FAMILY_ORDER 里的名次；未收录的品牌排在最后。 */
export function familyRank(name: string): number {
  const i = FAMILY_ORDER.indexOf(name);
  return i < 0 ? FAMILY_ORDER.length : i;
}

/** 按品牌名排序：先按收录顺序，再按中文名。 */
export function compareFamilyNames(a: string, b: string): number {
  const rank = familyRank(a) - familyRank(b);
  return rank !== 0 ? rank : a.localeCompare(b, "zh-CN");
}

/**
 * 模型家族由 id 推断，而不是查目录：账户页可能离线，而 id 足够稳定——
 * `qwen3.8-max`、`glm-5.3`、`kimi-k3`、`MiniMax-M3`。
 */
export function modelFamily(id: string): string {
  const leaf = id.split("/").pop()?.toLowerCase() ?? id.toLowerCase();
  if (leaf.includes("qwen") || leaf.includes("qwq")) return "Qwen";
  if (leaf.includes("deepseek")) return "DeepSeek";
  if (leaf.includes("kimi") || leaf.includes("moonshot")) return "Kimi";
  if (leaf.includes("glm") || leaf.includes("zhipu")) return "GLM";
  if (leaf.includes("minimax")) return "MiniMax";
  if (leaf.includes("hunyuan") || /^hy[0-9]/.test(leaf)) return "混元";
  if (leaf.includes("doubao")) return "豆包";
  if (leaf.includes("mimo")) return "MiMo";
  if (leaf.includes("step")) return "StepFun";
  if (leaf.includes("longcat")) return "LongCat";
  if (leaf.includes("claude")) return "Claude";
  if (leaf.includes("gemini") || leaf.includes("gemma")) return "Gemini";
  if (/^(gpt|o[1-9]|chatgpt)/.test(leaf)) return "OpenAI";
  if (leaf.includes("grok")) return "Grok";
  if (leaf.includes("llama")) return "Llama";
  if (leaf.includes("mistral") || leaf.includes("mixtral")
      || leaf.includes("codestral") || leaf.includes("devstral")
      || leaf.includes("magistral") || leaf.includes("pixtral")) return "Mistral";
  if (leaf.includes("command") || leaf.includes("cohere")) return "Cohere";
  if (leaf.includes("ernie") || leaf.includes("wenxin")) return "文心";
  if (/^yi[-.]/.test(leaf)) return "Yi";
  if (leaf.includes("baichuan")) return "Baichuan";
  if (leaf.includes("internlm")) return "InternLM";
  if (leaf.includes("pangu")) return "Pangu";
  if (leaf.includes("sensenova") || leaf.includes("sensechat")) return "SenseNova";
  if (leaf.includes("spark")) return "Spark";
  return "其他";
}
