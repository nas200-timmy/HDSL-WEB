// Markdown → 纯文本：给「复制为纯文本」用。
//
// 不是完整的 Markdown 解析器，只做「把排版符号去掉、留下人读的文字」这一件事：
// 代码块保留内容去掉围栏，链接留文字，标题/引用/列表去掉行首记号，表格转成
// 制表符分隔。刻意不引入依赖——面板已经有 markdown 渲染器，但那是往 HTML 去的，
// 反向剥壳这条路径很短，自己写更可控。

/** 把 Markdown 源码剥成可直接粘贴到纯文本处的文字。 */
export function markdownToPlainText(markdown: string): string {
  let text = markdown.replace(/\r\n/g, "\n");

  // 先把转义符（\* \_ \[ …）换成占位符：不先保护的话，\*斜体\* 里的星号会被
  // 下面的强调规则当成真记号剥掉，最后连反斜杠都剩不下。
  const escaped: string[] = [];
  text = text.replace(/\\([\\`*_{}[\]()#+\-.!|>])/g, (_all, ch: string) => {
    escaped.push(ch);
    return `\uE000${escaped.length - 1}\uE001`;
  });

  // 代码块：留内容，去围栏与语言标记。
  text = text.replace(/```[^\n]*\n([\s\S]*?)```/g, (_all, code: string) => code.replace(/\n$/, ""));

  // 图片先于链接处理：![alt](url) 只留 alt。
  text = text.replace(/!\[([^\]]*)\]\([^)]*\)/g, "$1");
  // [文字](url) → 文字；引用式链接 [文字][1] → 文字。
  text = text.replace(/\[([^\]]+)\]\([^)]*\)/g, "$1");
  text = text.replace(/\[([^\]]+)\]\[[^\]]*\]/g, "$1");
  // 引用式链接的定义行整行丢掉。
  text = text.replace(/^\s{0,3}\[[^\]]+\]:\s+\S+.*$/gm, "");

  // 行首记号：标题、引用、列表、任务框。
  text = text.replace(/^\s{0,3}#{1,6}\s+/gm, "");
  text = text.replace(/^\s{0,3}>\s?/gm, "");
  text = text.replace(/^\s*[-*+]\s+\[[ xX]\]\s+/gm, "");
  text = text.replace(/^(\s*)[-*+]\s+/gm, "$1");
  text = text.replace(/^(\s*)\d+[.)]\s+/gm, "$1");

  // 表格分隔行（|---|:--:|）整行丢掉，单元格分隔符换成制表符。
  // 连同行尾换行一起删，否则会留下一个空行把表格劈成两半。
  text = text.replace(/^[ \t]*\|?[ :|-]+\|[ :|-]*[ \t]*\n/gm, "");
  text = text.replace(/^[ \t]*\|(.+)\|[ \t]*$/gm, (_all, row: string) =>
    row.split("|").map((cell) => cell.trim()).join("\t"));

  // 行内记号：粗体/斜体/删除线/行内代码。
  text = text.replace(/(\*\*|__)(.*?)\1/g, "$2");
  text = text.replace(/(^|[^*])\*(?!\s)([^*]+)\*/g, "$1$2");
  text = text.replace(/(^|[^_])_(?!\s)([^_]+)_/g, "$1$2");
  text = text.replace(/~~(.*?)~~/g, "$1");
  text = text.replace(/`([^`]+)`/g, "$1");

  // 分隔线整行丢掉。
  text = text.replace(/^\s{0,3}([-*_])\s*(?:\1\s*){2,}$/gm, "");

  // 还原被保护的转义符。
  text = text.replace(/\uE000(\d+)\uE001/g, (_all, index: string) => escaped[Number(index)] ?? "");

  // 收敛多余空行。
  return text.replace(/\n{3,}/g, "\n\n").trim();
}

/** 写剪贴板；没有 clipboard API 时退回隐藏 textarea。 */
export async function copyText(value: string): Promise<void> {
  if (navigator.clipboard?.writeText) {
    await navigator.clipboard.writeText(value);
    return;
  }
  const area = document.createElement("textarea");
  area.value = value;
  area.style.position = "fixed";
  area.style.opacity = "0";
  document.body.appendChild(area);
  area.select();
  document.execCommand("copy");
  area.remove();
}
