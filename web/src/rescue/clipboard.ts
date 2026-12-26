// Rescue 专用剪贴板写入：优先现代 Clipboard API，失败或不可用退回隐藏 textarea
// + execCommand("copy")（检查返回值——部分浏览器失败时返回 false 而不抛异常）。
// 两级都失败时返回 false，由调用方弹出带原文的手动复制框，绝不假装「已复制」。

export interface ClipboardDeps {
  clipboardWrite?: (text: string) => Promise<void>;
  execCommandCopy?: (text: string) => boolean;
}

function browserExecCopy(text: string): boolean {
  if (typeof document === "undefined") return false;
  const area = document.createElement("textarea");
  area.value = text;
  area.setAttribute("readonly", "");
  area.style.position = "fixed";
  area.style.top = "0";
  area.style.left = "-9999px";
  area.style.opacity = "0";
  document.body.appendChild(area);
  try {
    area.focus();
    area.select();
    area.setSelectionRange(0, text.length);
    return document.execCommand("copy");
  } catch {
    return false;
  } finally {
    area.remove();
  }
}

export async function tryCopyClipboardText(text: string, deps: ClipboardDeps = {}): Promise<boolean> {
  if (text === "") return false;
  let write = deps.clipboardWrite;
  if (!write && typeof navigator !== "undefined" && navigator.clipboard?.writeText) {
    write = (value: string) => navigator.clipboard.writeText(value);
  }
  if (write) {
    try {
      await write(text);
      return true;
    } catch {
      // 继续走降级通道（非安全上下文或权限被拒时常见）。
    }
  }
  const execCopy = deps.execCommandCopy ?? browserExecCopy;
  try {
    return execCopy(text) === true;
  } catch {
    return false;
  }
}
