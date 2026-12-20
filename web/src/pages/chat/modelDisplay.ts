// 模型 id → 展示名的轻量美化：`deepseek-v4.1-flash-1017` → `DeepSeek V4.1 Flash 1017`。
// 只用于界面标签（子 Agent 卡片、模型徽标），不参与任何解析或请求。

const BRANDS: Record<string, string> = {
  deepseek: "DeepSeek",
  claude: "Claude",
  gpt: "GPT",
  glm: "GLM",
  qwen: "Qwen",
  kimi: "Kimi",
  mimo: "MiMo",
  minimax: "MiniMax",
  gemini: "Gemini",
  gemma: "Gemma",
  doubao: "Doubao",
  ernie: "ERNIE",
  grok: "Grok",
  llama: "Llama",
  mistral: "Mistral",
  hermes: "Hermes",
  codex: "Codex",
  sonnet: "Sonnet",
  opus: "Opus",
  haiku: "Haiku",
  flash: "Flash",
  pro: "Pro",
  max: "Max",
  plus: "Plus",
  mini: "Mini",
  lite: "Lite",
  turbo: "Turbo",
  preview: "Preview",
  thinking: "Thinking",
  reasoner: "Reasoner",
  coder: "Coder",
  instruct: "Instruct",
  vision: "Vision",
  exp: "Exp",
  alpha: "Alpha",
  beta: "Beta",
  nano: "Nano",
  small: "Small",
  large: "Large",
  high: "High",
  low: "Low",
};

export function modelDisplayName(id: string | null | undefined): string {
  if (!id) return "";
  const leaf = (id.split("/").pop() ?? id).trim();
  if (!leaf) return "";
  return leaf
    .split(/[-_\s]+/)
    .filter(Boolean)
    .map((token) => {
      const lower = token.toLowerCase();
      if (BRANDS[lower]) return BRANDS[lower];
      // 版本号：v4.1 → V4.1，4.1 / 1017 保持
      if (/^v\d/.test(lower)) return "V" + lower.slice(1);
      if (/^\d/.test(lower)) return lower;
      // o1/o3/o4 这类 OpenAI 推理档保持小写 o
      if (/^o\d/.test(lower)) return lower;
      return lower.charAt(0).toUpperCase() + lower.slice(1);
    })
    .join(" ");
}
